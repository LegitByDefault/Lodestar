# Lodestar - working notes

Package `com.ledcomm` (internal id, user never sees it). App name Lodestar. No third-party libraries: plain `android.app.Activity`, Camera2, framework views built in code (no layout XML). minSdk 26, targetSdk/compileSdk 34. Build: GitHub Actions, Gradle 8.7, AGP 8.5.2, Kotlin 1.9.24, JDK 17.

## Files
- `Codec.kt` message format, dictionary (450 words, 10-bit index), canned phrases, CRC-8, frame building, decoding.
- `Transmitter.kt` blinks the torch with `CameraManager.setTorchMode`, bits scheduled against absolute `nanoTime` (no cumulative drift).
- `Receiver.kt` Camera2 + ImageReader (YUV, about 1280x720). Per frame: max luma per 16 px cell. Tracks the cell with the most temporal contrast, 3x3 cell neighbourhood becomes a time series, decoded as on/off keying. Tries three bit periods (133, 100, 75 ms) so the phones' speed settings do not need to match. Grayscale preview bitmap is rotated by sensor orientation; locked-on box drawn by `ViewerView`.
- `MainActivity.kt` all UI, settings (SharedPreferences "cfg"), history, notifications, voice input (RecognizerIntent).
- Icon: adaptive icon, vector foreground `res/drawable/ic_launcher_foreground.xml` (six four-point stars), background color `icon_bg` #0B1B3A.

## Wire format (version 0)
PREAMBLE 10101010 (8) | SYNC 0xD3 (8) | LEN = body bits (8) | BODY (LEN bits) | CRC-8 poly 0x07 over [LEN byte + body padded with zero bits] (8).
Body: ver(2)=0, type(2): 0 text, 1 callsign beacon, 2-3 reserved.
Text: hasCall(1), optional callsign literal, then tokens: `00`+10-bit dictionary word, `01`+literal (6-bit chars from `Codec.CHARS`, 0 terminates), `10`+8-bit canned phrase, `11` reserved (planned: custom dictionary word). Single punctuation tokens attach to the previous word. Max body 255 bits.
Bit periods: Slow 133 ms, Normal 100, Fast 75 (camera at 30 fps needs about 2.5+ frames per bit). Normal-speed rule of thumb: about 10 bits/s, so 4-20 seconds per message.
Dictionary order is part of the protocol. Do not reorder or remove words; only append, and bump the format version if old and new phones must interoperate.

## UI behaviour (as requested by the owner)
- Black screen, off-black input box, a full-width TRANSMIT button, small ID / QUICK / MIC / LOG / SET strip.
- TRANSMIT drops a black curtain over the control panel; the camera viewer (thin red frame), zoom bar and incoming message line stay visible. Tap the curtain to lift it.
- There is no RECEIVE button. The camera starts when the app opens (permission prompt on first launch), runs the whole time except while transmitting, and stops when the app is left. TRANSMIT is full width.
- During transmit the camera is closed and the torch blinks; after a one-shot transmission the curtain lifts automatically and the camera starts receiving. With Repeat on, the curtain stays down until STOP.
- The input box does not hide when the background is tapped (removed on request).
- Screen dims to minimum brightness on open (setting), stays awake.
- Received message: banner at top (tap to dismiss) or notification (setting); always saved to LOG.

## Not done yet / roadmap
- v2: pairing and encryption (public keys exchanged optically), custom dictionary words and sharing (LED, export, Bluetooth, email, SMS), phone-to-phone dock mode using screen + front camera for fast transfer.
- Never tested on real hardware with two phones as of this note. Expect timing tuning (speed, tracking box size, exposure lock).
- Other ideas from the owner: phone as acoustic area mapper (near-ultrasonic chirps), offline phone mesh compatible with Meshtastic-style devices.

## Build and release
Push to `main` -> Actions builds `Lodestar.apk` -> uploaded as artifact `Lodestar-apk` and attached to a GitHub Release `build-N`. Latest APK always at `releases/latest/download/Lodestar.apk`.
Debug-signed only (fine for sideloading). Never commit tokens or passwords to this repo.

## Signing
Builds are signed with `app/lodestar-debug.jks` (alias androiddebugkey, password android), committed on purpose. Without a fixed key every GitHub run signs with a new random key and Android refuses to install a build over the previous one. This is a debug-grade key: fine for sideloading, not for the Play Store. versionCode = GitHub run number so it always increases.
The first build signed with this key (build 6 or later) cannot update builds made before it; uninstall the old app once.
