# Dokumentasi API Companion Backend (`backend/`)

Semua endpoint `/api/v1/*` mendukung header opsional:
```
Authorization: Bearer <NEXUS_API_TOKEN>
```

- `GET /health` — Mengecek status server, koneksi WhatsApp, dan JID aktif.
- `POST /api/v1/pair` — Body `{ "phone": "6281234567890" }`. Menghubungkan socket dan memanggil `whatsmeow.PairPhone`. Mengembalikan `{ "pairingCode": "ABCD-1234", "connected": false }`.
- `POST /api/v1/reconnect` — Menyambung ulang session SQLite yang sudah ada.
- `POST /api/v1/disconnect` — Memutus koneksi socket secara aman.
- `POST /api/v1/send/text` — Body `{ "chatJid": "...", "text": "...", "quotedId": "..." }`.
- `POST /api/v1/group/action` — Body `{ "action": "kick|add|promote|demote|open|close|setname|setdesc", "groupJid": "...", "targets": [], "value": "" }`.
- `POST /api/v1/config` — Sinkronisasi sakelar fitur dari aplikasi Android.
- `WS /api/v1/events` — Stream JSON real-time event (`pair_success`, `connected`, `disconnected`, `message`, `revoke`, `view_once`).
