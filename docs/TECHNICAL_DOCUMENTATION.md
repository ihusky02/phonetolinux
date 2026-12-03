# Technical Documentation — PhoneToLinux (Android)

> **Google Play Permissions Declaration:** For the official permission declaration and policy compliance justification for Google Play review, see [GOOGLE_PLAY_PERMISSIONS_DECLARATION.md](GOOGLE_PLAY_PERMISSIONS_DECLARATION.md).  
> **Wersja polska:** Zobacz [DOKUMENTACJA_TECHNICZNA.md](DOKUMENTACJA_TECHNICZNA.md).

---

## 1. Introduction
**PhoneToLinux** is an Android companion application (optimized for Android 11–17 and **LineageOS 24.0 / Fairphone 5**) that acts as a local network bridge between an Android smartphone and a Linux desktop environment (`phonetolinuxdesktop`).

The app runs a persistent foreground service that exposes core phone capabilities to the desktop client over LAN:
- real-time SMS reception, thread history browsing, deletion, and sending,
- voice call alerts, remote dialing, answering/hanging up, and Bluetooth audio routing,
- status bar notification mirroring,
- contacts access and device/battery telemetry,
- remote file management via an embedded WebDAV server,
- automatic local network discovery via UDP.

All traffic stays **strictly on the local Wi-Fi network (LAN)** with zero cloud intermediaries.

---

## 2. Architecture Overview

The codebase is written in **Kotlin 2.0.21** with **Jetpack Compose** and follows a service-oriented, plugin-endpoint architecture.

### Module Structure
- **`pl.stanislawtlolka.phonetolinux` (`MainActivity`, `SmsHandler`, `EndpointHandler`, `ContactsEndpoint`, `PingEndpoint`, `HttpUtils`)**: app entry point, permission onboarding, system setup diagnostics, SMS provider access, and HTTP/localization utilities.
- **`pl.stanislawtlolka.phonetolinux.ui.theme`**: Jetpack Compose screens (`PairingScreen`, Material 3 theme).
- **`pl.stanislawtlolka.phonetolinux.service`**:
  - `PhoneServerService` — core foreground service (HTTP + SSE + WebDAV + UDP + telephony state monitoring).
  - `NotificationBridgeService` — `NotificationListenerService` forwarding Dialer and Messaging alerts.
  - `LineageNotificationClassifier` — notification classifier tuned for LineageOS 24.0 system packages (`com.android.dialer`, `com.android.messaging`) and generic AOSP/third-party apps.
  - `SmsBroadcastReceiver` — `SMS_RECEIVED` broadcast receiver complementing notification mirroring (delivers incoming SMS even when Messaging is open in the foreground).
- **`pl.stanislawtlolka.phonetolinux.endpoints`**: modular REST API endpoint handlers.
- **`pl.stanislawtlolka.phonetolinux.server`**: embedded `WebDavServer` built on NanoHTTPD.
- **`pl.stanislawtlolka.phonetolinux.security`**: `UdpDiscoveryServer` (HMAC-SHA256), `PairingManager`, `XSignature`.
- **`pl.stanislawtlolka.phonetolinux.network` & `data`**: Retrofit client (`PairingApiService`) and pairing DTOs (`PairingRequest`).

---

## 3. Key Components

### 3.1. `MainActivity`
Implements a three-step onboarding and management flow:
1. **Runtime Permissions (`PermissionRequestScreen`)** — checks and requests API-appropriate runtime permissions, including `ACCESS_LOCAL_NETWORK` on Android 17 (API 37), `BLUETOOTH_*`, `POST_NOTIFICATIONS`, and `READ_MEDIA_*`.
2. **Desktop Pairing (`PairingScreen`)** — sends `POST /pair/` containing the 6-digit PIN and hardware metadata collected by `DeviceInfoEndpoint.collectDeviceInfo`.
3. **Management Dashboard (`MainScreen`)** — displays live service state and system integration diagnostics:
   - Notification Listener status (`enabled_notification_listeners`) with one-tap shortcuts to Notification Listener settings and App Info (for unlocking Android 13–17 / LineageOS "Restricted settings" on sideloaded builds),
   - Battery optimization exemption status (`isIgnoringBatteryOptimizations`).

### 3.2. `PhoneServerService`
Foreground service declared with `foregroundServiceType="connectedDevice"` and designed to be idempotent across repeated `onStartCommand` invocations:
- **HTTP Server (Port `5000`)**: `ServerSocket` bound with `reuseAddress = true`, matching request paths cleanly against registered `EndpointHandler` plugins.
- **SSE Event Stream (`GET /sms_stream`)**: long-lived `text/event-stream; charset=UTF-8` stream with periodic `: ping` keepalives and safe JSON serialization via `org.json.JSONObject`.
- **Event Deduplication**: short sliding-window deduplication (4 s for SMS, 1.5 s for call events) prevents duplicates between `SmsBroadcastReceiver`, `NotificationBridgeService`, and `TelephonyCallback`, and avoids downgrading a resolved caller identity back to `"Unknown"`.
- **Telephony Monitoring**:
  - `TelephonyCallback.CallStateListener` (Android 12+) and `PhoneStateListener` fallback (older APIs),
  - dynamically registered `ACTION_PHONE_STATE_CHANGED` receiver (`ContextCompat.RECEIVER_EXPORTED`) extracting `EXTRA_INCOMING_NUMBER` and resolving contact display names via `ContactsContract.PhoneLookup`.
- **WebDAV Server (Port `5001`)**: hosted alongside the HTTP server via `WebDavServer`.
- **UDP Discovery (Port `8889`)**: `UdpDiscoveryServer` backed by a `WifiManager.MulticastLock` so Wi-Fi chipsets (such as Qualcomm QCM6490 on Fairphone 5) continue receiving local UDP discovery packets while idle or screen-off.

### 3.3. `NotificationBridgeService` & `LineageNotificationClassifier`
Extends `NotificationListenerService` with dedicated handling for **LineageOS 24.0 (Android 17)** stock apps alongside general Android dialers and messaging apps:
- **LineageOS Dialer (`com.android.dialer`)**:
  - `phone_incoming_call` channel → `incoming_call` event,
  - `phone_ongoing_call` channel → `call_active` event (preventing ongoing call timer updates from re-triggering `incoming_call`),
  - `phone_missed_call`, voicemail, and call recording channels → ignored,
  - caller resolution via `Notification.EXTRA_CALL_PERSON` (`CallStyle`, Android 12–17) with fallback to `EXTRA_TITLE`,
  - tracks active call notification keys (`activeCallNotificationKeys`) so `onNotificationRemoved` only emits `call_ended` when a real active/ringing call notification ends.
- **LineageOS Messaging (`com.android.messaging`) & SMS Apps**:
  - ignores `FLAG_GROUP_SUMMARY` group summary notifications and `CATEGORY_PROGRESS`,
  - extracts the latest message from `Notification.EXTRA_MESSAGES` (`MessagingStyle`, supporting `sender_person` / `sender` / `text`) with fallback to `EXTRA_TITLE` and `EXTRA_TEXT` / `EXTRA_BIG_TEXT`.

### 3.4. `SmsBroadcastReceiver`
Handles `android.provider.Telephony.SMS_RECEIVED` (guarded by `android.permission.BROADCAST_SMS`):
- reassembles multipart SMS segments per originating address,
- resolves contact display names when `READ_CONTACTS` is granted,
- dispatches to `PhoneServerService.broadcastSms(...)`, ensuring immediate delivery to the desktop even when Messaging is open in the foreground and suppresses notifications.

> **Android 17 (API 37) Note:** Android 17 introduces a delay for standard OTP SMS broadcasts delivered to non-default SMS apps via `SMS_RECEIVED`. Combining `NotificationBridgeService` and `SmsBroadcastReceiver` with server-side deduplication ensures reliable, timely delivery across both foreground and background states.

---

## 4. Network Communication & API Endpoints

### 4.1. HTTP REST API (Port `5000`)

| Path | Method | Handler | Description |
| :--- | :--- | :--- | :--- |
| `/ping` | `GET` | `PingEndpoint` | Connectivity check (`phonetolinux-server-found`). |
| `/device/info` | `GET` | `DeviceInfoEndpoint` | Returns JSON device identity (`deviceName`, `manufacturer`, `brand`, `model`, `deviceCode`, `androidVersion`) and battery status (`batteryLevel`, `isCharging`). |
| `/contacts` | `GET` | `ContactsEndpoint` | Returns a properly JSON-escaped array of contacts (`name`, `phone`). |
| `/conversations` | `GET` | `ConversationsEndpoint` | Lists recent SMS conversation threads (`number`, `address`, `lastMessage`, `date`, `isRead`). |
| `/chathistory?number=...` | `GET` | `ChatHistoryEndpoint` | Full SMS history for a phone number or contact name (`text`, `isOutgoing`). |
| `/messages?address=...` | `GET` | `MessagesEndpoint` | Full SMS history for a given address/sender. |
| `/send_sms?number=...&message=...` | `GET` | `SendSmsEndpoint` | Dispatches single or multipart SMS via `SmsManager`. |
| `/delete_conversation?address=...` | `DELETE` | `DeleteConversationEndpoint` | Deletes SMS threads matching a phone number or alphanumeric sender ID. |
| `/call?number=...` / `/call?action=answer\|end\|reject` | `GET` | `CallEndpoint` | Places calls (`TelecomManager.placeCall`), answers ringing calls (`acceptRingingCall`), or ends calls (`endCall`) with media key fallbacks. |
| `/bluetooth_audio?state=on\|off` | `GET` | `BluetoothAudioEndpoint` | Toggles Bluetooth call audio routing (Android 12–17: `availableCommunicationDevices` + `setCommunicationDevice` / `clearCommunicationDevice` for `TYPE_BLUETOOTH_SCO` and `TYPE_BLE_HEADSET`; legacy SCO fallback on API < 31). |
| `/sms_stream` | `GET` | `PhoneServerService` | Persistent Server-Sent Events (SSE) stream for real-time events. |

### 4.2. Real-time SSE Events (`/sms_stream`)
Each packet uses `data: <JSON>\n\n` (serialized via `JSONObject`):
- `{"event":"incoming_sms","sender":"...","message":"..."}`
- `{"event":"incoming_call","number":"..."}`
- `{"event":"call_active","number":"..."}`
- `{"event":"call_ended","number":""}`

### 4.3. Embedded WebDAV Server (Port `5001`)
`WebDavServer` (NanoHTTPD) supports `OPTIONS`, `HEAD`, `PROPFIND`, `GET`, `PUT`, `MKCOL`, and `DELETE`:
- thread-safe RFC 1123 date formatting (`ThreadLocal<SimpleDateFormat>`),
- XML entity escaping and percent-encoded `<d:href>` paths for filenames containing spaces or special characters in Nautilus, Dolphin, and Thunar,
- canonical path validation to prevent path traversal outside external storage,
- clean `403 Forbidden` responses when Android Scoped Storage restricts access.

### 4.4. UDP Auto-Discovery (Port `8889`)
`UdpDiscoveryServer` listens for `DISCOVER_PHONETOLINUX_REQUEST:<NONCE>` broadcasts and replies with `PHONETOLINUX_RESPONSE:<HMAC-SHA256>`.

---

## 5. Permissions & Android 17 / LineageOS 24.0 Compatibility

### Networking & Connectivity
- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`
- `ACCESS_LOCAL_NETWORK` — **required on Android 17 (API 37 / LineageOS 24.0)** for LAN socket, HTTP, WebDAV, and UDP traffic
- `android:networkSecurityConfig="@xml/network_security_config"` and `android:usesCleartextTraffic="true"` for local LAN HTTP communication

### SMS, Contacts & Telephony
- `READ_SMS`, `RECEIVE_SMS`, `SEND_SMS`
- `READ_CONTACTS`
- `READ_PHONE_STATE`, `READ_CALL_LOG`, `CALL_PHONE`, `ANSWER_PHONE_CALLS`, `MANAGE_OWN_CALLS`

### Media & Storage (Google Play / F-Droid Compliant)
- `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, `READ_MEDIA_VISUAL_USER_SELECTED`
- `READ_EXTERNAL_STORAGE` (maxSdkVersion 32), `WRITE_EXTERNAL_STORAGE` (maxSdkVersion 29)

### Background Services, Bluetooth & Power
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`
- `BIND_NOTIFICATION_LISTENER_SERVICE`
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WAKE_LOCK`
- `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE` (`BLUETOOTH`/`BLUETOOTH_ADMIN` for API <= 30)

### LineageOS Sideloading Note
On Android 13–17 / LineageOS 24.0, manually sideloaded APKs have Notification Listener access restricted by default. To enable it:
1. Open **App info** (shortcut available directly on the PhoneToLinux main dashboard).
2. Tap the `⋮` overflow menu in the top-right corner → **Allow restricted settings**.
3. Enable **Notification access** and disable battery optimization for reliable background operation.

---

## 6. Build, ProGuard/R8 & Testing

### Technology Stack
- **Language:** Kotlin `2.0.21` (JVM Target `17`)
- **AGP / Gradle:** Android Gradle Plugin `8.7.3`, Gradle `8.11.1`
- **SDK:** `minSdk = 30` (Android 11), `compileSdk = 35`, `targetSdk = 36` (with runtime handling for Android 17 / API 37)
- **Key Libraries:** Jetpack Compose (BOM `2024.06.00`, Material 3), NanoHTTPD `2.3.1`, Retrofit `2.11.0`, Gson `2.11.0`, Kotlin Coroutines

### R8 / ProGuard Rules (`app/proguard-rules.pro`)
Release builds (`isMinifyEnabled = true`, `isShrinkResources = true`) preserve:
- NanoHTTPD classes (`fi.iki.elonen.**` and `org.nanohttpd.**`),
- Gson DTO models (`pl.stanislawtlolka.phonetolinux.data.**`, `DeviceInfoPayload`, `FileModel`) and `@SerializedName` fields.

### Unit Tests & Verification
JUnit tests under `app/src/test/` verify:
- `LineageNotificationClassifierTest` — LineageOS Dialer (`phone_incoming_call`, `phone_ongoing_call`, `phone_missed_call`) and Messaging (`messaging_channel`, `FLAG_GROUP_SUMMARY`) classification,
- `WebDavServerUtilsTest` — WebDAV XML escaping and URI path encoding.

Build and test command:
```bash
./gradlew testDebugUnitTest assembleDebug
```
