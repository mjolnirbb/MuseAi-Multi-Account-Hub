# MuseHub

Unofficial multi-account app for [muse.ai](https://muse.ai), built for logging in to multiple accounts on Android.

> **Disclaimer:** This project is not affiliated with, endorsed by, or supported by Muse. It simply opens the public web app inside isolated browser profiles. Please check Muse's terms of service regarding multiple accounts before using it.

## Features

- Starts with a single account; add more with the **+** icon in the top bar
- Each account has its own isolated session, so logins never mix
- Sessions persist on the device, no repeated logins
- Compact top bar with small colored account icons and names; tap to switch, long-press to reload, rename, or delete
- Small switch to keep **all accounts loaded at once** (uses more RAM); off keeps only the selected account loaded
- Smooth crossfade between accounts, no URL bar, no zoom or overscroll glow, loading progress bar, follows system light/dark mode
- Optional **background mode**: after you agree on first launch, a foreground service keeps your accounts connected even after the app is cleared from recents. Android settings always win: Force stop or restricting background activity stops it, and the app does not work around that
- Back button sends the app to the background instead of closing it

## Known limitations

- **Google sign-in may be blocked inside a WebView.** Google often rejects OAuth logins from embedded browsers. Test with one account first, and use another login method if Muse offers one.
- Muse's official push notifications are not delivered to this app. Use your existing notification channel (e.g. Telegram) and open the matching account from the tab bar.
- Multi-account support requires a recent **Android System WebView**. Update it from the Play Store if you see a warning.

## Install (no Android Studio needed)

1. Fork or upload this repository to your own GitHub account.
2. Open the **Actions** tab and run **Build APK** (it also runs on every push).
3. When it finishes, download the **MuseHub-apk** artifact and extract `app-debug.apk`.
4. Copy it to your phone and install it (allow "install from unknown sources").

## Cara pasang (Bahasa Indonesia)

1. Upload seluruh isi repository ini ke akun GitHub kamu.
2. Buka tab **Actions** dan tunggu **Build APK** selesai (centang hijau, sekitar 3-5 menit).
3. Unduh artifact **MuseHub-apk**, ekstrak, lalu kirim `app-debug.apk` ke HP.
4. Install di HP, buka aplikasinya, ketuk tab akun untuk login, dan tekan **+** untuk menambah akun.

## Build from source

Open the project in Android Studio and run it, or use `gradle assembleDebug` (Gradle 8.7, JDK 17). The target site is set by `MUSE_URL` in `Hub.kt`.

## License

Released under the MIT License.
