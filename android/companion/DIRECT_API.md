# Direct companion API

The Android companion can host its own authenticated HTTP API and WebSocket services. It binds to `127.0.0.1:8787`; it does not expose a phone Wi-Fi interface. A named Cloudflare Tunnel can publish that loopback service without a PC or a paired workspace. Each API request still needs the API key created in the companion.

## Enable remote access

1. Open **Direct remote API** in the companion and create an API key. Copy it before closing the reveal panel. Rotating the key revokes the previous one immediately.
2. Create a named Cloudflare Tunnel in the Cloudflare dashboard. Add a published application route for your hostname with service URL `http://127.0.0.1:8787`, then copy the tunnel token.
3. Paste the token into the companion and save it. The token and API key verifier are encrypted with Android Keystore backed AES-GCM storage. The tunnel token is removed from its private temporary file after `cloudflared` starts.
4. Turn on **Direct remote API**. Android shows an ongoing notification while the API and tunnel run. Turn it off there or from the notification to stop accepting requests.
5. Call the API at the HTTPS hostname configured for that tunnel. The app does not create the Cloudflare account, tunnel, DNS record, or hostname route; those are configured in Cloudflare.

The packaged Cloudflare Tunnel client is Cloudflare `cloudflared` 2026.11.2, built from commit `dc57315806d5faa8715f728fd37b5302c81c467b` for Android ARM64. It is not an official Cloudflare Android distribution. `scripts/build-cloudflared-android.ps1` reproduces the compressed packaged binary from the pinned upstream commit. The API works on loopback without a tunnel, but the packaged public tunnel process currently supports ARM64 Android only.

The Cloudflare public-hostname route carries JSON control, events, and webhook management. The `/v1/screen` endpoint carries a live JPEG stream. Cloudflare's published guidance says Free, Pro, and Business public hostname routes must use an eligible paid service to deliver video and other large files. Do not use this screen stream through a route/plan that does not permit video; configure an approved paid media path or a separate media transport first. This implementation does not automatically provision Cloudflare DNS or a separate video relay.

## Authentication

All `/v1` API routes, including WebSocket upgrades, require `Authorization: Bearer <api-key>`. Keys are generated with 256 bits of randomness; only a salted SHA-256 verifier is stored. There is no unauthenticated health endpoint. The direct API has no browser CORS policy. Put TLS in front of it with the named tunnel, keep the API key private, and optionally add Cloudflare Access as an additional policy layer.

Example:

```sh
curl https://phone.example.com/v1/status \
  -H 'Authorization: Bearer mua_live_…'
```

## HTTP endpoints

| Method and path | Purpose |
| --- | --- |
| `GET /v1/status` | API and phone capability state |
| `GET /v1/openapi.json` | OpenAPI description |
| `GET /v1/apps` | Launchable installed apps |
| `GET /v1/ui` | Current accessible UI tree; requires Android accessibility access and an unlocked phone |
| `POST /v1/commands` | Execute an Android companion operation |
| `GET /v1/screen-share` | Screen-share approval and active state |
| `POST /v1/screen-share` | Ask the phone owner to approve screen sharing |
| `DELETE /v1/screen-share` | Deny a pending request or stop an active share |
| `GET /v1/screen` | Authenticated WebSocket that emits JPEG screen frames after approval |
| `POST /v1/sensors/camera-photo` | Ask the phone owner to approve a one-shot camera photo |
| `POST /v1/sensors/microphone-clip` | Ask the owner to approve a 1–15 second microphone recording |
| `GET /v1/sensors/{id}` | Read a sensor request's approval/capture state |
| `GET /v1/sensors/{id}/result` | Download an approved photo or WAV clip |
| `DELETE /v1/sensors/{id}` | Cancel a pending sensor request or delete its result |
| `GET /v1/events` | Authenticated WebSocket event subscription |
| `GET /v1/webhooks` | List configured webhook destinations |
| `POST /v1/webhooks` | Register a webhook destination |
| `DELETE /v1/webhooks/{id}` | Remove a webhook destination |

Command requests use the existing Android companion operation format:

```json
{
  "operation": {
    "id": "request-123",
    "kind": "app_launch",
    "app_id": "com.example.app"
  }
}
```

Supported operation kinds are `apps_list`, `app_launch`, `observe`, `act`, `browser_contexts`, `browser_observe`, and `browser_act`. `app_terminate`, `app_install`, and `app_reset` are recognized but return Android's unsupported-operation response. A regular APK cannot provide unrestricted ADB, shell, force-stop, APK installation, or app-data reset.

Screen sharing is a separate owner-approved flow. `POST /v1/screen-share` returns a pending request and posts a notification; the owner must open the app, review it, and accept Android's MediaProjection prompt. Only then does `/v1/screen` send JPEG frames. This stream is capped at five frames per second and 1280 pixels wide. Android can revoke the capture, especially on lock or projection changes. It is not a general-purpose ADB screen mirror.

Camera photos and microphone clips also wait for an explicit in-app approval. A photo opens the system camera app; a microphone request records only after the owner accepts and grants microphone permission if needed. Sensor request approvals expire after ten minutes. Results stay in process memory for five minutes, are capped at 8 MiB each, and are fetched using the same API key. A process restart discards an uncollected media result.

These direct sensor endpoints provide one-shot photos and audio clips. The companion's existing live camera and microphone sharing still uses its paired workspace transport; it is not part of this direct API. Live screen streaming is available only over `/v1/screen` and is subject to the media-route restriction above.

## Webhooks and events

Register a webhook over the authenticated API:

```json
{
  "url": "https://hooks.example.net/mobile-use",
  "events": ["command.completed", "command.failed", "device.ui_event", "screen_share.started"]
}
```

`POST /v1/webhooks` returns a generated signing secret once. Destinations must use HTTPS on port 443, a DNS hostname, and public IP addresses. Redirects and private/local destinations are blocked. Requests include `X-Mobile-Use-Event`, `X-Mobile-Use-Event-Id`, `X-Mobile-Use-Timestamp`, and `X-Mobile-Use-Signature`. The signature is `sha256=` plus the lowercase hex HMAC-SHA256 of `<timestamp>.<raw request body>` using the webhook secret. Timestamps are Unix milliseconds; consumers should check a short freshness window and deduplicate by event ID.

The event stream emits command results, screen-share and sensor approval/lifecycle events, and rate-limited accessibility event metadata. Accessibility events include package ID and Android event type only; captured photos, audio, UI text, and screenshots are never placed in webhook event payloads. Screen images are only sent on the separately approved screen WebSocket; sensor media is returned by the separately authenticated result endpoint.

Webhook delivery retries failed HTTP responses up to five times with exponential delay. Pending deliveries are stored in the encrypted phone settings and resume the next time the remote API service starts. The bounded queue holds at most 500 deliveries; older entries can be dropped during an event burst, and an item is removed after its last retry. Webhook consumers should tolerate duplicate delivery.

## Android permission boundaries

The API key authenticates a remote caller; it does not grant Android permissions. UI inspection and actions require the user to enable the companion Accessibility Service and unlock the phone. Screen capture always asks the owner through Android's screen-capture consent dialog. Android does not guarantee an app will remain online indefinitely; battery policy, network loss, force-stop, reboot, or OS updates can interrupt the foreground service or tunnel.
