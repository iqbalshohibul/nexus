# NEXUS WHATSAPP BOT

Arsitektur WhatsApp Bot Multi-Device modular generasi baru yang memisahkan **Android Control & Media App** (`Kotlin + Jetpack Compose + Material 3 + Room SQLite + Keystore AES-256-GCM + Sticker Engine`) dan **Companion WhatsApp Multi-Device Backend** (`Go + whatsmeow + SQLite + FFmpeg`).

## Struktur Project
- `app/` — Aplikasi Android NEXUS (13 layar lengkap, Sticker Lab live via Photo Picker, AI REST client terenkripsi, Anti-Delete metadata-first, ViewOnce manager, Downloader, Group moderation, Activity Logs, Worker Telemetry).
- `backend/` — Server Go `whatsmeow` untuk koneksi WhatsApp Multi-Device asli, pairing nomor telepon (`PairPhone`), auto-reconnect, REST + WebSocket bridge, dan FFmpeg Adaptive FPS encoder.
- `docs/` — Dokumentasi pairing, command, REST/WS API, dan troubleshooting.
- `scripts/build_apk.sh` — Script build APK debug/release.

## Keamanan & Kejujuran Sistem
- Tidak ada kode pairing palsu — kode pairing wajib berasal dari `PairPhone()` WhatsApp melalui backend Go.
- API key AI dan Bearer token disimpan terenkripsi menggunakan **Android Keystore AES-256-GCM**.
- Semua log otomatis menyamarkan API key, Bearer token, dan nomor telepon.
- Menggunakan library WhatsApp Multi-Device tidak resmi memiliki risiko pembatasan akun. Gunakan secara bijak dan patuhi kebijakan WhatsApp.
