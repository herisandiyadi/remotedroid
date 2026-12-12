# RemoteDroid (LAN)

Laptop Windows mengendalikan HP Android melalui browser, dalam jaringan Wi-Fi/LAN yang sama. Tidak memakai cloud.

## HP

1. Pasang `remotedroid-debug.apk`. Jika Android memperingatkan aplikasi tidak dikenal, izinkan pemasangan untuk sumber yang dipakai.
2. Buka RemoteDroid. Langkah 1: aktifkan layanan Aksesibilitas RemoteDroid di Pengaturan Android (tombol di aplikasi membuka pengaturannya).
3. Langkah 2: tekan **Mulai sesi**, berikan izin perekaman layar melalui dialog sistem. Android mungkin meminta izin notifikasi.
4. Catat alamat IP HP dan kode 6 digit yang tampil. Jangan berikan kode pada orang lain. Kode berganti setiap sesi dihentikan/dimulai lagi.

## Laptop Windows

1. Ekstrak arsip ZIP lengkap. Jalankan `windows_host/start_host.bat` (membutuhkan Python 3; skrip membantu memasangnya bila belum ada).
2. Buka `http://127.0.0.1:8766` bila browser tidak terbuka otomatis. Isi IP HP dan kode, lalu tekan **Hubungkan**.
3. Setujui koneksi di HP (dialog di aplikasi atau notifikasi). Tanpa persetujuan ini koneksi ditolak.
4. Klik/geser gambar HP untuk tap/swipe; gunakan tombol Kembali/Beranda/Aplikasi terakhir, kolom Kirim teks, atau Simpan tangkapan layar. Untuk mengirim file ke HP, pilih file (maksimal 10 GB) lalu tekan **Kirim file**; file tersimpan di `Download/RemoteDroid` pada Android 10+, dan di folder unduhan khusus aplikasi pada Android 8–9. Dari HP, tombol **Kirim file ke laptop** mengirim file ke browser untuk diunduh. Untuk berhenti, tekan **Putuskan** di browser atau **Hentikan sesi** di HP.

Jika tidak terhubung: pastikan laptop dan HP pada Wi-Fi/LAN yang sama; nonaktifkan isolasi klien/AP atau guest Wi-Fi; pastikan IP HP benar dan port TCP 8765 tidak diblokir; matikan VPN. Browser membuka WebSocket langsung ke IP HP, sedangkan server web hanya berjalan di `127.0.0.1:8766` pada laptop.

## Batasan

Ini build debug untuk pengujian, belum ditandatangani sebagai rilis produksi. Tidak mendukung kontrol layar kunci, izin sensitif, atau dialog sistem yang dibatasi Android. Streaming JPEG mengonsumsi bandwidth LAN; latensi tergantung Wi-Fi. Tidak ada enkripsi TLS pada koneksi LAN: gunakan jaringan tepercaya saja, karena siapa pun yang terhubung dan disetujui dapat mengendalikan HP sepenuhnya. Persetujuan perekaman layar Android diperlukan pada setiap sesi. Bila HP diputar di tengah sesi, hentikan lalu mulai sesi lagi agar resolusi frame dan koordinat gestur selaras. Penyisipan teks membutuhkan kolom teks yang sedang fokus di HP.

## Protokol

WebSocket `ws://IP_HP:8765`. Klien mengirim `{"type":"pair","code":"123456"}`; setelah user menyetujui di HP, server mengirim `{"type":"paired","width":1080,"height":2400}` dan frame JPEG biner. Kontrol berupa JSON: `tap` dengan koordinat x/y 0..1; `swipe` dengan x1/y1/x2/y2 dan duration (ms); `text` dengan text; `key` dengan key `back`, `home`, atau `recents`; `ping` dibalas `pong`. Kirim file ke HP: `{"type":"file_start","name":"...","size":123}` lalu tunggu `{"type":"file_ready"}`, kemudian kirim isi file sebagai frame biner per chunk (HP mengakumulasi sampai `size` tercapai; satu frame masuk dibatasi 16 MB) dan HP membalas `{"type":"file_saved","path":"..."}`. Kirim file dari HP: HP mengirim `{"type":"file_from_phone","name":"...","size":123}` lalu chunk biner; frame layar dijeda selama pengiriman ini. Kesalahan dikirim sebagai `{"type":"error","message":"..."}`.

## Struktur dan build

- `web/` — web client (HTML/CSS/JS tanpa dependensi).
- `windows_host/` — server web lokal untuk Windows (`serve.py`, `start_host.bat`).
- `android/` — aplikasi Android native Kotlin tanpa Gradle dan tanpa library eksternal. Build manual: `bash android/build.sh` (membutuhkan Android SDK platform 35 + build-tools 35.0.0, JDK 21, dan kotlinc; jalur toolchain diatur di dalam skrip). Hasil: `android/remotedroid-debug.apk`. Uji codec WebSocket di JVM: `bash android/test/run-wscodec-test.sh`.
