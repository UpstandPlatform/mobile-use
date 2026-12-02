<div align="center">
  <h1>mobile-use</h1>
  <p><strong>Control physical Android phones and iPhones from AI agents or an operator console.</strong></p>
  <p>Run a zero-config workstation daemon with QR Wi-Fi pairing and WebRTC screen streaming, or connect device hosts to a private deployment via MCP and HTTP APIs.</p>

  <p>
    <a href="https://github.com/UpstandPlatform/mobile-use/releases"><img src="https://img.shields.io/github/v/release/UpstandPlatform/mobile-use?style=flat-square" alt="Latest Release" /></a>
    <a href="docs/verification.md"><img src="https://img.shields.io/badge/platform-Android%20%7C%20iOS-blue?style=flat-square" alt="Supported Platforms" /></a>
  </p>

  <p>
    <a href="#quickstart-in-3-steps"><strong>Quickstart →</strong></a> ·
    <a href="https://github.com/UpstandPlatform/mobile-use/releases">Downloads</a> ·
    <a href="#connect-an-ai-agent-codex-claude-cursor">MCP Setup</a> ·
    <a href="docs/operations.md">Deployment Guide</a> ·
    <a href="docs/verification.md">Verification Matrix</a>
  </p>
</div>

---

## Quickstart in 3 Steps

1. **Download your binary** from [GitHub Releases](https://github.com/UpstandPlatform/mobile-use/releases) (`amd64` for Intel/AMD PCs, `arm64` for Apple Silicon/ARM64) and extract the archive.
2. **Start the workstation daemon & console** (provisions local credentials, LAN TLS + mDNS discovery, and opens the web UI):

```sh
./mobile-use up
```

*(On Windows, run `.\mobile-use.exe up`. To run steps separately, execute `./mobile-use init`, `./mobile-use serve`, and `./mobile-use ui`.)*

3. **Pair a phone** from the browser console using **+ Add device** (scan a QR code over Wi-Fi or connect via USB/Wireless ADB) and approve the session on-device.

> **Upgrading:** From `v0.2.5+`, run `./mobile-use upgrade` to download and verify the latest release automatically (`./mobile-use upgrade --check` to preview).

---

## Architecture Overview

```mermaid
flowchart LR
    Agent[MCP Agent] -->|Sessions & Actions| Service[mobile-use Service]
    Console[Operator Console] -->|Approval & Live View| Service
    Connector[Device Connector] -->|Local API / mTLS| Service
    Service -->|Authorized Commands| Connector
    Connector -->|ADB / Control Helper| Android[Android]
    Connector -->|Appium / WebDriverAgent| iPhone[iPhone]
    Companion[Android Companion APK] -->|HTTPS / WebRTC / Sensors| Service
    Service -->|Approved Requests| Companion
```

---

## Choose Your Connection Mode

| Goal | Required Components | Device Requirements |
| :--- | :--- | :--- |
| **Android Screen, Camera & UI Control (No Cable)** | Desktop binary + Signed Companion APK | Android 14+, LAN Wi-Fi or trusted HTTPS endpoint, on-device approval |
| **Android Gestures, App Install/Reset & WebView** | Desktop binary + Android SDK Platform Tools (`adb`) | Authorized USB Debugging or Wireless ADB |
| **iPhone Automation** | macOS binary + Xcode + Appium XCUITest + signed WebDriverAgent | Mac trust + iPhone Developer Mode |
| **Private Team / Fleet Deployment** | Docker / Helm chart + PostgreSQL + OIDC + Device Connector | Network reachability between private service, agents, and connectors |

---

## Connect an AI Agent (Codex, Claude, Cursor)

Use `computer_use` over MCP, `mobile-use computer` in the terminal, or the Python and TypeScript drivers for an observe → act → verify loop. See the [computer-use guide](docs/computer-use.md) for screenshot coordinates, batches, and OpenAI SDK integration.

Open **MCP & Agents** in the desktop console or run `./mobile-use mcp-config` to print exact `stdio` commands for your environment:

```sh
# Codex CLI
codex mcp add mobile-use -- /absolute/path/mobile-use mcp

# Claude Code
claude mcp add --transport stdio mobile-use -- /absolute/path/mobile-use mcp
```

*   **Local vs. Remote:** Workstation installs load local agent tokens automatically. To target a remote server, run `./mobile-use remote set --url https://... --token <TOKEN>` (or set `MOBILE_USE_URL` and `MOBILE_USE_TOKEN`).
*   **Session Consent Model:** Personal devices require explicit on-device owner approval per session; Dedicated devices follow pre-authorized policy grants.

```mermaid
flowchart LR
    Request[Agent Requests Access] --> Profile{Device Profile}
    Profile -->|Personal| Consent[Owner Approves on Phone]
    Profile -->|Dedicated| Grant[Policy Auto-Grants]
    Consent --> Lease[Active Session Lease]
    Grant --> Lease
    Lease --> Control[Observe & Act via MCP]
    Control --> End[Stop or Expire]
```

### MCP Capabilities & Guardrails

*   **App Discovery & Launch (`apps_list`, `app_launch`):** Available immediately after pairing.
*   **UI Tree & Accessibility Actions (`ui_find`, `ui_action`):** Enabled via **Settings → Accessibility → mobile-use device control**. Returns up to 200 matches with fresh `frame_id` verification before tapping, double-tapping, long-pressing, or scrolling.
*   **Multi-Touch & Coordinates (`touch_gesture`, `keyboard_type`, `navigation_key`):** Uses normalized viewport coordinates (`0.0` to `<1.0` from top-left) and requires a fresh `frame_id` + unique `operation_id` per action.
*   **Dedicated App Management (`apps_catalog`, `app_install`, `app_reset`):** Supported over ADB on **Dedicated** devices configured with `--android-catalog` and **Approved app install/reset** grants.
*   **Live Screen Capture:** Requested separately and gated by Android's MediaProjection prompt (requires an unlocked screen).

---

## Device Setup Guides

### 1. Pair the Android Companion (QR Code or Wi-Fi Discovery)

1. Install `mobile-use-companion-<version>.apk` on **Android 14+** (signed with the [Android release certificate](deploy/android-release-certificate.pem)).
2. Click **+ Add device → Companion (QR & Wi-Fi)** in the console or run `./mobile-use pair` to display a QR code and 8-character pairing code (`XXXX-XXXX`).
3. Open **mobile-use** on your phone and tap **Scan QR code** (or select your workstation under **Nearby on Wi-Fi** via mDNS `_mobile-use._tcp`).
4. **Enable UI Control & Streaming:**
   * Turn on **Settings → Accessibility → mobile-use device control** to allow UI inspection and gestures.
   * Tap **Share screen** on the active session card and accept Android's capture prompt for WebRTC live viewing.
5. **Optional Background Polling:** Enable **Background connection** in the app, allow notifications, and set battery usage to **Unrestricted** to receive lock-screen approval alerts while away from the app. *(See [Verification Steps](#verify-background-access) below.)*

### 2. Control Android over USB or Wi-Fi ADB

1. Install [Android SDK Platform Tools](https://developer.android.com/tools/releases/platform-tools) and add `adb` to your `PATH`.
2. Enable **USB debugging** or **Wireless debugging** in Android Developer Options:
   ```sh
   ./mobile-use wifi scan
   ./mobile-use wifi pair HOST:PAIRING_PORT 123456
   ./mobile-use wifi connect HOST:DEBUG_PORT
   ```
3. Verify connectivity with `./mobile-use devices` or `./mobile-use doctor`, then enroll via `./mobile-use enroll <DEVICE_ID>` (or in the console).
4. Grant agent access under **Agent grants → + Allow local-agent (MCP)** (or `--grant local-agent=...`).
5. **Optional Helper Flags:**
   * Install `mobile-use-control-<version>.apk` (`adb install -r <apk>`) and pass `--android-control-helper` for Unicode text and multi-touch gestures.
   * Download `scrcpy-server-v4.0` from [scrcpy releases](https://github.com/Genymobile/scrcpy/releases/tag/v4.0) and pass `--scrcpy-server /path/to/scrcpy-server-v4.0` for ADB WebRTC video.

### 3. Connect an iPhone (macOS)

1. Install Xcode and a compatible Appium XCUITest driver on a Mac, and provision a signed **WebDriverAgent**.
2. Start Appium on loopback and launch the daemon with `--appium` and `--ios-config`.
3. See the [iPhone Connector Guide](docs/operations.md#iphone-connector) and [Verification Status](docs/verification.md) for physical device setup.

---

## Private Server Deployment (Docker & Kubernetes)

Authenticate to GitHub Container Registry (`read:packages`) to pull `ghcr.io/upstandplatform/mobile-use:<version>` (or load an offline archive with `docker load -i <oci-linux-archive.tar.gz>`).

1. Copy [deploy/mobile-use.env.example](deploy/mobile-use.env.example) outside the bundle and configure PostgreSQL, HTTPS TLS certificates, OIDC issuer/audience, and the connector CA.
2. Start the stack:

```sh
docker compose --env-file /path/to/mobile-use.env -f deploy/compose.yaml up -d --no-build
```

For Kubernetes deployments, use the Helm release archive with `imagePullSecrets` and TLS/database secrets as documented in the [Private Deployment Guide](docs/operations.md#private-service-and-connectors).

---

## Build from Source & Project Layout

**Prerequisites:** Go `1.26+`, Node.js `24+`, JDK `17`, and Android SDK `36`.

```sh
npm --prefix web ci && npm --prefix web run build
go build -o mobile-use ./cmd/mobile-use
go test ./... -count=1

cd android
./gradlew :companion:assembleDebug :companion:lintDebug :control:assembleDebug
```

*(On Windows, use `-o mobile-use.exe` and `gradlew.bat`. Check archive integrity against `SHA256SUMS` using `shasum -a 256`, `sha256sum`, or `Get-FileHash -Algorithm SHA256`.)*

### Reference & Deployment Notes

*   **Release & Verification:** See [docs/release.md](docs/release.md) and [docs/verification.md](docs/verification.md).
*   **Marketing Landing Site:** Located in [landing/mobile-use-landing](landing/mobile-use-landing/README.md). Import the repository root (`.`) into Vercel; [vercel.json](vercel.json) routes public paths to the Next.js landing app while keeping the device server, console, and SDKs isolated.

<details>
<summary><strong>Checklist: Verify Android Background Access</strong></summary>

1. Pair the phone, enable **Background connection**, and allow notifications. Background the app via Home gesture and verify Android's ongoing notification remains active.
2. Start a session from the console; confirm a privacy-masked approval notification appears on the lock screen, tap **Review**, and test Approve/Deny (repeat for camera/mic requests).
3. Accept Android's screen-capture prompt and verify live frames in the console. Lock the screen to confirm the persistent sharing indicator (black frames while powered off are an Android OS limitation).
4. Toggle **Background connection** off and confirm the ongoing notification disappears.

</details>
