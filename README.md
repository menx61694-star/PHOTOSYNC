# PHOTOSYNC

Local-network file, photo, video, and clipboard/text transfer between an Android phone, a PC FastAPI relay server, and web browsers—no cloud required.

## Components

- **`backend/`** — Python FastAPI server (default TCP `8000`, UDP LAN discovery `8001`).
  - Serves the web dashboard at `/dashboard/` and standalone client at `/dashboard/standalone.html`.
  - Handles PIN-authenticated WebSocket relay (`/ws`), multipart uploads (`/upload`), streaming uploads (`/upload-stream`), accounts (`/account/*`), and feedback (`/feedback`).
- **`web/`** — Browser dashboard (`index.html`) and standalone client (`standalone.html`).
- **`android-uploader/`** — Kotlin Android app supporting:
  - **PC Server mode** (QR code scan, LAN auto-discovery, or manual URL + 6-digit PC Server PIN)
  - **Embedded Server mode** (hosts an HTTP server directly on the phone at port `18000` with browser PIN approval)
  - **Phone-to-Phone (P2P) mode** (direct LAN transfer via UDP discovery port `47777` + TCP streaming)
  - **Text / Clipboard Sync**

## Quick Start

### 1. PC Backend Server

**Linux / macOS:**
```bash
cd backend
./run_server.sh
```

**Windows:**
Run `backend\run_server.bat` (run once as Administrator if Windows Firewall blocks TCP `8000` / UDP `8001`).

At startup, the server prints the local dashboard URL, LAN URL, and **6-digit PC Server Pairing PIN**:
```
PHOTOSYNC Dashboard (local host): http://localhost:8000/dashboard/
PHOTOSYNC LAN URL: http://<PC-IP>:8000
PHOTOSYNC PC Server Pairing PIN: <6-digit PIN>
```

Open `http://localhost:8000/dashboard/` on the PC host to view the pairing QR code and manage the PIN.

### 2. Android App

Open `android-uploader/` in Android Studio or build a debug APK via Gradle:
```bash
cd android-uploader
./gradlew :app:assembleDebug
```
Connect the phone to the same Wi-Fi network as the PC and either:
- Tap **Scan QR** and scan the QR shown on `http://localhost:8000/dashboard/`, **or**
- Tap **Find Server** / enter `http://<PC-IP>:8000` and the 6-digit PC Server PIN, **or**
- Switch to the **Server** tab and tap **Start** to run the phone's Embedded Server (`http://<phone-IP>:18000`).

## Security Notes

- Intended for **trusted local Wi-Fi networks**. Local HTTP/WS traffic is unencrypted (`cleartextTrafficPermitted="true"`). Do not expose ports `8000`, `8001`, `18000`, or `47777` directly to the public internet without TLS/HTTPS.
- PC Server PIN inspection (`/api/server-pin`), QR generation (`/api/server-qr`), and PIN rotation (`/api/server-pin/refresh`) are restricted to `localhost` or authenticated callers holding the current PIN/session.
- Browser pairing sessions are isolated per `web_client_id`.
- `PeerActivity` direct phone-to-phone transfers do not currently require a pairing PIN.
- Account sessions on the PC server are stored in memory and reset when the server restarts.
