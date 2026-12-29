# SolomonPrime Android Edge Node (`v0.2.0-api24`)

## API-24+ Compatibility & Dual-Phone Hardware Support
The primary `com.solomonprime.android` application in `apps/android/` requires **`minSdk = 31`** (Android 12+, Jetpack Compose BOM 2026.02, CameraX 1.5, Google AI Edge / Gemini Nano, OkHttp 5.x). Rather than downgrading the primary client or overloading older 3GB devices, `apps/android-edge-s6/` provides a **lightweight full-hardware API-24+ edge agent** (`minSdk = 24`, OkHttp 4.12.x pinned to **TLS 1.2** on API 24–28 and **TLS 1.3/1.2** on API 29+) that dynamically probes and utilizes every available peripheral on both:
- **Samsung Galaxy S6 (`SM-G920T`, Android 7.0 / API 24):** IR Blaster (`ConsumerIrManager` with approval-gated 38 kHz NEC Roku/TV presets), Barometer (`LPS25H`), Optical Heart Rate Monitor (`MAX86900`, opt-in), NFC Tag Reader, Rear Torch LED, Vibration/Gyro/Magnetometer/Lux/Proximity, AMOLED pixel-shift burn-in protection, and Two-Way Voice Comms.
- **ASUS ZenFone 5Z (`ASUS_Z01RD`, Android 10 / API 29):** 1-Tap Full-Screen Tactical Web HUD Kiosk (`HudKioskActivity` on 1080×2246 IPS LCD), 5 GHz Wi-Fi radio telemetry, NFC Tag Reader, Opt-In BLE Beacon Scanner, Two-Way Voice Comms (STT + Falcor TTS + instant Barge-In), Opt-In Ambient dB Meter, Opt-In Camera Snapshot, and 47 hardware sensors.

## Capabilities (`v0.2.0-api24`)
1. **Two-Way Voice Communication (`VoiceCommsController.kt`):** Push-to-Talk Android `SpeechRecognizer` (with text fallback) -> authenticated `POST` to parameterized `chat_endpoint` (`/v1/chat/completions`) -> deep-cadence Android `TextToSpeech` spoken playback with instant **STOP / BARGE-IN** cancellation and mute toggle.
2. **Continuous Background Telemetry Service (`S6EdgeTelemetryAgent.kt` + `HardwareSensorsCollector.kt`):** Foreground service sampling all hardware sensors, battery voltage/temp/100%-pinned alerts, Wi-Fi RSSI/band/AP count, and opt-in BLE/dB/HRM telemetry, publishing compact JSON snapshots to parameterized `telemetry_endpoint` (handled in isolated dev by `services/edge/edge_telemetry_receiver.py`).
3. **Approval-Gated IR Blaster (`S6IrBlasterController.kt`):** Dynamically visible when `ConsumerIrManager.hasIrEmitter()` is true; requires explicit IR Arm toggle + non-empty review note before firing 38 kHz NEC Roku/TCL/Hisense TV presets.
4. **Full-Screen Tactical Web HUD Kiosk (`HudKioskActivity.kt`):** Loads parameterized `hud_url` over HTTPS (or USB loopback tunnel) with fail-closed SSL error handling and OLED burn-in pixel shift.

## Parameterized Local `enrollment.json` Schema (Never Commit Real Files)
Stage `enrollment.json` and `solomonprime-ca.pem` in the device's app-private directory (`/sdcard/Android/data/com.solomonprime.edge.s6/files/`):
```json
{
  "device_id": "edge-node-01",
  "mode": "mode_b_lan_mtls",
  "state": "active",
  "scope": "edge.sensors,edge.voice,edge.ir_blaster",
  "role": "edge_sensor_voice_hub",
  "cert_fingerprint_sha256": "<64-hex-sha256>",
  "tls_max_version": "TLSv1.2",
  "controller_base_url": "https://<SOLOMONPRIME_CONTROLLER_HOST>",
  "chat_endpoint": "https://<SOLOMONPRIME_CONTROLLER_HOST>/v1/chat/completions",
  "telemetry_endpoint": "https://<SOLOMONPRIME_CONTROLLER_HOST>/v1/edge/telemetry",
  "hud_url": "https://<SOLOMONPRIME_CONTROLLER_HOST>",
  "chat_model": "solomonprime",
  "telemetry_interval_sec": 30,
  "battery_temp_alert_c": 40.0
}
```

## Security & Network Isolation
- **TLS 1.2+ & Custom CA:** `network_security_config.xml` sets `<base-config cleartextTrafficPermitted="false">` globally, trusts system + user CAs (plus runtime `solomonprime-ca.pem` loading in `EdgeTlsTransport.kt`), and allows cleartext ONLY for loopback (`127.0.0.1` / `localhost`) for USB `adb reverse` development tunnels.
- **Opt-In Media Default OFF:** Ambient dB microphone meter, BLE scanning, optical HRM LED, torch LED, IR transmitter arming, and camera snapshots all default to OFF until explicitly triggered by the operator.
- **LAN / IoT VLAN Isolation & USB Cutover:** Keep Android 7.0 devices on an isolated LAN/IoT VLAN and disable wireless ADB (`adb -s "${S6_ADB_SERIAL}" usb`) after provisioning.

## Build Command
```sh
cd apps/android-edge-s6
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}" \
  ../android/gradlew -p . assembleDebug --no-daemon
```
