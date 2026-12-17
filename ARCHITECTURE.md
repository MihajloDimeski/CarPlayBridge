# CarPlayBridge Architecture

## Overview
**CarPlayBridge** (`com.example.carplaybridge`) is a standalone Android application (`minSdk = 29`, `targetSdk = 35`) that projects an Android screen or wide-aspect automotive dashboard onto an Allwinner F133-based **7090P** portable car display (`XTDF133.img`, `WINCLMN-2512081152`) by talking to its working **Wireless CarPlay (`airplayd`)** receiver instead of its crashing Android Auto receiver.

### Design Constraints
- Standalone package (`com.example.carplaybridge`); never decompiles, modifies, or re-signs `com.google.android.projection.gearhead`.
- Never opens Android Settings, Accessibility wizards, or Switch Access via ADB or UI automation.
- All Bluetooth RFCOMM, Wi-Fi SoftAP binding, RTSP/HTTP control, HID touch reading, and H.264 video encoding execute inside `BridgeForegroundService` (`foregroundServiceType="mediaProjection|connectedDevice"`) on Kotlin Coroutines (`Dispatchers.IO`).

---

## Target Hardware & Protocol Parameters
| Component | Parameter |
| --- | --- |
| **Phone** | Xiaomi 15T Pro (HyperOS / Android 16, MediaTek Dimensity SoC) |
| **Head Unit** | 7090P (`XTDF133.img`, `WINCLMN-2512081152`) |
| **Bluetooth Target** | Name `S5` / bonded name `CAR-XTD-BT_30CE`, MAC `41:42:00:00:03:33`, RFCOMM iAP2 UUID `00000000-deca-fade-deca-deafdecacaff` |
| **Confirmed 7090P SDP UUIDs** | `00000000-deca-fade-deca-deafdecacaff` (iAP2/CarPlay), `00001101-...` (SPP), `0000110b-...` (A2DP), `0000110e-...` (AVRCP), `0000111e-...` (HFP), `00001124-...` (HID), `4de17a00-52cb-11e6-bdf4-0800200c9a66` (AA Wireless) |
| **SoftAP Wi-Fi** | Dynamic SSID `carplaywifi_XXXX`, BSSID `a4:1f:12:84:18:8d`, WPA2-PSK, 5 GHz Ch 36 (`5180 MHz`), Gateway `192.168.43.1` |
| **Video Stream** | `1152 × 432` (`160 dpi`), `30 fps`, H.264 Baseline (`video/avc`), `2 Mbps`, `KEY_I_FRAME_INTERVAL = 1`, preferred encoder `c2.android.avc.encoder` |

---

## End-to-End Connection Pipeline

```text
[MainActivity]
   └─ Runtime Permissions + MediaProjection Consent (or Car Dashboard mode)
        └─ Starts [BridgeForegroundService] (Dispatchers.IO)
              │
              ├─ 1. [Iap2BluetoothClient]
              │      • Connects insecure RFCOMM to 41:42:00:00:03:33 (UUID 00000000-deca-fade-deca-deafdecacaff)
              │      • Includes SDP UUID query helper (fetchUuidsWithSdp) + fallback RFCOMM channel probe
              │      • Sends iAP2 detect sequence (FF 55 02 00 EE 10)
              │      • Handles iAP2 Link SYN/ACK, StartIdentification/IdentificationInformation, WiFiInformation
              │      • Extracts carplaywifi_XXXX SSID & WPA2 passphrase (Logcat: CarPlayBridge.iAP2)
              │
              ├─ 2. [HeadUnitWifiBinder]
              │      • Builds WifiNetworkSpecifier (exact SSID or carplaywifi_ prefix + WPA2 passphrase)
              │      • Requests local-only Wi-Fi Network without NET_CAPABILITY_INTERNET (preserves cellular)
              │      • Exposes network.socketFactory & bindDatagramSocket() for all 192.168.43.1 traffic
              │
              ├─ 3. [CarPlayRtspSession]
              │      • Probes mDNS (_airplay._tcp.local) over bound network + TCP port 7000 (with fallbacks)
              │      • Executes HTTP/RTSP: GET /info -> POST /pair-setup -> POST /pair-verify -> POST /setup -> POST /record
              │      • Parses XML plist and binary plist (bplist00) responses for video dataPort, eventPort, hidPort
              │      • Runs 2s POST /feedback keepalive + HID touch TCP listener (Logcat: CarPlayBridge.RTSP)
              │
              ├─ 4. [VideoStreamEncoder] (+ optional [CarDashboardPresentation])
              │      • Configures MediaCodec c2.android.avc.encoder (fallback: video/avc) at 1152x432@30fps Baseline
              │      • Attaches 1152x432 (160 dpi) VirtualDisplay from MediaProjection or CarDashboardPresentation
              │      • Caches SPS/PPS and streams Annex-B H.264 NAL frames to negotiated video TCP socket
              │
              └─ 5. [TouchAccessibilityService]
                     • Receives CarPlayTouchEvent (DOWN/MOVE/UP) from CarPlayRtspSession via TouchEventBridge
                     • Scales 1152x432 head unit coordinates to active Android display bounds
                     • Injects continuous gestures via dispatchGesture(GestureDescription)
```

---

## Project File Inventory

### Build & Configuration
- `settings.gradle.kts` / `build.gradle.kts` / `app/build.gradle.kts`: Gradle 9.1.0 + AGP 9.0.1 (built-in Kotlin, `compileSdk = 35`, `minSdk = 29`, `targetSdk = 35`, ViewBinding enabled).
- `gradle/wrapper/gradle-wrapper.properties`: Pins Gradle `9.1.0-bin` for compatibility with Android Studio's OpenJDK 25 JBR.
- `app/src/main/AndroidManifest.xml`: Declares Bluetooth, Location, Wi-Fi, Network, Internet, Foreground Service (`mediaProjection|connectedDevice`), and Notification permissions; registers `MainActivity`, `BridgeForegroundService`, and `TouchAccessibilityService`.
- `app/src/main/res/xml/accessibility_service_config.xml`: Enables `android:canPerformGestures="true"` for touch gesture injection.

### Kotlin Source (`app/src/main/java/com/example/carplaybridge/`)
- **`BridgeTelemetry.kt`**: Central `BridgeStage` enum, `BridgeStatus` state model, `BridgeStateBus` (`StateFlow`), `BridgeLog` (mirrors structured logs to Android `Log` with `CarPlayBridge.<Component>` tags and to the live UI console), and hex/ASCII formatting helpers.
- **`Iap2BluetoothClient.kt`**: Bluetooth RFCOMM client with SDP UUID discovery (explicitly filtering out A2DP/AVRCP/HFP/HID and Android Auto `4de17a00-...` UUIDs so it never collides with audio or AA), iAP2 detect (`FF 55 02 00 EE 10`), Link Layer `SYN`/`ACK` framing with two's-complement checksums, Control Session (`0x40 0x40`) TLV parser/serializer (`IdentificationInformation`, `RequestWiFiInformation`, `WiFiInformation`), and SSID/passphrase extraction.
- **`HeadUnitWifiBinder.kt`**: `WifiNetworkSpecifier` + `ConnectivityManager.requestNetwork` binder exposing `BoundHeadUnitNetwork` (`network.socketFactory`, local IP, gateway IP `192.168.43.1`) without disrupting cellular mobile data, plus `createLoopbackNetwork()` for offline self-tests.
- **`CarPlayRtspSession.kt`**: AirPlay/CarPlay control session implementing bound mDNS `_airplay._tcp` discovery, TCP probing on `192.168.43.1:7000`, HTTP/1.1 with automatic `RTSP/1.0` fallback, full header/hex logging, pure-Kotlin XML & `bplist00` plist parsing, `/info` -> `/pair-setup` -> `/pair-verify` -> `/setup` -> `/record` -> `/feedback` negotiation, and HID touch report decoding.
- **`VideoStreamEncoder.kt`**: `VirtualDisplay` (`1152x432`, `160 dpi`, using `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | VIRTUAL_DISPLAY_FLAG_PRESENTATION` for non-MediaProjection presentations on Android 14–16) + `MediaCodec` (`c2.android.avc.encoder`, H.264 Baseline, `2 Mbps`, `30 fps`, `1s` I-frame interval) supporting both raw Annex-B NAL streaming and optional AirPlay 128-byte header + AVCC framing (`VideoFramingMode`).
- **`CarDashboardPresentation.kt`**: Wide-aspect (`1152x432`) `Presentation` UI (created with `ContextThemeWrapper(context.createDisplayContext(display), ...)`) featuring a ~30 fps redraw pump, live clock/date, bridge telemetry readout, and quick-launch tiles for Maps, Spotify, and Phone.
- **`LocalMockAirPlayServer.kt`**: In-process `127.0.0.1` loopback mock of the 7090P `airplayd` receiver (RTSP control, H.264 SPS/PPS/IDR video sink verifier, and synthetic HID touch emitter) enabling full end-to-end verification on the phone without the head unit present.
- **`TouchAccessibilityService.kt`**: `AccessibilityService` with `TouchEventBridge` bus that maps `1152x432` HID touch coordinates onto the active phone screen dimensions and injects taps/swipes via `GestureDescription.StrokeDescription` + `continueStroke`.
- **`BridgeForegroundService.kt`**: Foreground service orchestrating the entire Bluetooth -> Wi-Fi -> RTSP -> Video/Touch coroutine pipeline, dynamically applying `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` and `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` (when MediaProjection consent is granted) to satisfy Android 14–16 foreground service rules.
- **`MainActivity.kt`**: Single-screen debug console UI with runtime permission requests, `MediaProjection` consent launcher, mode toggle (Screen Mirror vs Car Dashboard Presentation), optional Wi-Fi SSID/passphrase override inputs, pipeline stage chips (`BT` -> `Wi-Fi` -> `RTSP` -> `Streaming`), Start/Stop toggle, and live scrolling log view.

---

## Logcat Monitoring & Debug Launch
Filter all telemetry from ADB:
```powershell
adb logcat -s CarPlayBridge.*
```
Optional ADB-triggered bridge probe (Car Dashboard mode, bypassing MediaProjection UI prompt for RFCOMM/iAP2 bring-up):
```powershell
adb shell am start -S -n com.example.carplaybridge/.MainActivity --ez autostart_bridge true --ez use_dashboard true
```
Offline on-device loopback self-test (verifies RTSP + VirtualDisplay + `CarDashboardPresentation` + `c2.android.avc.encoder` + HID touch decoding without the 7090P present):
```powershell
adb shell am start -S -n com.example.carplaybridge/.MainActivity --ez autostart_selftest true
```
Component sub-tags:
- `CarPlayBridge.iAP2` — RFCOMM connection, SDP UUIDs, raw TX/RX iAP2 hex frames, Link SYN/ACK, TLV decoding
- `CarPlayBridge.WiFi` — `WifiNetworkSpecifier` binding, interface name, local IP, gateway IP
- `CarPlayBridge.RTSP` — mDNS `_airplay._tcp` discovery, HTTP/RTSP headers & hex bodies, negotiated ports, HID frames
- `CarPlayBridge.Video` — `MediaCodec` selection (`c2.android.avc.encoder`), SPS/PPS config, FPS & bitrate telemetry
- `CarPlayBridge.Touch` — Incoming HID coordinates, display scaling, `dispatchGesture` completion status
- `CarPlayBridge.Service` / `CarPlayBridge.UI` — Lifecycle & pipeline orchestration
