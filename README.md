# Narrate

A screen recorder for Android with a live voice-over. It records your screen and your voice from the mic into one MP4.

- Big record button, with a 3-second countdown (you can turn it off)
- Voice-over on or off. A plugged-in USB-C mic receiver such as the DJI Mic is usually used automatically
- Quality: Full, 1080p or 720p, at 30 or 60 fps. The size drops automatically if your phone's encoder can't handle it
- Pause, Resume and Stop from the notification
- Quick Settings tile to start or stop without opening the app
- Recordings save to Movies/Narrate, so they show up in your gallery. Play, share or delete them in the app

## Build
Push to GitHub and Actions builds the APK. Get it from **Releases** (easiest on the phone) or from the run's **Artifacts**.
Every build is signed with the same key in `keystore/`, so a new APK installs over the old one.
