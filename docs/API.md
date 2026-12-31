# Dokumentasi API Embedded & Companion Backend (`backend/`)

Semua endpoint `/api/v1/*` mendukung header autentikasi (otomatis di-generate dan dienkripsi Android Keystore saat mode Embedded):
```
Authorization: Bearer <AUTH_TOKEN>
```

## Environment Variables
- `PORT` — Port loopback server (default: `8765`).
- `NEXUS_BIND_ADDR` — Alamat bind (default: `127.0.0.1:<PORT>`).
- `DB_PATH` (fallback `NEXUS_SESSION_DB`) — Path database SQLite sesi WhatsApp (embedded: `<filesDir>/nexus_wa.db`).
- `TEMP_DIR` — Direktori sementara media (embedded: `<cacheDir>/nexus_media_tmp`).
- `AUTH_TOKEN` (fallback `NEXUS_API_TOKEN`) — Bearer token autentikasi API.
- `FFMPEG_PATH` — Path opsional binary `ffmpeg` eksternal (tidak ada asumsi Termux).

## REST & WebSocket Endpoints
- `GET /health` — Status server, koneksi WhatsApp, JID aktif, ketersediaan FFmpeg, dan ringkasan `config`.
- `POST /api/v1/pair` — Body `{ "phone": "6281234567890" }`. Menghubungkan socket dan memanggil `whatsmeow.PairPhone`. Mengembalikan `{ "pairingCode": "ABCD-1234", "connected": false, "jid": "" }`.
- `POST /api/v1/reconnect` — Menyambung ulang session SQLite yang sudah ada.
- `POST /api/v1/disconnect` — Memutus koneksi socket secara aman.
- `POST /api/v1/send/text` — Body `{ "chatJid": "...", "text": "...", "quotedId": "..." }`.
- `POST /api/v1/group/action` — Body `{ "action": "kick|add|promote|demote|open|close|setname|setdesc", "groupJid": "...", "targets": [], "value": "" }`.
- `GET /api/v1/config` — Membaca konfigurasi bot aktif pada backend Go.
- `POST /api/v1/config` — Sinkronisasi penuh konfigurasi:
  - `botEnabled`, `prefix`, `allowSelfChatCommands`
  - `antiDeleteEnabled`, `viewOnceEnabled`, `autoPeekViewOnce`
  - `stickerEnabled`, `autoSticker`, `downloaderEnabled`, `groupEnabled`, `aiEnabled`
  - `stickerMaxDurationSec`, `stickerTargetKb`, `stickerMaxKb`, `stickerMaxFps`, `stickerWebpQuality`, `stickerIncludeAudioOpus`
- `POST /api/v1/downloader/fetch` — Placeholder status `501` jujur untuk provider eksternal berizin (unduhan URL langsung berjalan native di Android).
- `WS /api/v1/events` — Stream JSON real-time event (`pair_success`, `connected`, `disconnected`, `pairing`, `message`, `revoke`, `view_once`) termasuk flag `isFromMe`.
