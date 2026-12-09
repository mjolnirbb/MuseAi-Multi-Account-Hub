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

## Update
- Notifications per account: tap one to open the right account, and a red dot marks accounts with unseen alerts
- Quieter notifications: only the AI's final reply and Allow/Deny approval requests notify. Small toasts and intermediate agent steps are ignored, and each account gets at most one message notification every 20 seconds (the red dot still marks every new alert)

## Installation
Download the latest APK from the Releases page and install it.
Enjoy.

## License

Released under the MIT License.
