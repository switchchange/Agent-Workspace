# v1.6.0 — Adopsi konsep Muse Switcher

Sumber konsep: https://github.com/fallahibagaskara/muse-switcher
(fork dari lucaisgrowing/muse-switcher), lisensi MIT. Kredit untuk
penulis upstream. Tidak ada kode yang disalin; semua implementasi
ditulis sendiri dalam Kotlin/Jetpack Compose untuk Agent Workspace.

## Fitur yang diadopsi (v1.6.0)

1. **Quick Prompt Bar** — kapsul prompt cepat di Office composer,
   bisa diedit user (format `Label | prompt`, maks 20), tersimpan
   lokal di SharedPreferences. Ketuk kapsul mengisi kotak pesan.
2. **Pin + Tags agen** — agen bisa disematkan ke atas Dashboard dan
   diberi tag bebas; chip filter tag di Dashboard. Kolom baru
   `agents.isPinned` + `agents.tagsCsv`, Room v8, migrasi
   non-destructive `MIGRATION_7_8`, data lama utuh.
3. **Export chat Markdown** — export pesan channel terpilih ke
   file `.md` lewat SAF (CreateDocument) atau share sheet.
   API key dan cookie tidak pernah ikut.
4. **Best-Quota Handoff / Continue** — tombol di composer memilih
   agen berkuota terbaik (SmartSwitchUseCase yang sudah ada) dan
   mengisi composer dengan konteks 8 pesan terakhir + @mention
   agen tujuan, tinggal kirim.
5. **Cek update GitHub Releases** — tombol di Settings memeriksa
   release terbaru switchchange/Agent-Workspace dan memberi tahu
   bila ada versi lebih baru. Tidak ada auto-install; unduh manual.
6. **Diagnostik / Self-Check** — tombol di Settings memeriksa
   jaringan, penyimpanan bebas, kesiapan API key tiap agen
   (ada/tidak saja, nilai key tidak pernah ditampilkan), dan
   versi aplikasi, dengan hasil lulus/gagal per item.

## Sudah ada sebelumnya (tidak dibangun ulang)

Isolasi WebView multi-akun, quota bar + Smart Switch, group chat
Parallel/Review/A2A, Skills Library, backup terenkripsi +
sinkron LAN, Proxy Pool, cookie import/export masking, notifikasi
terjadwal, Auto-Approve, External API Agent, App Lock, wallpaper,
bahasa ID/EN.

## Dilewati + alasan

- Muse Relay / mobile companion desktop — aplikasi kita sudah
  native mobile; relay desktop tidak relevan.
- Container macOS/Windows, warm-pool desktop, CLI lokal — spesifik
  desktop, bukan Android.
- Backup cookie polos (plain JSON) — berbahaya; kita sudah punya
  backup terenkripsi passphrase.
- Scraping kuota muse.ai — rapuh dan berisiko ToS; kuota kita
  dari pemakaian adapter sendiri.
- Injeksi CSS / plugin webhook bebas — permukaan keamanan terlalu
  besar untuk manfaatnya saat ini.
- WebDAV sync — ditunda; sinkron LAN terenkripsi sudah ada.

Version: 1.6.0, versionCode 12. Package tetap
`com.bubu.agentworkspace`, kunci debug tetap sama, update menimpa
tanpa uninstall.
