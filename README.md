# Morphe Connect

Network music player based on Galaxy Note 4 SM-N910C, LineageOS 18.1 (Android 11, ARMv7), Morphe YouTube Music 9.35.54. Dedicated playback account; independent remote clients over LAN. GitHub Actions for builds; DELL-LR for ADB deployment.

## Verified passive diagnostics (2026-12-12)
- Package: `app.morphe.android.apps.youtube.music`.
- `com.google.android.apps.youtube.music.mediabrowser.MusicBrowserService` resolves for `android.media.browse.MediaBrowserService`.
- MusicServiceDeepLinkActivity resolves music.youtube.com watch URLs.
- MediaSession exposes metadata and queue count 25; action masks 241335 (stopped), 2600887 (paused). Advertises play from ID/search/URI, prepare from ID/search/URI, basic transport; seek, repeat, shuffle depend on state. Queue item selection not advertised. Execution not yet verified.
- Battery store_mode=1 enabled via root ADB; actual thresholds and persistence unverified.

## Safety of tests
No playback, queue mutations, ratings, account changes or screen wake until explicitly approved. First diagnostic client should bind MediaBrowser, inspect root/children and MediaController state, and log callbacks without issuing transport commands. Connection itself must be monitored for side effects.

## Next steps
1. Build Android diagnostic APK in GitHub Actions (JDK17, Gradle8.7, SDK34, minSdk26).
2. Test MediaBrowser authorization and metadata, queue, artwork and callbacks.
3. Test transport commands only after approval.
4. Design LAN authenticated control API, shared state and remote clients.
