# v1.7.5 — Agen Muse WebView: anchor, timer, fallback

Design by Jimmy x Muse. Fokus prioritas Master: agen Muse yang
gagal ngapa-ngapain (v1.7.4 baru 2/6). Konsultasi Gemini Carbon
medium + diagnosis kode sendiri.

- Anchor = kemunculan marker terakhir yang visible di luar
  composer (sebelumnya pertama; bisa kena judul/sidebar).
- Node kontainer yang memuat anchor tidak lagi di-skip: teks
  sesudah marker diambil sebagai kandidat balasan.
- Fallback sibling turn-container sesudah bubble user, dan
  fallback lastText yang berubah dari baseline pra-kirim.
- Streaming hanya dari tombol Stop yang visible (elemen
  thinking/streaming tersembunyi tidak lagi membuat
  streaming=true selamanya).
- Timer Carbon: first-token 45 dtk, stall 30 dtk, hard cap
  210 dtk; reload halaman sekali (tanpa prompt dobel) untuk
  menangkap balasan tersimpan server.
- Pre-flight auth read-only: dinding login/captcha tanpa
  composer = needs_login fail-fast, sesi tidak di-reset.
- Telemetri: bodyTextLen, lastTextLen, anchorCount, composerLen.
- Kriteria lulus: minimal 4/6 agen Muse, 2 run berturut-turut.
