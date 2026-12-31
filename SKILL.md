---
name: droiddive
description: >-
  Ultra-fast Android smartphone automation using DroidDive MCP (Phase 2 Turbo Tree + Phase 3 Changed-Region Delta Vision & WebRTC H.264). Automatically selects Phase 2 or Phase 3 per screen/task and honors explicit user overrides ("Phase 2로", "Phase 3로").
  DroidDive로 안드로이드 스마트폰을 Skydive처럼 초고속으로 제어하며 Phase 2(터보 UI 배치/델타)와 Phase 3(변화 영역 델타 비전/WebRTC)를 자동 선별하거나 사용자 지정에 따라 전환하는 스킬.
---

# DroidDive — Skydive-Speed Android Agent Skill (KO / EN)

Use this skill whenever controlling an Android device connected via **DroidDive** MCP (`com.droiddive.app`).
DroidDive combines **Phase 2 (Zero-JS Turbo Batch + Event-Driven UI Delta)** and **Phase 3 (Changed-Region Dirty-Tile Delta Vision + Optional WebRTC H.264)** in a single APK.

---

## 1. Phase Auto-Selection & User Override (자동 선별 및 사용자 지정 규칙)

### Priority 0 — Explicit User Override (최우선: 사용자 직접 지정)
Always obey the user's explicit phase preference immediately:
- **Force Phase 2** (e.g., *"Phase 2로 해줘"*, *"텍스트 모드로"*, *"use Phase 2"*, *"fast tree mode"*):
  - Lock session mode to **Phase 2** (`act`, `dive_delta`, `run`, Zero-UI tools). Do not call `vision_frame` unless the user asks for a screenshot.
- **Force Phase 3** (e.g., *"Phase 3로 해줘"*, *"비전 모드로"*, *"화면 보면서 해"*, *"use Phase 3"*, *"live vision"*):
  - Lock session mode to **Phase 3** (`vision_frame(mode: "delta")` + `act` coordinate taps/swipes + `/dive/rtc` if WebRTC client available).
  - If `status.dive.phase3_live_vision_active` is `false`, still proceed via `vision_frame` (Accessibility fallback + dirty-tile delta) and briefly remind the user they can tap **"Phase 3 켜기 / Enable Phase 3"** on the DroidDive Home screen for zero-cooldown 30fps capture.
- **Return to Auto** (e.g., *"자동 모드로"*, *"auto mode"*): Resume automatic routing below.

### Priority 1 — Automatic Phase 2 vs Phase 3 Routing (자동 선별 기준)
When no override is set, check `status.dive` (or `dive_delta`'s `recommended_phase`):

| Condition / 화면·작업 특성 | Selected Phase | Why / 이유 |
|---|---|---|
| Standard Android UI, Settings, KakaoTalk/SMS/Slack, Mail, Shopping, Forms, WebViews (`node_count >= 5`, `recommended_phase == "phase2"`) | **Phase 2** (Default) | ~50–150ms per action, zero image tokens, atomic multi-op batching, exact text/ID targeting |
| Games (Unity/Unreal/Godot), Flutter/Canvas/OpenGL, Maps, Video editors, Custom icon grids, `recommended_phase == "phase3"` (`node_count < 4`) | **Phase 3** | Accessibility tree is sparse/empty; changed-region JPEG delta gives fast visual grounding |
| `act` / `click` fails with `no_match` twice on a visible control, OR user asks to inspect layout/colors/images/map pins | **Auto-Escalate → Phase 3** | Seamlessly recover from untagged UI without wasting retries |
| Background data/system tasks (launch app, open URL, read/reply notifications, SMS, clipboard, contacts) | **Phase 2 Zero-UI** | Skip UI completely (~10–40ms) |

**Auto-Return Rule**: Once a Phase 3 visual screen finishes and the foreground package switches back to a normal UI app (`recommended_phase == "phase2"`), automatically return to **Phase 2** for maximum speed and minimal token cost.

---

## 2. Phase 2 Playbook — Ultra-Fast Turbo Execution (~50–150ms)

### A. Zero-UI First (UI 터치 없이 즉시 처리)
Before touching the screen, use direct Android intents/APIs whenever possible:
- Open app: `act({ ops: [{ op: "open_app", package: "com.kakao.talk" }] })` or `app_launch`
- Open link / deep link: `act({ ops: [{ op: "open_url", url: "https://..." }] })` or `open_url`
- Read/reply messages or notifications: `notifications` / `notification_reply` / `sms_list`
- Long text paste (Korean/English): `clipboard_set` then paste or `type`

### B. Atomic Micro-Action Batch (`act`) — Zero-JS Fast Path
Prefer **`act`** over `run` for 1–10 deterministic steps (bypasses `libtsgo` typecheck and Goja VM startup completely, uses 32ms turbo taps):
```json
{
  "mode": "turbo",
  "scene_rev": 42,
  "return_final_tree": true,
  "ops": [
    { "op": "click", "text": "검색" },
    { "op": "type", "text": "강남 맛집", "submit": true },
    { "op": "wait", "ms": 250 }
  ]
}
```
- **Always pass `scene_rev`** from the previous `dive_delta` or `act` response when clicking/tapping on a dynamic screen! If a popup or notification shifted the UI, `act` aborts safely with `error_code: "stale_scene"` (`outcome: "not_sent"`) and returns the fresh screen before sending any wrong tap.
- Supported `ops`: `click`, `tap`, `type`, `scroll`, `key`, `wait`, `open_app`, `open_url`, `global_action`, `read`.
- Supported `mode`: `"turbo"` (default, 32ms tap, `settle: "none"`), `"fast"` (`settle: "fast"`), `"normal"`.

### C. Event-Driven UI Delta (`dive_delta`) — No Blind Polling
Instead of calling `screen` in a sleep loop, call **`dive_delta`**:
```json
{
  "since_rev": 42,
  "timeout_ms": 2500,
  "max_nodes": 80,
  "include_tree": true
}
```
- Wakes up **immediately** on Android `AccessibilityEvent` (zero fixed sleep waste).
- Returns `diff_mode: "incremental"` with compact `added_lines` / `removed_lines` when staying in the same app, saving 60–90% prompt tokens!
- Always check `recommended_phase` (`"phase2"` or `"phase3"`) in the response.

### D. Conditional Multi-Step Loops (`run`)
Use TypeScript `run` when you need `if/else` branching, retries, or `while` scrolling inside a single round-trip. Always set `{ settle: "none", return_tree: false }` on intermediate actions and read the tree only at the end.

---

## 3. Phase 3 Playbook — Changed-Region Delta Vision (변화 영역 델타 비전)

Inspired by Skydive's delta streaming, DroidDive **never wastes bandwidth or tokens re-sending unchanged static pixels**. Its `DirtyRegionEncoder` hashes 64×64 pixel tiles (FNV-1a 64-bit) and transmits only what changed.

### A. Delta Frame Loop (`vision_frame`)
1. **Initial Keyframe** (first time entering Phase 3 or switching app):
   ```json
   { "mode": "full", "max_width": 540, "quality": 70 }
   ```
   Save `frame_id`, `image_width`, `image_height`, and `screen_width`/`screen_height`.
2. **Subsequent Changed-Region Deltas** (after every `act` tap/swipe):
   ```json
   { "mode": "delta", "base_frame_id": "<prev_frame_id>", "max_width": 540, "quality": 70 }
   ```
3. **Interpret the Response**:
   - **`unchanged: true`**: **0 bytes of image sent!** The screen did not visually change — either wait briefly (`dive_delta` or 150ms) or retry with a different tap coordinate.
   - **`delta_mode: "dirty_region"`**: Only the tight bounding rectangle (`patch_x`, `patch_y`, `patch_width`, `patch_height`, plus `dirty_rects[]`, `changed_ratio <= 0.65`) was JPEG-encoded!
     - Full-image pixel coordinate = `(patch_x + crop_x, patch_y + crop_y)`.
     - To tap accurately in `act`: map to full device screen pixels (`screen_x = full_x * screen_width / image_width`, `screen_y = full_y * screen_height / image_height`) or pass `coord_space: "screenshot"` + `screenshot_id`.
   - **`delta_mode: "keyframe"` (`is_keyframe: true`)**: Over 65% of the screen changed (e.g., scene transition), so a full fresh frame was returned. Update your reference with the new `frame_id`.

### B. Tap & Act in Phase 3
Combine `vision_frame(mode: "delta")` with `act(mode: "turbo")` coordinate ops:
```json
{
  "mode": "turbo",
  "return_final_tree": false,
  "ops": [
    { "op": "tap", "x": 540, "y": 1420 }
  ]
}
```
Then immediately call `vision_frame(mode: "delta", base_frame_id: "<last_id>")` to inspect only the changed region!

### C. Live Vision & WebRTC H.264 (`/dive/rtc`)
- Check `status.dive.phase3_live_vision_active`:
  - **`true`**: Opt-in `MediaProjection` is active → **0ms capture cooldown** (<15ms dirty-tile patches) AND hardware H.264 stream available over WebRTC (`POST /dive/rtc` with SDP offer; DataChannel `"dive"` supports real-time turbo `act` + UI delta push).
  - **`false`**: `vision_frame` still works via `AccessibilityService.takeScreenshot()` + `DirtyRegionEncoder` (~333ms cooldown). For fast games or continuous visual workflows, ask the user once to tap **"Phase 3 켜기 / Enable Phase 3"** on DroidDive's Home screen.

---

## 4. Safety, Self-Updates & Connection Diagnostics (안전·업데이트·연결 진단)

1. **Irreversible Actions (`outcome` Rule)**:
   - Before retrying a payment, transfer, message send, order, or delete, inspect `outcome`:
     - `"not_sent"` (including `stale_scene`): Safe to inspect and retry.
     - `"sent"` or `"unknown"`: **NEVER blindly retry!** Inspect the current screen (`dive_delta` or `vision_frame`) first to confirm whether the action already happened.
2. **Sensitive App Guard**:
   - If DroidDive returns `blocked_by: "sensitive_app"` (banking, password managers, auth apps), stop immediately and ask the user to handle it directly. Never try to bypass the guard.
3. **Self-Update Awareness (DroidSVN-style)**:
   - `status.update` reports `{ current, version_code, available, latest }`. If `available: true`, you may notify the user or (if permitted) trigger the `update` tool; DroidDive verifies SHA-256 + matching signing certificate and auto-restarts after install.
4. **Connection Troubleshooting**:
   - If reconnection keeps failing, ask the user to open **Settings → Network → Connection diagnostics** in DroidDive before restarting, tap **Check Public Funnel** if available, and tap **Copy diagnostics** to share only what they choose.

---

## 5. Multi-Agent Quick Setup (Pickle / Dots / Muse / Gemini)

- **Pickle (피클)** / **Antigravity**: Install `SKILL.md` into your agent skills folder (`~/.config/pickle/skills/droiddive/SKILL.md` or Antigravity Skills). Connect the DroidDive MCP URL shown on the phone's Home card.
- **OpenAI Dots (닷츠)**: Add DroidDive MCP server URL in Connectors/MCP settings, and paste Sections 1–4 of this `SKILL.md` into Custom Instructions / Project Instructions.
- **Meta Muse (뮤즈)**: Add DroidDive MCP endpoint and attach this `SKILL.md` as the agent's Android Automation System Prompt / Tool Playbook.
- **Google Gemini (제미나이)**: Create a Gem (or Gemini CLI `GEMINI.md` / Antigravity skill), attach the DroidDive MCP server, and paste this `SKILL.md` into the Gem Instructions.

> **User Quick Commands (사용자 단축 명령어 예시)**
> - `"Phase 2로 진행해"` / `"Use Phase 2"` → Zero-JS 터보 텍스트/배치 모드 강제
> - `"Phase 3로 진행해"` / `"Use Phase 3"` → 변화 영역 델타 비전 모드 강제
> - `"자동 모드로 전환"` / `"Auto mode"` → 화면/작업별 Phase 2 ↔ Phase 3 자동 선별
