/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// StreamViewModel - DAT camera streaming for VisionClaw
//
// Ported from the mwdat 0.4 StreamSession API to the 1.1 consolidated camera API:
// Wearables.createSession(deviceSelector) -> DeviceSession -> session.addCamera(config) ->
// Camera -> Camera.stream (Stream). The stream is configured with compressVideo=true so frames
// arrive as compressed HEVC buffers; they are decoded on-device with the upstream HevcDecoder
// into an ImageReader-backed Surface, converted to Bitmaps, and forwarded to our custom seams
// (Gemini forwarding + WebRTC push + UI preview). Uncompressed I420 frames are still handled
// through the pre-1.1 YUV conversion path as a fallback.
//
// VisionClaw additions preserved: geminiViewModel?.sendVideoFrameIfThrottled(bitmap) and
// webrtcViewModel?.pushVideoFrame(bitmap) frame forwarding, phone-camera mode via
// PhoneCameraManager, and the photo share-dialog flow.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.externalsampleapps.cameraaccess.gemini.GeminiSessionViewModel
import com.meta.wearable.dat.externalsampleapps.cameraaccess.phone.PhoneCameraManager
import com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables.WearablesViewModel
import com.meta.wearable.dat.externalsampleapps.cameraaccess.webrtc.WebRTCSessionViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class StreamViewModel(
    application: Application,
    private val wearablesViewModel: WearablesViewModel,
) : AndroidViewModel(application) {

  companion object {
    private const val TAG = "StreamViewModel"
    private const val FRAME_RATE = 24
    private const val IMAGE_JPEG_QUALITY = 80
    private val INITIAL_STATE = StreamUiState()
  }

  private val deviceSelector: DeviceSelector = wearablesViewModel.deviceSelector

  // -- mwdat 1.1 lifecycle pieces --
  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null
  private var sessionStateJob: Job? = null
  private var sessionErrorJob: Job? = null

  // -- StreamError.internalError retry (meta-wearables-dat-ios issue #214) --
  // The SDK's "can continue regardless" internalError still tears the stream to
  // STOPPED. Guidance: treat the state as truth, re-add a fresh Camera on the same
  // session with backoff, and only give up after exceeding the budget.
  private val maxStreamRetries = 4
  private val retryDelayMs = 1_800L
  private var attachAttempts = 0
  private var reattachScheduled = false
  @Volatile private var userStopped = false
  private var videoJob: Job? = null
  private var streamStateJob: Job? = null
  private var streamErrorJob: Job? = null

  private val _uiState = MutableStateFlow(INITIAL_STATE)
  val uiState: StateFlow<StreamUiState> = _uiState.asStateFlow()

  // Frame emission is serialized on one dispatcher so frames stay in order for the seams.
  private val frameDispatcher = Dispatchers.Default.limitedParallelism(1)

  // -- HEVC preview decode (compressed stream) --
  // Guards decoder/ImageReader create/teardown against concurrent frame feeds.
  private val decoderLock = Any()

  // @Volatile refs shared by the frame collector and teardown paths.
  @Volatile private var hevcDecoder: HevcDecoder? = null

  @Volatile private var imageReader: ImageReader? = null

  @Volatile private var imageHandlerThread: HandlerThread? = null
  private var decodedWidth = 0
  private var decodedHeight = 0

  // VisionClaw additions
  var geminiViewModel: GeminiSessionViewModel? = null
  var webrtcViewModel: WebRTCSessionViewModel? = null
  private var phoneCameraManager: PhoneCameraManager? = null

  // MARK: - Lifecycle step 1: device session

  /** Creates and starts a [DeviceSession], then attaches the camera stream once it is STARTED. */
  fun startStream() {
    if (session != null || camera != null || stream != null) return
    attachAttempts = 0
    userStopped = false
    if (uiState.value.streamingMode == StreamingMode.PHONE) {
      // Phone camera mode owns the preview; a glasses stream would fight it for the seams.
      Log.w(TAG, "Ignoring startStream while phone camera mode is active")
      return
    }

    // Gate: 1.1 refuses createSession unless the app is registered; name it clearly.
    val regState = wearablesViewModel.uiState.value.registrationState
    if (regState != com.meta.wearable.dat.core.types.RegistrationState.REGISTERED) {
      Log.e(TAG, "startStream blocked: registrationState=$regState")
      wearablesViewModel.setRecentError(
          "Glasses app not registered (state=$regState). Go back and tap Connect; Developer Mode must be ON in the Meta AI app.")
      stopStream()
      return
    }

    // Start foreground service to keep streaming alive in background / screen locked
    StreamingService.start(getApplication())
    _uiState.update { it.copy(streamingMode = StreamingMode.GLASSES, streamState = StreamState.STARTING) }

    Wearables.createSession(deviceSelector)
        .onSuccess { created ->
          // mwdat 1.1: createSession fails with NOT_REGISTERED until registrationState ==
          // REGISTERED; that failure surfaces through onFailure below.
          session = created
          // Subscribe before start() so no initial transitions are missed.
          observeSession(created)
          _uiState.update { it.copy(streamState = StreamState.STARTING) }
          created.start()
        }
        .onFailure { error, _ ->
          Log.e(TAG, "Failed to create device session: ${error.description}")
          stopStream()
                    wearablesViewModel.setRecentError(
              listOfNotNull(
                      error::class.simpleName,
                      error.description.takeIf { it.isNotBlank() },
                      error.getLocalizedDescription(getApplication()).takeIf { it.isNotBlank() },
                  )
                  .filterNotNull().distinct().joinToString(" — "))
        }
  }


  private fun observeSession(created: DeviceSession) {
    sessionStateJob =
        viewModelScope.launch {
          created.state.collect { state ->
            when (state) {
              // The session owns the camera hardware resource; attach the stream once it runs.
              DeviceSessionState.STARTED -> attachCamera()
              // Session gone (unregistered, disconnected, or stopped by us): tear everything
              // down and navigate home, matching the pre-1.1 STOPPED handling.
              DeviceSessionState.STOPPED -> {
                stopStream()
                wearablesViewModel.navigateToDeviceSelection()
              }
              else -> {}
            }
          }
        }
    sessionErrorJob =
        viewModelScope.launch {
          created.errors.collect { error ->
            Log.e(TAG, "Session error: ${error.description}")
                      wearablesViewModel.setRecentError(
              listOfNotNull(
                      error::class.simpleName,
                      error.description.takeIf { it.isNotBlank() },
                      error.getLocalizedDescription(getApplication()).takeIf { it.isNotBlank() },
                  )
                  .filterNotNull().distinct().joinToString(" — "))
          }
        }
  }

  // MARK: - Lifecycle step 2: camera + stream

  /** Schedules a fresh addCamera on the live session after a short backoff (idempotent). */
  private fun scheduleReattach() {
    if (reattachScheduled || userStopped) return
    if (attachAttempts >= maxStreamRetries || session == null) {
      Log.e(TAG, "Gave up re-attaching after $attachAttempts attempts")
      wearablesViewModel.setRecentError(
          "Stream failed after $attachAttempts retries (unspecified internalError). Check glasses are worn/on, then try again.")
      stopStream()
      wearablesViewModel.navigateToDeviceSelection()
      return
    }
    reattachScheduled = true
    viewModelScope.launch {
      delay(retryDelayMs)
      reattachScheduled = false
      if (!userStopped && session != null) {
        attachAttempts += 1
        wearablesViewModel.setRecentError(
            "Restarting glasses stream (attempt $attachAttempts/$maxStreamRetries)...")
        attachCamera()
      }
    }
  }

  private fun cancelSessionJobs() {
    sessionStateJob?.cancel()
    sessionStateJob = null
    sessionErrorJob?.cancel()
    sessionErrorJob = null
  }

  /** Attaches the consolidated [Camera] capability and starts its [Stream]. */
  private fun attachCamera() {
    val current = session ?: return
    if (camera != null || stream != null || uiState.value.streamingMode == StreamingMode.PHONE) {
      return
    }

    current
        .addCamera(
            StreamConfiguration(
                videoQuality = VideoQuality.MEDIUM,
                frameRate = FRAME_RATE,
                // Compressed HEVC buffers; decoded on-device by the upstream HevcDecoder.
                compressVideo = true,
            ),
        )
        .onSuccess { addedCamera ->
          camera = addedCamera
          val addedStream = addedCamera.stream
          stream = addedStream
          // Subscribe before start() so no initial transitions are missed.
          setupStreamListeners(addedStream)
          addedStream
              .start()
              .onFailure { error, _ ->
                Log.e(TAG, "Failed to start stream: ${error.description} (attempt ${attachAttempts + 1})")
                // internalError tears the state to STOPPED right after this; whichever
                // notices first (state collector or here) triggers the retry — idempotent.
                scheduleReattach()
                          wearablesViewModel.setRecentError(
              listOfNotNull(
                      error::class.simpleName,
                      error.description.takeIf { it.isNotBlank() },
                      error.getLocalizedDescription(getApplication()).takeIf { it.isNotBlank() },
                  )
                  .filterNotNull().distinct().joinToString(" — "))
                clearStreamResources()
              }
        }
        .onFailure { error, _ ->
          Log.e(TAG, "Failed to add camera: ${error.description}")
          scheduleReattach()
                    wearablesViewModel.setRecentError(
              listOfNotNull(
                      error::class.simpleName,
                      error.description.takeIf { it.isNotBlank() },
                      error.getLocalizedDescription(getApplication()).takeIf { it.isNotBlank() },
                  )
                  .filterNotNull().distinct().joinToString(" — "))
          clearStreamResources()
        }
  }

  private fun setupStreamListeners(addedStream: Stream) {
    videoJob =
        viewModelScope.launch(frameDispatcher) { addedStream.videoStream.collect { handleVideoFrame(it) } }
    streamStateJob =
        viewModelScope.launch {
          addedStream.state.collect { state ->
            _uiState.update { it.copy(streamState = state) }
            // Terminal stream states converge teardown (state replays on subscribe, so guard
            // with the camera ref).
            if ((state == StreamState.STOPPED || state == StreamState.CLOSED) && camera != null) {
              // The SDK's internalError "can continue regardless" still lands here: keep the
              // session and re-add a fresh camera with backoff, instead of nuking everything.
              val keepSession = !userStopped && attachAttempts < maxStreamRetries &&
                  session?.state?.value == DeviceSessionState.STARTED
              if (keepSession) {
                clearStreamResources()
                scheduleReattach()
              } else {
                stopStream()
                wearablesViewModel.navigateToDeviceSelection()
              }
            }
          }
        }
    streamErrorJob =
        viewModelScope.launch {
          addedStream.errorStream.collect { error ->
            Log.e(TAG, "Stream error: ${error.description}")
                      wearablesViewModel.setRecentError(
              listOfNotNull(
                      error::class.simpleName,
                      error.description.takeIf { it.isNotBlank() },
                      error.getLocalizedDescription(getApplication()).takeIf { it.isNotBlank() },
                  )
                  .filterNotNull().distinct().joinToString(" — "))
          }
        }
  }

  // MARK: - Phone camera mode (VisionClaw)

  fun startPhoneCamera(lifecycleOwner: LifecycleOwner) {
    val manager = PhoneCameraManager(getApplication())
    phoneCameraManager = manager

    manager.onFrameCaptured = { bitmap ->
      emitFrame(bitmap)
    }

    _uiState.update {
      it.copy(
          streamingMode = StreamingMode.PHONE,
          streamState = StreamState.STARTED,
      )
    }
    manager.start(lifecycleOwner)
    Log.d(TAG, "Phone camera mode started")
  }

  // MARK: - Teardown

  fun stopStream() {
    userStopped = true
    // Stop foreground service
    StreamingService.stop(getApplication())

    reattachScheduled = false
    clearStreamResources()
    phoneCameraManager?.stop()
    phoneCameraManager = null
    // Full stop = the user (or a dead session) asked for it: end the session too.
    cancelSessionJobs()
    session?.stop()
    session = null
    _uiState.value = INITIAL_STATE
  }

  /**
   * Releases the stream resources. Stopping the camera cascades to its stream child; stopping the
   * session cascades further and the session-state collector converges the remaining state.
   */
  private fun clearStreamResources() {
    videoJob?.cancel()
    videoJob = null
    streamStateJob?.cancel()
    streamStateJob = null
    streamErrorJob?.cancel()
    streamErrorJob = null
    synchronized(decoderLock) { teardownDecoderLocked() }

    // STOPPED is restartable, so only close() detaches the camera capability; without it the
    // next addCamera() fails with "a capability of this type is already active".
    stopCapability(camera)
    camera = null
    stream = null

    sessionStateJob?.cancel()
    sessionStateJob = null
    sessionErrorJob?.cancel()
    sessionErrorJob = null
  }

  /**
   * Stops a capability by closing it. Accepting a [java.io.Closeable] parameter keeps
   * static-analysis detectors happy (the camera outlives any single `use {}` block).
   */
  private fun stopCapability(capability: java.io.Closeable?) {
    capability?.close()
  }

  // MARK: - Capture

  fun capturePhoto() {
    if (uiState.value.isCapturing) {
      Log.d(TAG, "Photo capture already in progress, ignoring request")
      return
    }

    when (uiState.value.streamingMode) {
      StreamingMode.PHONE -> {
        // Phone mode: capture the current video frame as photo
        if (uiState.value.streamState == StreamState.STARTED) {
          uiState.value.videoFrame?.let { frame ->
            _uiState.update { it.copy(capturedPhoto = frame, isShareDialogVisible = true) }
          }
        }
        return
      }
      StreamingMode.GLASSES -> {
        if (uiState.value.streamState != StreamState.STARTED) {
          Log.w(TAG, "Cannot capture photo: stream not active (state=${uiState.value.streamState})")
          return
        }

        Log.d(TAG, "Starting photo capture")
        _uiState.update { it.copy(isCapturing = true) }

        viewModelScope.launch {
          stream
              ?.capturePhoto()
              ?.onSuccess { photoData ->
                Log.d(TAG, "Photo capture successful")
                handlePhotoData(photoData)
                _uiState.update { it.copy(isCapturing = false) }
              }
              ?.onFailure { error, _ ->
                Log.e(TAG, "Photo capture failed: ${error.description}")
                _uiState.update { it.copy(isCapturing = false) }
              } ?: run { _uiState.update { it.copy(isCapturing = false) } }
        }
      }
    }
  }

  fun showShareDialog() {
    _uiState.update { it.copy(isShareDialogVisible = true) }
  }

  fun hideShareDialog() {
    _uiState.update { it.copy(isShareDialogVisible = false) }
  }

  fun sharePhoto(bitmap: Bitmap) {
    val context = getApplication<Application>()
    val imagesFolder = File(context.cacheDir, "images")
    try {
      imagesFolder.mkdirs()
      val file = File(imagesFolder, "shared_image.png")
      FileOutputStream(file).use { stream ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 90, stream)
      }

      val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
      val intent = Intent(Intent.ACTION_SEND)
      intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
      intent.putExtra(Intent.EXTRA_STREAM, uri)
      intent.type = "image/png"
      intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

      val chooser = Intent.createChooser(intent, "Share Image")
      chooser.flags = Intent.FLAG_ACTIVITY_NEW_TASK
      context.startActivity(chooser)
    } catch (e: IOException) {
      Log.e("StreamViewModel", "Failed to share photo", e)
    }
  }

  // MARK: - Frame handling

  /** Serialized frame emission feeding the UI preview and the VisionClaw seams. */
  private fun emitFrame(bitmap: Bitmap) {
    _uiState.update { it.copy(videoFrame = bitmap) }

    // Forward to Gemini (throttled inside the VM)
    geminiViewModel?.sendVideoFrameIfThrottled(bitmap)
    // Forward to WebRTC (every frame)
    webrtcViewModel?.pushVideoFrame(bitmap)
  }

  private fun handleVideoFrame(videoFrame: VideoFrame) {
    if (videoFrame.isCompressed) {
      handleCompressedFrame(videoFrame)
      return
    }

    // Uncompressed fallback (pre-1.1 behavior): VideoFrame contains raw I420 video data in a
    // ByteBuffer.
    val buffer = videoFrame.buffer
    val dataSize = buffer.remaining()
    val byteArray = ByteArray(dataSize)

    // Save current position
    val originalPosition = buffer.position()
    buffer.get(byteArray)
    // Restore position
    buffer.position(originalPosition)

    // Convert I420 to NV21 format which is supported by Android's YuvImage
    val nv21 = convertI420toNV21(byteArray, videoFrame.width, videoFrame.height)
    nv21ToBitmap(nv21, videoFrame.width, videoFrame.height)?.let { emitFrame(it) }
  }

  /**
   * Compressed HEVC frames are decoded by the upstream [HevcDecoder] into an ImageReader-backed
   * Surface; decoded images are converted to bitmaps on the reader thread and emitted on the
   * frame dispatcher. The reader/decoder is (re)created lazily and on resolution changes.
   */
  private fun handleCompressedFrame(videoFrame: VideoFrame) {
    val buffer = videoFrame.buffer
    val dataSize = buffer.remaining()
    val byteArray = ByteArray(dataSize)
    val originalPosition = buffer.position()
    buffer.get(byteArray)
    buffer.position(originalPosition)

    val width = videoFrame.width
    val height = videoFrame.height

    synchronized(decoderLock) {
      if (hevcDecoder != null && (decodedWidth != width || decodedHeight != height)) {
        // Resolution changed mid-stream: rebuild both the decoder and the image sink.
        teardownDecoderLocked()
      }
      if (hevcDecoder == null) {
        createDecoderLocked(width, height)
      }
      hevcDecoder?.decodeFrame(byteArray, videoFrame.presentationTimeUs)
    }
  }

  private fun createDecoderLocked(width: Int, height: Int) {
    try {
      val thread =
          HandlerThread("HevcImageReader", Process.THREAD_PRIORITY_VIDEO).also {
            it.start()
            imageHandlerThread = it
          }
      val reader =
          ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3).also {
            it.setOnImageAvailableListener({ r -> processNextImage(r) }, Handler(thread.looper))
            imageReader = it
          }
      HevcDecoder().also { decoder ->
        decoder.start(width, height, reader.surface)
        hevcDecoder = decoder
      }
      decodedWidth = width
      decodedHeight = height
      Log.d(TAG, "HEVC image sink created (${width}x$height)")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to create HEVC image sink", e)
      teardownDecoderLocked()
    }
  }

  /** Runs on the ImageReader handler thread (single-threaded, ordered). */
  private fun processNextImage(reader: ImageReader) {
    try {
      val image = reader.acquireLatestImage() ?: return
      val width = image.width
      val height = image.height
      val nv21 = imageToNv21(image)
      image.close()
      nv21ToBitmap(nv21, width, height)?.let { bitmap ->
        viewModelScope.launch(frameDispatcher) { emitFrame(bitmap) }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to process decoded HEVC image", e)
    }
  }

  private fun teardownDecoderLocked() {
    hevcDecoder?.stop()
    hevcDecoder = null
    imageReader?.close()
    imageReader = null
    imageHandlerThread?.quitSafely()
    imageHandlerThread = null
    decodedWidth = 0
    decodedHeight = 0
  }

  // YUV -> NV21 helpers (uncompressed path)

  // Convert I420 (YYYYYYYY:UUVV) to NV21 (YYYYYYYY:VUVU)
  private fun convertI420toNV21(input: ByteArray, width: Int, height: Int): ByteArray {
    val output = ByteArray(input.size)
    val size = width * height
    val quarter = size / 4

    input.copyInto(output, 0, 0, size) // Y is the same

    for (n in 0 until quarter) {
      output[size + n * 2] = input[size + quarter + n] // V first
      output[size + n * 2 + 1] = input[size + n] // U second
    }
    return output
  }

  // Image (YUV_420_888, arbitrary strides) -> NV21
  private fun imageToNv21(image: Image): ByteArray {
    val width = image.width
    val height = image.height
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]

    val out = ByteArray(width * height * 3 / 2)
    var index = 0

    // Luma: copy row by row (rowStride can exceed width)
    val yBuffer = yPlane.buffer
    val yRowStride = yPlane.rowStride
    for (row in 0 until height) {
      yBuffer.position(row * yRowStride)
      yBuffer.limit(row * yRowStride + width)
      yBuffer.get(out, index, width)
      index += width
    }

    // Chroma: interleave V,U per pixel, honoring each plane's stride/pixelStride. Works for both
    // planar (pixelStride == 1) and semi-planar (pixelStride == 2) decoder outputs.
    val chromaWidth = width / 2
    val chromaHeight = height / 2
    val uBuffer = uPlane.buffer
    val vBuffer = vPlane.buffer
    val uRowStride = uPlane.rowStride
    val vRowStride = vPlane.rowStride
    val uPixelStride = uPlane.pixelStride
    val vPixelStride = vPlane.pixelStride

    for (row in 0 until chromaHeight) {
      for (col in 0 until chromaWidth) {
        val v = vBuffer.get(row * vRowStride + col * vPixelStride)
        val u = uBuffer.get(row * uRowStride + col * uPixelStride)
        out[index++] = v
        out[index++] = u
      }
    }
    return out
  }

  private fun nv21ToBitmap(nv21: ByteArray, width: Int, height: Int): Bitmap? {
    return try {
      val image = YuvImage(nv21, ImageFormat.NV21, width, height, null)
      val out =
          ByteArrayOutputStream().use { stream ->
            image.compressToJpeg(Rect(0, 0, width, height), IMAGE_JPEG_QUALITY, stream)
            stream.toByteArray()
          }
      BitmapFactory.decodeByteArray(out, 0, out.size)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to convert NV21 frame", e)
      null
    }
  }

  private fun handlePhotoData(photo: PhotoData) {
    val capturedPhoto =
        when (photo) {
          is PhotoData.Bitmap -> photo.bitmap
          is PhotoData.HEIC -> {
            val byteArray = ByteArray(photo.data.remaining())
            photo.data.get(byteArray)

            // Extract EXIF transformation matrix and apply to bitmap
            val exifInfo = getExifInfo(byteArray)
            val transform = getTransform(exifInfo)
            decodeHeic(byteArray, transform)
          }
        }
    _uiState.update { it.copy(capturedPhoto = capturedPhoto, isShareDialogVisible = true) }
  }

  // HEIC Decoding with EXIF transformation
  private fun decodeHeic(heicBytes: ByteArray, transform: Matrix): Bitmap {
    val bitmap = BitmapFactory.decodeByteArray(heicBytes, 0, heicBytes.size)
    return applyTransform(bitmap, transform)
  }

  private fun getExifInfo(heicBytes: ByteArray): ExifInterface? {
    return try {
      ByteArrayInputStream(heicBytes).use { inputStream -> ExifInterface(inputStream) }
    } catch (e: IOException) {
      Log.w(TAG, "Failed to read EXIF from HEIC", e)
      null
    }
  }

  private fun getTransform(exifInfo: ExifInterface?): Matrix {
    val matrix = Matrix()

    if (exifInfo == null) {
      return matrix // Identity matrix (no transformation)
    }

    when (
        exifInfo.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    ) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_180 -> {
        matrix.postRotate(180f)
      }
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
        matrix.postScale(1f, -1f)
      }
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.postRotate(90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> {
        matrix.postRotate(90f)
      }
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.postRotate(270f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> {
        matrix.postRotate(270f)
      }
      ExifInterface.ORIENTATION_NORMAL,
      ExifInterface.ORIENTATION_UNDEFINED -> {
        // No transformation needed
      }
    }

    return matrix
  }

  private fun applyTransform(bitmap: Bitmap, matrix: Matrix): Bitmap {
    if (matrix.isIdentity) {
      return bitmap
    }

    return try {
      val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      if (transformed != bitmap) {
        bitmap.recycle()
      }
      transformed
    } catch (e: OutOfMemoryError) {
      Log.e(TAG, "Failed to apply transformation due to memory", e)
      bitmap
    }
  }

  override fun onCleared() {
    super.onCleared()
    stopStream()
  }

  class Factory(
      private val application: Application,
      private val wearablesViewModel: WearablesViewModel,
  ) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(StreamViewModel::class.java)) {
        @Suppress("UNCHECKED_CAST", "KotlinGenericsCast")
        return StreamViewModel(
            application = application,
            wearablesViewModel = wearablesViewModel,
        )
            as T
      }
      throw IllegalArgumentException("Unknown ViewModel class")
    }
  }
}
