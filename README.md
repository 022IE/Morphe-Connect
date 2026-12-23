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

## Wi-Fi player

1. Install Companion on the Note 4 and on each phone used as a controller. In Morphe Jam settings,
   select `pl.morpheconnect.companion` as the Companion package and pair Morphe on each device.
2. Connect both devices to the same Wi-Fi network. Open Companion on the Note 4, tap
   **Udostępnij ten odtwarzacz przez Wi-Fi**, then **Pokaż kod parowania Wi-Fi**.
3. On the controller, open Morphe's native Jam panel and tap **Odtwarzacz Wi-Fi**.
   Select the Note 4 and enter its pairing code. Use **Ten telefon** to clear the remote selection.
   Keep the code private since it grants playback control.
4. If the remote queue is unavailable, open Morphe on the Note 4 and start or load a local queue.
   The controller displays the error returned by Morphe when the local bridge cannot read the queue.

Companion discovers the host using DNS-SD/mDNS (`_morpheconnect._tcp.`). Pairing pins the host's TLS
certificate and provides a separate random credential for playback commands. The Note 4 runs a
foreground service while sharing. The controller does not need to share its own player.

### Native Morphe integration

The Companion APK and the Morphe patch are separate deliverables. The Companion build alone
does not add the picker to an installed Morphe APK.

Apply `morphe/wifi-player.patch` to MorpheApp/morphe-patches at
`c564212082802fad67b60608d4615fbc3beea083`, then build the patch bundle using the upstream build.
Apply the Jam patch to the supported YouTube Music APK through the normal Morphe patching flow.
Keep the installed Morphe package name `app.morphe.android.apps.youtube.music` for Companion pairing.

```sh
git clone https://github.com/MorpheApp/morphe-patches.git upstream
git -C upstream checkout c564212082802fad67b60608d4615fbc3beea083
git -C upstream apply "$PWD/morphe/wifi-player.patch"
cd upstream
./gradlew :patches:buildAndroid --no-daemon
```

The optional Binder transport diagnostic explicitly changes playback. Invoke
`pl.morpheconnect.companion/.BridgeTest` with `--ez test_controls true` from ADB after authorizing a
playback test. Android restricts that entry point to callers with the `DUMP` permission.

### Native Connect 0.6 (experimental)
Select the Wi-Fi host once in the existing Jam panel, then tap a track or playlist
in the normal Morphe Music UI. The controller forwards the native watch,
watch-playlist or alternate-watch protobuf to the authenticated Note 4 bridge.
The host invokes its local native router instead of adding a track to an existing queue.
The controller uses the existing Jam participant mirror and clock. A selected host
remains selected if the network fails; explicitly return to this phone to resume
local playback. The host must have initialized the native router in Morphe.
Private playlists or account-specific recommendations may not be identical between
accounts. Host dispatch acknowledgement is not proof of actual playback.
Both the controller and host require the updated Morphe patch and Companion 0.6.
A portable JVM test verifies exact endpoint context and input validation; real
device and multi-controller playback still require end-to-end testing.

### Connect 0.7 (experimental)

With a LAN player selected and Music in the foreground, the physical volume keys adjust the host media stream. In local mode and other apps the keys behave normally. Both devices require Companion 0.7; the controller also requires the updated patch. The on-screen message reports the actual host volume. Device tests are pending.

## Optional Tuya amplifier power (MCC host)

In MCC player settings on the Note 4, open **Zasilanie wzmacniacza (Tuya)**. Configure the Tuya Cloud project's region, Access ID, Access Secret, amplifier outlet Device ID and its Boolean switch code (often `switch_1`, check the device's status codes). The Smart Life account/device must be linked to the Tuya Cloud project, with API access to device status and commands. **Sprawdź połączenie** reads the device state without switching it. Enabling the automation stores the configuration encrypted on this phone using Android Keystore.

The sharing host observes Android's music playback activity (AudioManager, no microphone or audio capture) across local media apps, incl. MYM and radio. Playback requests ON; 15 continuous minutes without playback request OFF, using monotonic elapsed time. The timeout resets when playback resumes. The host checks reported Tuya state before commanding the relay, confirms the reported state and retries network/API errors. The service keeps the CPU awake while needed for the countdown and releases its wake lock after confirmed OFF or when disabled/stopped. External sound such as a separate TV is ignored. Automation is disabled by default, never runs in a controller-only session, and sends no extra notification. Stopping host sharing or disabling the automation stops future automatic commands; it does not immediately switch the amplifier off. Auto-start of the host continues to use the existing MCC setting. Cloud connectivity and valid Tuya project authorization are required.
