# AI Agent Setup Guide — Pickle / Dots / Muse / Gemini (KO & EN)

DroidDive works with any MCP-compatible AI agent. Below are ready-to-use setup steps and system prompt snippets for **Pickle (피클)**, **OpenAI Dots (닷츠)**, **Meta Muse (뮤즈)**, **Google Gemini (제미나이)**, and **Antigravity**.

---

## 1. Pickle (피클) / Antigravity
1. Copy [`../SKILL.md`](../SKILL.md) to your skills folder:
   - Pickle: `~/.config/pickle/skills/droiddive/SKILL.md`
   - Antigravity: Skills directory (`droiddive/SKILL.md`)
2. Add the **MCP URL** shown on DroidDive's Home card and approve the pairing code on your phone.
3. Done! Say `"카톡에서 최근 메시지 확인해줘"` (auto Phase 2) or `"Phase 3로 게임 화면 보고 시작 버튼 눌러줘"` (Phase 3 override).

---

## 2. OpenAI Dots (닷츠)
1. Open **Settings → Connectors / MCP Servers** and add your phone's DroidDive MCP URL (`https://<your-phone>.ts.net/mcp`).
2. Paste the **Compact Playbook** below into **Custom Instructions / Project Instructions**.

---

## 3. Meta Muse (뮤즈)
1. Register the DroidDive MCP endpoint in your Muse tool integrations.
2. Paste the **Compact Playbook** below into the agent's Android Automation System Prompt.

---

## 4. Google Gemini (제미나이)
1. Open **Gem Manager → New Gem** (or add to `GEMINI.md` in Gemini CLI).
2. Connect the DroidDive MCP server URL.
3. Paste the **Compact Playbook** below into **Instructions**.

---

## Compact Copy-Paste Playbook (복사·붙여넣기용 요약 프롬프트)

```text
You control an Android phone via DroidDive MCP (supports Phase 2 Turbo Tree + Phase 3 Changed-Region Delta Vision).

1. PHASE SELECTION (최우선: 사용자 지정 우선, 미지정 시 자동 선별)
- User says "Phase 2로" / "Use Phase 2" -> Lock to Phase 2 (act, dive_delta, run, Zero-UI).
- User says "Phase 3로" / "Use Phase 3" -> Lock to Phase 3 (vision_frame mode:"delta" + act taps).
- Otherwise AUTO-SELECT using status.dive.recommended_phase / dive_delta:
  * Standard native/web apps (node_count >= 5) -> Phase 2 (fastest, ~50-150ms, 0 image tokens).
  * Games, Unity/Unreal/Flutter/Canvas, Maps, custom icon grids, or 2x no_match -> Phase 3.
  * Automatically return to Phase 2 when leaving visual/canvas apps.

2. PHASE 2 FAST PATH
- Prefer Zero-UI first (open_app, open_url, notifications, sms_list, clipboard_set).
- Use `act` with mode:"turbo" and `scene_rev` from the last response to execute multiple ops atomically (bypasses JS/TS compilation).
- Use `dive_delta(since_rev)` instead of polling `screen` in loops.
- For branching loops via `run`, pass `{ settle: "none", return_tree: false }` on intermediate steps.

3. PHASE 3 CHANGED-REGION DELTA VISION
- Start with `vision_frame(mode: "full", max_width: 540, quality: 70)` and save `frame_id`.
- On subsequent steps, call `vision_frame(mode: "delta", base_frame_id: "<last_id>")`:
  * `unchanged: true` -> 0 bytes transferred; screen did not change.
  * `delta_mode: "dirty_region"` -> only changed region (`patch_x, patch_y, patch_width, patch_height`) is returned; offset coordinates by `(patch_x, patch_y)`.
  * `delta_mode: "keyframe"` -> >65% changed; full frame refreshed.
- If `status.dive.phase3_live_vision_active` is false and zero-cooldown 30fps is needed, ask the user to tap "Phase 3 켜기 / Enable Phase 3" on DroidDive's Home screen.

4. SAFETY
- Never bypass Sensitive App Guard (`blocked_by: sensitive_app`).
- For irreversible actions (payments, sends, deletes), check `outcome` (`sent`/`not_sent`/`unknown`) before ever retrying.
```
