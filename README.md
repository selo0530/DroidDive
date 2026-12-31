# DroidDive

> **Skydive-Speed Android MCP Server & Automation Engine (Phase 2 Turbo Tree + Phase 3 Changed-Region Delta Vision & WebRTC H.264)**
>
> **안드로이드 스마트폰을 Skydive처럼 초고속으로 제어하는 독립 실행형 MCP 서버 (Phase 2 터보 배치/UI 델타 + Phase 3 변화 영역 델타 비전 & WebRTC H.264)**

[![Platform](https://img.shields.io/badge/Android-9.0%2B%20(API%2028%2B)-3DDC84?logo=android)](https://github.com/selo0530/DroidDive/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Languages](https://img.shields.io/badge/i18n-한국어%20%7C%20English-orange)](#)

---

## 한국어 소개 (Korean Overview)

**DroidDive**는 MIT 오픈소스 [DroidPod](https://github.com/HyunSeob/droidpod)를 기반으로, AI 에이전트(피클, Dots, 뮤즈, 제미나이, Antigravity 등)가 안드로이드 스마트폰을 **OpenAI Skydive 수준의 반응 속도**로 조작할 수 있도록 **Phase 2와 Phase 3 고속 제어 엔진을 모두 통합**한 경량 안드로이드 APK 프로젝트입니다.

### 핵심 기능
1. **Phase 2 — Zero-JS 터보 배치 & 이벤트 기반 UI 델타 (~50–150ms)**
   - **`act` (`POST /dive/act`)**: TypeScript 컴파일(`libtsgo`)과 Goja VM 기동을 완전히 건너뛰고 Java 접근성 서비스에서 `ops[]`를 원자적으로 즉시 실행합니다 (32ms 터보 탭 + `scene_rev` 낙관적 화면 잠금으로 오클릭 방지).
   - **`dive_delta` (`GET /dive/events`)**: 고정 `sleep` 폴링 대신 `AccessibilityEvent` 발생 즉시 깨어나 변경된 UI 트리 줄(`added_lines` / `removed_lines`)만 증분 반환하며, 화면 특성에 따라 `recommended_phase` (`phase2` / `phase3`)를 자동 추천합니다.
2. **Phase 3 — 변화 영역(Dirty-Tile) 델타 비전 & WebRTC H.264**
   - **Skydive 스타일 변화 영역 전송 (`DirtyRegionEncoder`)**: 화면 전체를 매번 재전송하지 않고 **64×64 타일 FNV-1a 해시 비교**를 통해 변화가 없으면 **0바이트(`unchanged: true`)**, 부분 변화 시 **변화된 영역만 정밀 크롭(`dirty_crop` + `dirty_rects[]`)** 하여 JPEG로 전송합니다.
   - **옵트인 무쿨다운 라이브 비전 (`LiveVisionCapture`)**: 홈 화면에서 **"Phase 3 켜기"**를 누르면 Android 14+ 단일 `VirtualDisplay` 규격을 준수하는 `MediaProjection` 캡처(333ms 쿨다운 제거)와 하드웨어 `MediaCodec` H.264 스트림(`POST /dive/rtc`, Pion WebRTC v4 + `"dive"` DataChannel)이 활성화됩니다.
3. **AI 에이전트 자동 선별 + 사용자 수동 지정 (`SKILL.md`)**
   - 기본값은 **자동 선별**: 일반 앱(설정, 카카오톡, 메신저, 쇼핑, 웹)은 **Phase 2**, 게임·캔버스·지도·비정형 UI나 `no_match` 발생 시 **Phase 3**로 자동 승격합니다.
   - 사용자가 *"Phase 2로 진행해"* 또는 *"Phase 3로 진행해"*라고 요청하면 즉시 해당 모드로 고정합니다.
4. **앱 내 자체 업데이트 & 자동 재실행**
   - 상단 바에 현재 버전(`v1.0.4`)을 상시 표시합니다.
   - `version.json`(main 브랜치) + GitHub Releases 이중 소스 업데이트 확인, SHA-256 + 동일 서명 인증서 검증 후 앱 내 설치 및 `ACTION_MY_PACKAGE_REPLACED` 자동 재실행·완료 토스트를 제공합니다.
5. **독립 패키지 & 한국어/영어 완전 지원**
   - 패키지 ID `com.droiddive.app`으로 기존 DroidPod와 같은 기기에 동시 설치 가능하며, 백그라운드 관리형 브라우저(Cefrium)와 한국어/영어 UI를 모두 지원합니다.

---

## English Overview

**DroidDive** is a standalone Android MCP server APK (built on MIT-licensed [DroidPod](https://github.com/HyunSeob/droidpod)) that brings **Skydive-class speed** to AI agents (Pickle, OpenAI Dots, Meta Muse, Google Gemini, Antigravity) by combining **both Phase 2 and Phase 3 speed engines**, **changed-region delta streaming**, and **off-screen background managed browsing** in one app.

### Key Features
- **Phase 2 — Zero-JS Atomic Micro-Actions & Event-Driven UI Delta (~50–150ms)**
  - `act` MCP tool & `POST /dive/act`: Executes declarative `ops[]` directly in Java with 32ms turbo taps and optimistic `scene_rev` guards (`stale_scene` abort), completely bypassing `libtsgo` typechecking and Goja startup.
  - `dive_delta` MCP tool & `GET /dive/events`: Wakes immediately on Android `AccessibilityEvent`, computes incremental line diffs (`added_lines` / `removed_lines`), and emits `recommended_phase` (`"phase2"` vs `"phase3"`).
- **Phase 3 — Changed-Region Dirty-Tile Delta Vision & WebRTC H.264**
  - `DirtyRegionEncoder` + `vision_frame` MCP tool & `GET /dive/vision/stream`: Hashes 64×64 pixel tiles (FNV-1a 64-bit) to transmit **0 bytes** on unchanged frames (`unchanged: true`) or **tight dirty bounding-rect JPEG patches** (`delta_mode: "dirty_region"`, `patch_x/y/width/height`) when ≤65% of the screen changes.
  - Optional 1-tap **Live Vision** (`MediaProjection` on a single Android 14+-compliant `VirtualDisplay`) eliminates the 333ms `AccessibilityService.takeScreenshot()` cooldown and streams hardware `MediaCodec` H.264 over WebRTC (`POST /dive/rtc` via Pion WebRTC v4 + `"dive"` DataChannel).
- **Automatic Phase 2 ↔ Phase 3 Routing + User Override (`SKILL.md`)**
  - Agents automatically choose Phase 2 for accessible native/web UIs and escalate to Phase 3 for games, canvas/OpenGL/Flutter, maps, or untagged icon grids — while always honoring explicit user requests (`"Use Phase 2"`, `"Use Phase 3"`).
- **In-App Self-Update & Auto-Restart**
  - Visible version badge in the top bar, dual-source update check (`version.json` + GitHub Releases), SHA-256 + signing certificate verification, in-app `PackageInstaller` install, and automatic relaunch with post-update toast.
- **Bilingual (Korean & English)** UI, notifications, and agent skill documentation.

---

## Architecture (아키텍처)

```mermaid
flowchart LR
    Agent["AI Agent (Pickle / Dots / Muse / Gemini / Antigravity)<br/>with SKILL.md (Auto Phase 2 ↔ Phase 3)"]
    MCP["tsfunnel (Go MCP + HTTP + Pion WebRTC v4)<br/>/mcp · /dive/act · /dive/events · /dive/vision/stream · /dive/rtc"]
    P2["Phase 2: DiveEngine.java<br/>Zero-JS Atomic Batch + Event-Driven UI Delta"]
    P3["Phase 3: LiveVisionCapture + DirtyRegionEncoder<br/>64x64 Tile Hash Delta + Hardware H.264"]
    UPD["In-App Self-Updater<br/>version.json + GitHub Releases + Auto-Restart"]

    Agent <-->|"MCP / SSE / WebRTC"| MCP
    MCP <-->|"Unix Socket RPC"| P2
    MCP <-->|"Unix Socket + 127.0.0.1:18889 H.264"| P3
    UPD -.->|"PackageInstaller + MY_PACKAGE_REPLACED"| MCP
```

---

## Quick Start (설치 및 사용 방법)

### 1. Install APK (APK 설치)
1. Download the latest `DroidDive-vX.Y.Z-arm64.apk` from [GitHub Releases](https://github.com/selo0530/DroidDive/releases).
2. Install on Android 9+ (Android 13+: enable *Allow restricted settings* in App Info before turning on Accessibility).
3. Complete the 5-step setup in DroidDive (Notifications, Accessibility, Notification Access, Battery, Tailscale).
4. *(Optional for Phase 3 zero-cooldown 30fps & WebRTC H.264)* Tap **"Phase 3 켜기 / Enable Phase 3"** on the Home screen.

### 2. Connect AI Agent with `SKILL.md` (AI 에이전트에 스킬 적용)
Use [`SKILL.md`](SKILL.md) with your agent:
- **Antigravity / Pickle (피클)**: Install [`SKILL.md`](SKILL.md) as a skill and add your phone's DroidDive MCP URL.
- **OpenAI Dots (닷츠)**: Add the DroidDive MCP URL and paste [`SKILL.md`](SKILL.md) into Project/Custom Instructions.
- **Meta Muse (뮤즈)**: Add the DroidDive MCP endpoint and attach [`SKILL.md`](SKILL.md) to the agent's system playbook.
- **Google Gemini (제미나이)**: Create a Gem (or `GEMINI.md`), attach the DroidDive MCP server, and paste [`SKILL.md`](SKILL.md).

---

## Building from Source (소스 빌드)

```bash
# 1. Cross-compile Go tsfunnel engine for arm64 Android
cd tsfunnel
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. Build Android release APK (requires JDK 25 & Android SDK 36)
cd ../android-app
ANDROID_HOME=/opt/android-sdk ./gradlew tsfunnelLibrary assembleRelease

# 3. Sign with your persistent release keystore (required for in-app self-updates)
# Keep your keystore safe — Android only allows self-updates signed with the same key!
$ANDROID_HOME/build-tools/36.0.0/zipalign -p 4 \
  build/outputs/apk/release/droiddive-release-unsigned.apk \
  DroidDive-aligned.apk
$ANDROID_HOME/build-tools/36.0.0/apksigner sign \
  --ks droiddive-release.keystore \
  --out DroidDive-v1.0.4-arm64.apk \
  DroidDive-aligned.apk
```

---

## Credits & License

- Built on [DroidPod](https://github.com/HyunSeob/droidpod) by HyunSeob (MIT License — see [`LICENSE_DROIDPOD`](LICENSE_DROIDPOD)).
- Background managed browser runs on Cefrium (LGPL-3.0-or-later) including CEF and Chromium (BSD-3-Clause).
- Released under the [MIT License](LICENSE).
