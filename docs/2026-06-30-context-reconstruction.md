# VisionClaw-Ollama — context restored (2026-06-30)

> **Why this file exists:** The original conversation about VisionClaw happened on 2026-06-29 and was lost when the 11 PM gateway restart wiped the context before it was summarized. This file is a reconstruction based on (a) the GitHub repo link Juan posted, (b) a recap Juan sent of my own prior message, and (c) the design contract in `projects/visionclaw-ollama/DECISIONS.md`. Do not trust this as ground truth for design decisions — verify against DECISIONS.md when actually building.

## The project

**Upstream:** [Intent-Lab/VisionClaw](https://github.com/Intent-Lab/VisionClaw) — "Real-time AI assistant for Meta Ray-Ban smart glasses — voice + vision + agentic actions via Gemini Live and OpenClaw."

**Ours:** `Choznjuan/visionclaw-ollama` (private, not yet forked). Same Meta Ray-Ban glasses, same OpenClaw tool-use, but **Gemini Live swapped for a local Ollama + Speaches pipeline** so audio and vision never leave the LAN.

## What we decided yesterday (per the recap)

1. **No fork yet** — burn 5 min creating a repo only to restructure after the spike. Local-first.
2. **Phasing:** bridge spike → wscat end-to-end test → fork → client patch → glasses roundtrip
3. **Bridge stack:** pipecat + Ollama + Speaches + thin FastAPI WebSocket
4. **Client stack:** patch Intent-Lab's Android sample, ~2 files (GeminiConfig.kt + new OllamaRealtimeService.kt)
5. **Protocol:** OpenAI Realtime API, not Gemini Live (pipecat speaks it natively, simpler Android patch)
6. **Repo conventions (at fork time):** private, `main` + `spike/*` branches, permissive license per upstream

## What I built today (2026-06-30)

- `projects/visionclaw-ollama/` — full project scaffold
  - `README.md` — what it is, architecture, status table
  - `DECISIONS.md` — 8 design decisions (D1–D8), the local-first phasing, pipecat choice, protocol choice, TTS deferral
  - `.gitignore` — Python defaults, ready for `git init` at fork time
  - `bridge/README.md` — Phase 1 spike plan, file layout, success criteria (wscat roundtrip)
  - `client/README.md` — pre-fork notes on what the Android patch will look like
  - `docs/README.md` — convention for spike results and protocol traces
  - `scripts/dev-test-bridge.sh` — placeholder wscat smoke test

## Status

| Phase | What | Status |
|---|---|---|
| 0 | Scaffold + design contract | ✅ Done (today) |
| 1 | `bridge/` pipecat + Ollama + Speaches + FastAPI WS | 🔜 Next session |
| 2 | Android client patch (GeminiConfig.kt + OllamaRealtimeService.kt) | ⏸ After 1 |
| 3 | Glasses → bridge → Ollama voice roundtrip on device | ⏸ After 2 |
| 4 | Fork to `Choznjuan/visionclaw-ollama` (private) | ⏸ After 3 |

## Service dependencies (already running, no setup needed)

- **Speaches STT:** `http://192.168.4.12:8000` (Jetson, faster-whisper-large-v3-turbo)
- **Ollama:** `http://localhost:11434` (same host as the bridge)
- **OpenClaw gateway:** `http://localhost:18789` (tool-use call target, TBD how to wire)

## Memory-gap follow-up (separate ticket)

The fact that this conversation was lost on 2026-06-29 is a bug class of its own: **conversations not summarized before the 11 PM gateway restart are wiped**. Fix is a "pre-dump hook" — not VisionClaw's problem, but worth its own cron. Tracked in DECISIONS.md D8 and will go into `.learnings/LEARNINGS.md` this week.
