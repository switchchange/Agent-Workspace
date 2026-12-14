# v1.7.6 — Balasan Muse segar + Ping tampil

Design by Jimmy x Muse. Bug: QA-Tester membalas teks POS lama
identik pada proyek Multimuse, balasan run2 identik run1, Riset
44 char dihitung bersih, ping Riset tidak ada jawaban tampil.
Konsultasi: Claude Opus kuota habis (reset ~35 jam), lanjut
Gemini Carbon medium.

- Freshness contract: prompt membawa `[REQ:AW-xxxxxxxx]`, model
  wajib mengawali jawaban `[ACK:AW-xxxxxxxx]`. ACK dibersihkan
  sebelum balasan diteruskan.
- Fallback lastText hanya dipercaya bila memuat ACK request ini;
  perubahan lastText saja bisa remount bubble lama oleh
  virtualized DOM.
- Kandidat tanpa ACK ditolak bila identik baseline/terakhir
  diterima (hash per agen), <160 char, atau sumbernya
  sibling/container. Gagal jujur `stale_reply`, tidak dihitung
  berhasil.
- Inspect scroll chat ke bawah agar turn terbaru ter-mount.
- Ping WebView: pre-flight read-only nyata (composer/auth) di
  WebView terisolasi, mutex tryLock (sibuk = jawab langsung,
  tidak antre diam), hasil tampil sebagai dialog Ping yang
  terlihat walau dashboard digulir ke kartu bawah, single-flight
  per agen. Sesi/cookie tidak disentuh.
