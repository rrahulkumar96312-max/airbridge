# AirBridge — Android & Mac Continuity Ecosystem

Local Wi-Fi companion app that brings Apple Continuity-style features between your **Android phone** and **MacBook**:

- **AirDrop-style File Transfer**: Share photos, videos, and files from Android's Share Sheet (or in-app picker) directly to `~/Downloads/AirBridge` on your Mac, and send files from Mac to Android.
- **Universal Clipboard**: Copy text on Mac (`pbcopy`/`pbpaste`) and sync to Android, or send Android clipboard text to Mac.
- **Notification & Call Mirroring**: See Android notifications and incoming call alerts on macOS notifications and the live dashboard.
- **Handoff (Open URLs)**: Open links from Android directly in your Mac's browser and vice versa.
- **Find My Phone & Battery Status**: Ring your Android phone from the Mac dashboard and view live battery %.
- **Zero-Cloud Local Wi-Fi**: Auto-discovered via mDNS/Bonjour (`_airbridge._tcp`) and protected by a 6-digit pairing PIN.

## Architecture

```
+-----------------------+        Local Wi-Fi (mDNS + WS + HTTP)        +-----------------------+
|   Android (Kotlin)    | <------------------------------------------> |  Mac Server (Node.js) |
|                       |                                              |                       |
| - NsdManager (mDNS)   |   WebSocket (/ws): clipboard, calls,         | - bonjour-service     |
| - OkHttp WS + Upload  |   notifications, battery, open_url, ring     | - Express + Multer    |
| - AirBridgeService    |                                              | - pbcopy / pbpaste    |
| - NotificationMirror  |   HTTP (/api/files/upload, /api/files/:name) | - osascript alerts    |
+-----------------------+                                              +-----------------------+
```

## 1. Run the Mac Companion Server

```bash
cd mac-server
npm install
npm start
```

Open **http://localhost:3030** in your browser to see the QR code, LAN IP, and 6-digit pairing PIN.

### Run Mac Server Tests

```bash
cd mac-server
npm test
```

## 2. Build & Install the Android App

1. Install **Android Studio** on your Mac (includes JDK 17 + Android SDK).
2. Open the `android/` folder in Android Studio and let Gradle sync.
3. Connect your Android phone via USB (enable **USB Debugging** in Developer Options) and click **Run**, or build the APK (`Build > Build Bundle(s) / APK(s) > Build APK(s)`).
4. Make sure your Mac and Android phone are on the **same Wi-Fi network**.
5. Open **AirBridge** on Android, tap your Mac under **Nearby Macs on Wi-Fi** (or enter the IP & Port shown on your Mac dashboard), enter the **6-digit PIN**, and tap **Connect to Mac**.
6. Tap **Enable Notification Mirroring** to grant Notification Access.

## Notes & Platform Limits

- **Android 10+ Background Clipboard**: Android blocks background apps from reading the clipboard silently, so sending clipboard *from Android to Mac* uses the in-app button or Android Share Sheet, while *Mac to Android* syncs automatically.
- **Call Mirroring**: Shows incoming call alerts on your Mac over Wi-Fi. Full call audio routing to Mac speakers requires Bluetooth HFP, not Wi-Fi.
