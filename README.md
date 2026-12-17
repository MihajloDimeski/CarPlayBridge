# CarPlayBridge

A standalone Android application (`com.example.carplaybridge`, `minSdk = 29`, `targetSdk = 35`) that projects an Android screen or wide-aspect automotive dashboard onto an Allwinner F133-based **7090P** portable car display over its working **Wireless CarPlay (`airplayd`)** receiver.

---

## Goal & Motivation

On unrooted Android 16 / MediaTek Dimensity phones (such as the **Xiaomi 15T Pro** running HyperOS), the 7090P head unit's stock **Android Auto receiver (`Linux Sink 1.4`)** crashes ~1.4–1.8 seconds into video projection (`NETWORK_LOST` / `SocketException`). However, the same head unit's **Wireless CarPlay (`airplayd`)** receiver works reliably.

**CarPlayBridge** solves this without rooting the phone or touching Google Android Auto (`com.google.android.projection.gearhead`):

- Acts as an independent, standalone Wireless CarPlay source (`com.example.carplaybridge`).
- Never decompiles, modifies, or re-signs `gearhead`, and never opens Android Settings or Accessibility wizards programmatically.
- Encodes video using Google's software H.264 Baseline encoder (`c2.android.avc.encoder`) at `1152×432 @ 30 fps` (`2 Mbps`, `1 s` keyframe interval) for maximum compatibility with the Allwinner F133 hardware decoder.
- Routes CarPlay Wi-Fi traffic strictly over the head unit's local-only 5 GHz SoftAP (`192.168.43.1`) via `WifiNetworkSpecifier` + `Network.socketFactory`, keeping cellular 4G/5G mobile data online for Maps and Spotify.

---

## Target Hardware

| Component | Details |
| --- | --- |
| **Phone** | Xiaomi 15T Pro (HyperOS / Android 16, MediaTek Dimensity SoC) |
| **Head Unit** | Portable 7090P car display (`Allwinner F133`, `XTDF133.img`, `PND84VL5S1L4-WINCLMN-2512081152`) |
| **Bluetooth** | Name `S5` / bonded `CAR-XTD-BT_30CE`, MAC `41:42:00:00:03:33`, iAP2/CarPlay UUID `00000000-deca-fade-deca-deafdecacaff` |
| **Wi-Fi SoftAP** | Dynamic SSID `carplaywifi_XXXX`, BSSID `a4:1f:12:84:18:8d`, WPA2-PSK, 5 GHz Ch 36 (`5180 MHz`), Gateway `192.168.43.1` |
| **Video Stream** | `1152×432` (`160 dpi`), `30 fps`, H.264 Constrained Baseline Level 3.1 (`c2.android.avc.encoder`), `2 Mbps` CBR |

---

## How It Works

All networking, Bluetooth, RTSP control, HID reading, and video encoding run on Kotlin Coroutines (`Dispatchers.IO`) inside `BridgeForegroundService` (`foregroundServiceType="mediaProjection|connectedDevice"`):

1. **Bluetooth RFCOMM + iAP2 Bootstrap (`Iap2BluetoothClient`)**
   - Connects via insecure RFCOMM to `41:42:00:00:03:33` using the Wireless CarPlay iAP2 UUID (explicitly filtering out Android Auto, A2DP, HFP, and HID profiles during SDP discovery).
   - Sends the iAP2 detect sequence (`FF 55 02 00 EE 10`), handles Link `SYN`/`ACK`, exchanges `IdentificationInformation` / `WiFiInformation`, and extracts the head unit's `carplaywifi_XXXX` SSID and WPA2 passphrase.
2. **Local-Only Wi-Fi SoftAP Binding (`HeadUnitWifiBinder`)**
   - Joins the 7090P SoftAP using `WifiNetworkSpecifier` with `NET_CAPABILITY_INTERNET` removed so cellular mobile data is preserved.
   - Exposes `network.socketFactory` so only CarPlay TCP/UDP sockets route to `192.168.43.1`.
3. **AirPlay / CarPlay RTSP Negotiation (`CarPlayRtspSession`)**
   - Discovers `airplayd` via mDNS (`_airplay._tcp.local`) and TCP port probing (`7000`, with automatic `HTTP/1.1` → `RTSP/1.0` fallback).
   - Executes `GET /info` → `POST /pair-setup` → `POST /pair-verify` → `POST /setup` (`1152×432`, `30 fps`, H.264 + HID descriptor) → `POST /record` with periodic `POST /feedback` keepalives, parsing XML and binary plist (`bplist00`) responses.
4. **VirtualDisplay + H.264 Encoding (`VideoStreamEncoder` & `CarDashboardPresentation`)**
   - Captures either the Android screen via `MediaProjection` or the built-in wide `8:3` **Car Dashboard Presentation** (clock, telemetry, Maps/Spotify/Phone quick-launch tiles) onto an `1152×432` `VirtualDisplay`.
   - Streams SPS/PPS and H.264 NAL units over the negotiated TCP video socket (toggleable between **Raw Annex-B** and **AirPlay 128-byte header + AVCC** directly in the UI).
5. **Touchscreen Return Path (`TouchAccessibilityService`)**
   - Decodes incoming HID touch frames (`DOWN` / `MOVE` / `UP`) from the 7090P, scales coordinates from `1152×432` to the phone's active screen bounds, and injects gestures via `dispatchGesture()` when the Accessibility Service is manually enabled.

For a deeper architectural breakdown and file inventory, see [`ARCHITECTURE.md`](ARCHITECTURE.md).

---

## Build & Install

Requirements: Android SDK Platform 35, Gradle 9.1.0 wrapper (included), JDK 17–25 (Android Studio JBR auto-detected by `gradlew.bat`).

```powershell
# Build debug APK
.\gradlew.bat assembleDebug

# Install on connected phone over USB ADB
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

---

## Usage & Testing

### 1. Prevent Android Auto From Hijacking the 7090P
Because the 7090P advertises both Wireless Android Auto (`4de17a00-52cb-11e6-bdf4-0800200c9a66`) and Wireless CarPlay (`00000000-deca-fade-deca-deafdecacaff`), prevent Android Auto from auto-connecting first:
- On the **phone**: Open Android Auto settings → forget `CAR-XTD-BT_30CE` / `S5` under *Previously connected cars* (or disable *Wireless Android Auto*).
- On the **7090P**: Switch the head unit mode to **CarPlay** (not Android Auto).

### 2. Run Against the 7090P
1. Open **CarPlay Bridge** on the phone and grant Bluetooth/Location/Notification permissions.
2. Choose **Screen Mirror** (default) or check **Car Dashboard Presentation**, and tap **Start Bridge**.
3. Monitor live protocol headers and hex dumps via ADB:
   ```powershell
   adb logcat -v time CarPlayBridge.UI:V CarPlayBridge.Service:V CarPlayBridge.iAP2:V CarPlayBridge.WiFi:V CarPlayBridge.RTSP:V CarPlayBridge.Video:V CarPlayBridge.Touch:V
   ```

### 3. Offline On-Device Self-Test (No Head Unit Required)
Tap **Self-Test** in the app (or trigger via ADB) to spin up the in-process `127.0.0.1` `LocalMockAirPlayServer` and exercise `CarPlayRtspSession` + `1152×432` `VirtualDisplay` + `c2.android.avc.encoder` + HID touch decoding directly on the phone:

```powershell
adb shell am start -S -n com.example.carplaybridge/.MainActivity --ez autostart_selftest true
```

---

## Current Status

- **Verified on Xiaomi 15T Pro (Android 16 / SDK 36):**
  - Clean debug APK build and installation (`com.example.carplaybridge`).
  - Cached SDP UUIDs for `41:42:00:00:03:33` (`CAR-XTD-BT_30CE`) confirmed to expose `00000000-deca-fade-deca-deafdecacaff`.
  - End-to-end loopback self-test verified: RTSP negotiation (`/info` → `/pair-setup` → `/pair-verify` → `/setup` → `/record` → `/feedback`), `1152×432` `VirtualDisplay` + `CarDashboardPresentation`, `c2.android.avc.encoder` sustaining ~29.6 fps Constrained Baseline Level 3.1 H.264 with valid SPS/PPS/IDR frames, and HID touch decoding.
- **Next step (live hardware bring-up):** Capture the first `CarPlayBridge.iAP2` and `CarPlayBridge.RTSP` hex logs directly against the powered-on 7090P in CarPlay mode to confirm any firmware-specific pairing or video-framing requirements.
