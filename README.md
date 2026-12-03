# TelegraphVault v2.0 (Kotlin Android App)

High-performance Kotlin Android app for 1-click original-quality batch downloading of all photos, GIFs, and videos from Telegram's Telegraph (`telegra.ph`, `graph.org`, `te.legra.ph`, `tgraph.io`).

## Highlights
- **Liquid Glass Material 3 UI** with haptic feedback & adaptive icon.
- **8-Worker Parallel Download Engine** with 3x retry backoff and WakeLock-protected Foreground Service (never pauses off-screen).
- **Live Basket / Multi-Album Queue**: Enqueue multiple Telegraph links back-to-back without interrupting active downloads.
- **Smart Storage Ledger**: Verifies actual file presence on device—skips existing files automatically, and instantly allows re-downloading if you deleted a file from Gallery.
- **Dedicated Album Folder**: Saves both images & videos together into `DCIM/Telegraph/<Album Name>/` with zero compression (`001.jpg`, `002.png`, `003.mp4`).
- **Open With / Share / Paste**: Seamlessly receives links directly from Telegram, with an optional instant Auto-Download toggle.
- **GitHub Actions Auto-Build**: Push to `main` and download `TelegraphVault-v2.0.apk` from the **Actions** tab.
