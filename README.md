# KodeKu — editor kode Android ala VS Code

Fitur: Explorer (drawer), tab multi-file, nomor baris, syntax highlight, cari & ganti,
baris tombol simbol (TAB { } ( ) ; dll), buka file dari penyimpanan HP, simpan otomatis saat keluar.

## Dapatkan debug APK
1. Push seluruh isi proyek ini ke repo GitHub (branch `main`), termasuk folder `.github/`.
2. GitHub Actions otomatis membangun APK (tab **Actions** → *Build Debug APK*).
3. Hasil: file `apk/KodeKu-debug.apk` di repo, dan artifact `KodeKu-debug-apk` di halaman run.

Build manual: tab Actions → *Build Debug APK* → *Run workflow*.
Build lokal: `gradle assembleDebug` (JDK 17 + Android SDK 34).
