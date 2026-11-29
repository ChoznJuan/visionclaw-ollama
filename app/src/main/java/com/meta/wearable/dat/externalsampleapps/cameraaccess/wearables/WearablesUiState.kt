/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// WearablesUiState - DAT API State Management
//
// Aggregates DAT API state plus VisionClaw extras (phone-camera mode, settings
// and debug screens) for the UI layer.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables

import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

data class RecentError(
    val id: Long,
    val message: String,
)

data class WearablesUiState(
    val registrationState: RegistrationState = RegistrationState.UNAVAILABLE,
    val deviceDiag: String = "",
    val devices: ImmutableList<DeviceIdentifier> = persistentListOf(),
    val recentError: RecentError? = null,
    val hasActiveDevice: Boolean = false,
    val canRegister: Boolean = false,
    val isFirmwareUpdateRequired: Boolean = false,
    // VisionClaw extras
    val isStreaming: Boolean = false,
    val hasMockDevices: Boolean = false,
    val isDebugMenuVisible: Boolean = false,
    val isGettingStartedSheetVisible: Boolean = false,
    val isPhoneMode: Boolean = false,
    val isSettingsVisible: Boolean = false,
) {
  // mwdat 1.1: Wearables.createSession fails with NOT_REGISTERED until the app registration is
  // REGISTERED, so gate streaming on registration (UNREGISTERING still holds the registration).
  val isRegistered: Boolean =
      registrationState == RegistrationState.REGISTERED ||
          registrationState == RegistrationState.UNREGISTERING ||
          hasMockDevices

  val isRegistering: Boolean = registrationState == RegistrationState.REGISTERING

  val canStartRegistration: Boolean = canRegister && !isRegistering
}
