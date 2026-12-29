# Accessible Scales & Meters (Wear OS & Android)

An accessible, single-tap Bluetooth LE (BLE) announcement app built for Wear OS (tested on **Xiaomi Watch 2**) and Android phones, designed for blind and visually impaired users relying on **TalkBack**.

Tapping the app or its watch face complication immediately scans for BLE advertisements from smart body scales, kitchen scales, and thermometers, announces the readings aloud in Thai via TalkBack, and manages battery life automatically.

## Features

- **Instant Launch & Announce:** Automatically starts scanning for BLE devices the moment the app opens—no extra screen taps required.
- **TalkBack First Design:** Built with a full-screen accessible touch target (`Role.Button`) and uses `announceForAccessibility` to speak measurements seamlessly through the system's active TTS engine.
- **Smart Mode Switching by Device Type:**
  - **Body Scales (Single-Shot + Auto-Close):** Waits for a stable reading from **Xiaomi S200 / S400** or **Mi Scale v1 / v2**, announces the weight once, and automatically closes the app 8 seconds later to save battery.
  - **Kitchen Scales & Thermometers (Continuous Mode):** Reads **ReFleX 500g** or **Inkbird iBBQ-2** immediately upon detection and repeats updated readings every 5 seconds until you close the app.
- **Offline AES-128-CCM Decryption:** Includes a pure Kotlin MiBeacon decryptor (ported from the NVDA add-on) to read encrypted Xiaomi S200/S400 broadcasts locally without cloud dependency.
- **Watch Face Complication Support:** Includes `ScalesComplicationService` so you can place a **Scale** shortcut directly onto any Wear OS watch face.
- **Universal APK (32-bit & 64-bit):** Automated **GitHub Actions** workflow builds a universal release APK (`armeabi-v7a` + `arm64-v8a`) compatible with both 32-bit Wear OS watches and 64-bit Android smartphones.

## Project Structure

```text
├── .github/workflows/
│   └── build.yml                                      # GitHub Actions CI workflow for Universal APK
├── app/
│   ├── src/main/
│   │   ├── java/com/nvdath/scalesmeters/
│   │   │   ├── MainActivity.kt                        # Core UI, BLE scanner, single-shot & repeat logic
│   │   │   ├── BlePayloadParser.kt                    # BLE decoders (Xiaomi S400/S200, Mi Scale, ReFleX, Inkbird)
│   │   │   ├── ConfigLoader.kt                        # External devices.json loader
│   │   │   └── ScalesComplicationService.kt           # Watch face complication provider
│   │   └── AndroidManifest.xml                        # BLE permissions and service declarations
│   └── build.gradle.kts                               # App dependencies and Universal ABI config
├── build.gradle.kts                                   # Root Gradle configuration
├── gradle.properties                                  # AndroidX and JVM flags
└── settings.gradle.kts                                # Project settings
```

## Building the APK

You do not need Android Studio installed locally to build this project.

1. Push any changes to the `main` branch.
2. Go to the **Actions** tab in this GitHub repository.
3. Select the latest **Build Wear OS APK** workflow run.
4. Download the `AccessibleScalesMeters-Universal` artifact (contains `app-release.apk`).

## Installation (Sideloading via Wireless ADB)

1. On your watch, go to **Settings > System > About > Versions** and tap **Build number** 7 times to enable Developer Options.
2. Go to **Settings > Developer options** and enable **ADB debugging** and **Wireless debugging** (ensure your watch and PC are on the same Wi-Fi network).
3. Pair and connect from your PC terminal:
   ```bash
   adb pair <WATCH_IP>:<PAIRING_PORT>
   adb connect <WATCH_IP>:<CONNECT_PORT>
   ```
4. Install the APK:
   ```bash
   adb install app-release.apk
   ```
   *(Note: If updating from an older build signed with a different temporary debug key, run `adb uninstall com.nvdath.scalesmeters` first before installing the new APK).*

## External Configuration (`devices.json`)

Standard unencrypted devices (**Mi Scale v1/v2**, **ReFleX 500g**, and **Inkbird iBBQ-2**) work out of the box without any configuration file.

For encrypted scales (**Xiaomi S200 / S400**), create a `devices.json` file on your PC with your device's MAC address and 32-character hex `bindkey`:

```json
{
  "devices": [
    {
      "name": "Xiaomi S400",
      "profile": "xiaomiScale",
      "mac": "AA:BB:CC:DD:EE:FF",
      "bindkey": "0123456789abcdef0123456789abcdef"
    }
  ]
}
```

Push the file to your watch or phone via ADB (app-specific external directory requires no extra storage permissions):

```bash
adb push devices.json /sdcard/Android/data/com.nvdath.scalesmeters/files/devices.json
```

*(Alternatively, the app also checks `/sdcard/devices.json` as a fallback).*

## Usage

1. **First Launch:** Open **Scales & Meters** from the app drawer and grant **Nearby devices (Bluetooth)** permissions when prompted.
2. **Adding to Watch Face (Recommended):** Long-press your current watch face, tap **Customize**, select an empty complication slot, and choose **Scales & Meters**.
3. **Weighing & Measuring:**
   - **Body Scale:** Tap the complication right before stepping on the scale. Once your weight stabilizes, the watch speaks the result aloud and closes automatically after 8 seconds.
   - **Kitchen Scale / Thermometer:** Open the app and turn on the device. The watch announces the initial reading immediately and updates you every 5 seconds while active. Tap anywhere on the screen to restart scanning manually.
