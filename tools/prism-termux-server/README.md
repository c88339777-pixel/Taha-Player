# Xylen Player — Prism bridge (Termux)

This is an optional local bridge for the Prism engine. It does not replace Xylen's built-in Kotlin downloader.

## Requirements
- ARM64 Android device
- Termux with storage permission
- The upstream Prism repository cloned at `~/prism-download-manager`
- The Prism TLS root-store fix already applied in that clone (the same fix used by the tested Termux build)

## Build and run
From Termux:

```sh
termux-setup-storage
pkg install rust clang cmake make pkg-config -y
cd ~/Taha-Player/tools/prism-termux-server
cargo build --release
./target/release/xylen-prism-bridge
```

The bridge binds only to `127.0.0.1:8765` and writes completed downloads to the shared `Movies/Xylen` folder.

## HTTP API
- `GET /health`
- `GET /downloads`
- `POST /download` JSON: `{"url":"https://example.org/video.mp4"}`
- `POST /pause/{id}`
- `POST /resume/{id}`
- `POST /remove/{id}`

This is an initial integration bridge, not yet a standalone Android service. Keep Termux running while Prism downloads are active. The existing Xylen downloader remains unchanged.
