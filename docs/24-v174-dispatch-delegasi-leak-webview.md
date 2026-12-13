# v1.7.4 — Dispatch 20, delegasi coalescing, reasoning leak, WebView stream-empty

Design by Jimmy x Muse. Konsultasi Gemini Carbon medium (Antigravity)
13 Des 2026 sebelum revisi; Claude Opus menunggu reset kuota.

Akar bug simulasi POS 14 agen v1.7.3 dan perbaikannya:

1. `.take(10)` memotong agen 11-14 diam-diam, banner 8/10.
   Sekarang batas 20 (slot agen); agen terlewat/belum siap disebut
   namanya di pesan sistem; banner penyebut = agen di-mention,
   memisahkan berhasil bersih / dengan catatan / gagal / dilewati /
   fallback.
2. Delegasi tidak pernah mengeksekusi ke agen batch awal karena
   `visited` diisi semua target awal. Sekarang wave coalescing:
   delegasi ke agen batch awal sah dan jalan tepat sekali sebagai
   penerima delegasi; semua delegasi ke target sama dalam satu
   gelombang digabung jadi 1 eksekusi; delegasi ke diri sendiri
   ditolak; hop maks 2; budget global 6 per pesan user; delegasi
   yang dieksekusi/dibuang diumumkan di pesan sistem.
3. OpenRouter bocor penalaran dihitung sukses karena adapter jatuh
   ke field `reasoning`. Sekarang field reasoning tidak pernah jadi
   balasan; blok `<think>` disaring dan ditandai (berhasil dengan
   catatan, bukan sukses bersih); balasan hanya-penalaran =
   `reasoning_leak` gagal + fallback; OpenRouter diminta
   `reasoning.exclude=true`.
4. WebView stream-empty 45 dtk. Sekarang jendela tangkap 70 dtk lalu
   re-poll sekali +65 dtk tanpa mengirim prompt dobel; gagal jujur
   sesudahnya dengan telemetri retry; timeout total 240 dtk;
   indikator streaming diperluas.

Invariant tetap: package com.bubu.agentworkspace, mesin tiket
open->claimed->in_progress->blocked->review->done->stamped,
signing key release tetap sama, keystore tidak masuk Git.
