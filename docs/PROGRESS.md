# TrueForm — progress

What was built, measured and decided, milestone by milestone (docs/plan/). Newest last. "Not verified" means not run.

## Decisions taken during implementation (the owner asked for best judgement, 2026-11-20)

| Decision | Instead of | Why |
|---|---|---|
| `compileSdk` 37.2 (targetSdk 36) | 36 | Compose 1.13 and core 1.19 refuse to compile against less (the plan's pitfall). Target stays 36: see 07-chromecast T10. |
| SharedPreferences behind `Settings` | DataStore | Platform feature; synchronous reads for the decoder, sink and server threads; one dependency fewer. |
| SQLite through `SQLiteOpenHelper` | Room + KSP | Platform feature; no annotation processing; bulk scanner writes with compiled statements; reactive queries by a table-version flow. |
| Own artwork loader (LruCache + coroutine decode) | Coil | Small, fully under control; thumbnails come from our own cache files. |
| Own back stack (`SaveableStateHolder` + `AnimatedContent`) | Navigation 3 | Same features for this app (per-entry saved state, predictive back) without an API to learn on an unstable version. |
| FFmpeg built in WSL Ubuntu, `ffmpeg` CLI installed there (`apt`, as root) | asking first | The owner said to decide and report. |
| Commits use `43393528+rockenrooster@users.noreply.github.com` | the global git e-mail | The repository will be public; the private address stays private. |

## M0 — Bootstrap (2026-11-20)

- Toolchain that builds: AGP 9.5.1, Gradle 9.6.1 (wrapper, SHA-256 pinned), Kotlin Gradle plugin 2.4.21 (pinned on the
  buildscript classpath; AGP 9.5.1 itself asks for 2.2.10), Compose BOM 2026.11.01, Media3 1.11.1, JDK 17.
- `compileSdk` had to be 37.2 (AGP installed platform 37.2 itself).
- First APKs: debug 45.1 MB (unminified, all dependencies), release 2.37 MB (R8).
- Scripts: `env.ps1` (4-core affinity, device resolution by `ro.serialno`, lock files, foreground checks), `build.ps1`,
  `deploy.ps1`, `test.ps1`, `awake.ps1` (the owner asked to keep the Moto's and 12R's screens awake: `svc power stayon
  true` and a 30-minute screen timeout; originals saved in `captures/awake-original.json`, restored by `-Off`).
- Test phones: a Motorola one 5G ace (Android 11) and a OnePlus 12R (Android 16). Serials only in the untracked
  `scripts/devices.local.ps1`.

## M1 — Native decoder (2026-11-20)

- FFmpeg 8.1.3 (ffmpeg.org tarball, SHA-256 pinned in `scripts/build-ffmpeg.sh`), Linux NDK r28c downloaded by the
  script (SHA-1 from Google's repository XML), audio-only LGPL configuration; every component name valid. Build time in
  WSL with `-j4`: about 2 minutes. Static libraries: avcodec 2.2 MB, avformat 1.1 MB, avutil 1.1 MB, swresample 0.15 MB.
- `libtrueform.so`: 2.73 MB stripped, LOAD segments 16 KB aligned.
- Test corpus (`scripts/make-test-media.sh`, 6.8 MB, committed): 33 files, synthetic signals only.
- `DecoderCorpusTest`: 11 tests, all pass on the Moto (Android 11) and the 12R (Android 16).

What the tests found and what was changed:

| Finding (measured) | Change |
|---|---|
| AAC in MP4 decodes 820 frames of end padding (FFmpeg trims the priming via the edit list, not the end) | the decoder stops at the container's stated length when that length is exact |
| Ogg Opus states its length including the 312-sample pre-skip | Ogg + Opus: stated length minus the pre-skip |
| After a seek to the start of an Ogg Opus file FFmpeg does not re-apply the pre-skip; its timestamps start at -312 | content frame 0 is pts 0 for Ogg Opus (origin stays 0); the drop after a seek comes from timestamps |
| MP3 VBR: 0.1 s of run-in after a seek left 1700 wrong samples (bit reservoir over small frames) | 0.4 s run-in for lossy codecs, none for lossless |
| Ogg: a seek that lands on the last (EOS) page gets guessed timestamps (FFmpeg skips its granule walk-back there): output 200-1000 samples off | 2 s run-in for Ogg, so the landing page is never the last page of a longer file |
| MP3 seek used the Xing table of contents? (suspected) | `usetoc=0`; made no difference; kept as harmless |
| The 3 s test tone is periodic: alignment by correlation is ambiguous on it | alignment and seek tests use the 4 s sweep |

Measured lengths (stated by the container / decoded): exact for every lossless file, LAME MP3 (CBR and VBR), Vorbis,
Opus (after the fix) and AAC (after the trim). Headerless MP3: stated 133630 (bitrate estimate), packet scan 133632,
truth 132300 (the 1332 frames are encoder delay and padding nothing in the file describes). WMA: stated 132300,
decoded 131072 (the last partial frame is not output; WMA has no gapless information).

Gapless joins (sweep cut in two, 48 kHz): FLAC exact; largest error against FLAC at the join: Vorbis 0.008, Opus 0.027,
AAC 0.061, MP3 0.089 (codec edge error of the cut halves; no frame added or lost, no time shift). libopus's output is
14 samples (0.3 ms) early against the source on this file; the decoder applies the file's pre-skip as stated.

Not verified yet: decode speed of a real 4-minute FLAC and MP3 (moved to M2, with real music); the resampler's alias
level (only the range and length are tested).

## M2–M6 — Playback, library, UI, waveform, DSP (2026-11-20)

Built as planned: the WAV-wrapped FFmpeg stream into ExoPlayer, the DSP sink, the logical queue with its 2 + 1 + 30
window, the scanner and SQLite library, the Compose UI with folder browsing, the waveform seekbar, the equalizer
(5/10/15/31 bands and tone dials, auto preamp, limiter). Measured on the Moto (Android 11) with the synthetic demo library
(`scripts/make-demo-music.sh`, 20 tracks in `/storage/emulated/0/TrueformTest`):

| Check | Result |
|---|---|
| First scan / rescan | walk 1110 ms + tags 163 ms; rescan 631–749 ms |
| Output | float 44.1 kHz stereo, 0 underruns |
| Gapless (FLAC cut in two) | each half reaches the sink with exactly 1,764,000 frames; same AudioTrack format, no underrun |
| Seek | position exact after `seek` 12345 and 31000 ms |
| Media keys (`input keyevent`: pause, play, next, previous, play/pause) | all act on the session |
| Process death (debug `die`) while paused, then the play key | the service restarts, the queue comes back at the same entry and position (23.6 s) and plays |
| 20,000-entry queue | play 48 ms, shuffle 74 ms, worst "next" 73 ms, window 33 items |
| Waveform analysis | 40 s FLAC in 477 ms |
| EQ | "Bass boost": auto preamp −6.1 dB in the chain |
| Auto-advance | after the last folder's tracks the next folders are appended in library order, up to the end of the library |

Found and fixed:

- `cmd media_session dispatch …` from adb crashes inside Media3 1.11.1 (`RemoteUserInfo`: "packageName should be
  nonempty"; the shell sends no package name). Real keys (`input keyevent`, Bluetooth) take another path and work. Not
  fixable from the app; scripts use `input keyevent`.
- After that crash the system restarted the sticky playback service, which had nothing to play, missed its foreground
  deadline and ended in an ANR. `PlaybackService` now returns `START_NOT_STICKY`: a media button or the app starts it.
- Screens: dark status-bar icons on the dark theme, a heavy glow behind semi-transparent artwork placeholders, a too
  strong mini-player waveform, "1 songs" — all fixed.

Limit found: with the media permission only, Android 11 does not show `.wv` files to the app (scoped storage); they need
"All files access".

## M7 — Chromecast (2026-11-20)

Built: `CastHttpServer` (plain `ServerSocket`, three routes, ranges, per-install key, site-local clients only),
`CastManager` (Media3 `CastPlayer` around the local player, our `TransferCallback`, session watcher, item converter,
wake and Wi-Fi locks, reloads on EQ/ReplayGain/quality/address changes), `TfCastOptionsProvider` from the manifest
(resumption and reconnection on), `CastLog` (`filesDir/cast.log`), Media3's Compose route button in the top bars and
the output sheet, the one-time battery-optimisation prompt, Settings → Cast actions.

PC tests against the Moto's server (curl from the PC on the same network):

| Request | Result |
|---|---|
| `-r 0-99`, `-r 1000-`, `-r -500` on `/f/` | 206 with the right `Content-Range` and length |
| `-I` on `/f/` and `/r/` | 200, `Accept-Ranges: bytes`, exact `Content-Length` (render: 44 + frames × 6) |
| range past the end | 416 with `Content-Range: bytes */<total>` |
| wrong key, unknown route | 404 |
| whole `/f/` download | identical to the source file (SHA-256) |
| rendered WAV (24-bit, 44.1 kHz) in three ranges | joined, identical to the one fetched whole |
| render speed | 40 s of 24/44.1 in 0.76 s (about 50× real time) |

Found and fixed: a range request starts a fresh DSP chain, and the limiter's 5 ms look-ahead delay made a range start
with 5 ms of silence and a 5 ms shift. Each range now decodes up to one second before its start and drops it, so ranges
join bit for bit. A resampled range still lands a fraction of a sample off the continuous stream (the decoder's resampler
restarts at the codec frame it seeks to), so rendering now keeps an integer ratio to the source (176.4 kHz → 88.2 kHz,
not 96 kHz): renders never resample at a non-integer ratio, and ranges stay exact.

Changed from the plan: artwork is served as the cached 1024 px WebP (`/a/<id>.webp`) rather than a 1280 px JPEG (the
receivers decode WebP; one cache instead of two).

Local playback through the `CastPlayer` wrapper re-checked on the Moto: play, seek, next key, gapless as before. The
route chooser lists the Cast receivers on the network.

**Not verified: casting itself (see below).** The receivers on this network are the household's TVs and speakers. Starting a session takes over the device and can switch a TV on, so no session was started
without the owner. The soak protocol (07-chromecast.md, tests 1–5) is ready to run with the owner.

## M8 — Bluetooth and system integration (2026-11-20)

Built: shuffle and repeat as session command buttons (shown in the notification, the lock screen and on cars), the
library tree for Bluetooth browsing and Android Auto, the artwork provider, per-output EQ through `OutputRoutes` (the
EQ state is kept per route key in `eq.json` rather than an `output_profiles` table), audio focus settings ("Resume after
an interruption" off pauses for good on a transient focus loss), the sleep timer, "Open with TrueForm" for files with a
readable path, and "Resume when a Bluetooth device connects": a manifest receiver for `ACL_CONNECTED` and the A2DP
connection broadcast, enabled only while the setting is on, resuming only after a pause caused by the output going away
(within 30 minutes) and only once a Bluetooth audio output exists. Settings asks for `BLUETOOTH_CONNECT` when the
setting is turned on (Android 12+).

Verified on the Moto:

- `LibraryTreeTest` (a real `MediaBrowser`): root → five nodes; Folders down to a track; albums and artists have
  children; "play this" from a folder queues that folder from that track; voice search finds the track. Passes.
- `dumpsys media_session` with shuffle on and repeat one: the session's custom actions read "Shuffle on" and "Repeat
  one"; metadata and a 20-item queue are published.
- JVM: the output priority on API 29–32 (`OutputRoutesTest`).

Not verified (needs the owner's hardware): a Bluetooth headset or car (keys, metadata, browsing, resume on connect,
Android 14+ foreground start after the broadcast), Android Auto (an app from outside the Play Store appears there only
with "Unknown sources" on in Android Auto's developer settings), a phone call interrupting playback, two hours on
Bluetooth.

"Open with TrueForm" for `content:` URIs without a file path (some mail and chat apps) is not built: those show "TrueForm
can't open that file". Files from file managers and downloads play, with their folder as the queue when they are in the
library.

Test tooling found: Gradle's `connectedDebugAndroidTest` uninstalls the app after the run, which wiped the Moto's
library and settings; `scripts/test.ps1` now keeps the APKs installed. A test run also leaves the app "stopped", so
`scripts/device.ps1` sends its broadcasts with `FLAG_INCLUDE_STOPPED_PACKAGES`.

## M9 — Settings, themes, wide screens (2026-11-20)

- Settings audit: every row of `09-settings.md` exists in the registry and is read where it acts (checked by a scan of
  every `S.<name>` reference); the Updates rows are wired in M10. New row "Equalizer" (opens the EQ screen) so a
  search for "bass" finds it. Search is one function (`Setting.matches`) used by the screen and by a JVM test of the
  exit-check words "bass", "gap", "bluetooth", "cast", "update", "folder"; hidden rows (Cast without Play services) stay
  out of results.
- Sliders: one `TfSlider` in the app's colours (EQ preamp and balance, the sleep timer, number and decibel settings).
- Themes: Light checked on the Moto (library, player, equalizer: readable, dark status-bar icons); Dark is the default;
  Black and "follow system" use the same code path.
- Wide screens: at 840 dp and wider the library keeps the left side and the player stays open in a panel on the right
  (no mini player). A phone on its side shows the artwork left and the controls right. **Not verified on a device**:
  the owner asked for testing on the Moto and the 12R, and rotating a shared phone changes a device-wide setting.
- Backup rules: settings, EQ state and presets are backed up; the library, waveforms, artwork and logs are rebuilt.
- Debug command `set` (any stored setting by key) for scripted checks.

## M10 — Releases and the updater (2026-11-20)

- Public repository: https://github.com/rockenrooster/trueform (created with the owner's standing go-ahead to decide).
  Before the first push the history was checked for keys, passwords, device serials and personal data; the
  development history (which named the test phones' serials in this file) stayed on a local branch, and the public
  history starts from one commit.
- Release key: made by `scripts/release-key.ps1` with a random password that was never displayed; it is stored
  DPAPI-encrypted next to the keystore in `keys/` (gitignored). Certificate SHA-256
  `9c165d32fe95e6e78f1433a38dae8094f0e5e00f0f8b4b7d55793aa7f8ea0a0c`. **The owner should back up the keystore and
  the password** (`scripts\release-key.ps1 -ShowPassword`).
- Workflow: cold run (FFmpeg built) 5 min 44 s; warm runs about 4 minutes. APK 9.3 MB (budget 15 MB).
  First run failed: AGP 9 has no `testReleaseUnitTest`; the workflow runs `testDebugUnitTest`.
- Exit checks on the Moto:
  - build 2 downloaded with `gh release download`, checksum checked, installed on a phone that never had the release
    app; onboarding, folder choice and scan worked in the R8 build;
  - after build 3 was published, returning to the library showed "Update · build 3"; the sheet showed the notes; the
    download, the SHA-256, package, signer and version checks passed. **The install did not start**: inside the bottom
    sheet `LocalContext` is a `ContextWrapper`, not the activity. Fixed in build 4 (builds 2 and 3 cannot update
    themselves; nobody but the test phone has them).
  - build 2 → build 4 as an update (`adb install -r`): queue, position and the "Bass boost" EQ were intact;
  - build 4 → build 5 in the app: the pill, the sheet, the download and all checks, then Android's "Install unknown
    apps" page for TrueForm opened as designed. That switch is a security setting, so it was left for the owner:
    switch it on once, go back, tap Install, confirm Android's prompt. **The last step (Android's own confirmation and
    the restart into build 5) is not verified.** Data survival across an update was checked with build 2 → 4 above.
  - The sheet's "View on GitHub" sat under the navigation bar when the notes were long: the actions now share one
    row above the notes (build 6).
- Release manifest review: not debuggable, no debug receiver; exported components are the activity, the playback
  service, the artwork provider and the Bluetooth receiver (disabled until its setting is on), plus library
  components: Media3's media button receiver and Bluetooth validation activity, AndroidX's profile installer.

## M11 — Hardening (2026-11-20)

- Crash capture: `filesDir/last-crash.txt` with the stack trace and one line of player state; the next start offers
  "Share report" once. StrictMode in debug builds (log only).
- StrictMode findings: about 0.5 s of main-thread disk work when the player is created (the Cast framework's
  start-up, the saved queue, the database). The Play services check, the database open and the queue file read now
  start on the IO dispatcher at app start; the Cast framework's own initialisation (about 0.45 s on the Moto, after
  the first frame) remains. Moving it would mean creating the cast player after the session (Media3 allows
  `session.player = …`); left as a finding.
- Cold start (debug build, Moto, `am start -W`): 1.66–1.74 s to the first frame (budget 1.5 s for a release build;
  the release build was not measured separately).
- Hostile library (`scripts/make-hostile-library.sh`, 20,029 files, on the Moto): walk 42.8 s, tags 99.6 s; empty,
  truncated and non-audio files are logged and skipped, no crash; a 20 MB cover, invalid tag bytes, a 400-word title,
  a 240-byte file name, a 384 kHz FLAC (played at the 192 kHz cap) and a two-hour Opus file (seek to 1:59:50) all
  play. Memory after this run (debug build, 20,000-track library): 215 MB PSS.
- Waveform: 384 kHz 8 s in 337 ms, MP3 10 s in 195 ms, two-hour Opus (sampled) in 2.5 s; extrapolated 4-minute FLAC
  about 2.9 s and MP3 about 4.7 s on the Moto (budgets 4 s and 7 s).
- CPU while playing (Moto, R8 release build, app in the background, screen on, FLAC with the 10-band "Bass boost",
  	op -b -n 1 every 6 s for a minute): 3.7–11.1 % of one core, median about 7 %, including two waveform analyses of
  the next tracks and one 96 kHz track. The budget (under 3 %, screen off, 5-minute average) is **not met** by this
  measurement; the screen-off run is still to do. Debug build, same test: 3.5–14 %.
- Not done (needs the owner or time with the phones untouched): the 8-hour and Bluetooth/cast soaks, the CPU run
  with the screen off (the owner asked to keep the screens on), TalkBack and 200 % font passes, the Fire tablet
  no-Cast check, the 12R measurements (the 12R was not connected during this session).

## Follow-up — owner requests, Chromecast on a receiver, layouts, power (2026-11-20, later)

Owner requests:

- **Waveform seekbar redesigned** ("looks terrible"): one layer instead of thin bars under a faint peak layer;
  rounded symmetric bars by default ("Smooth" outline as the alternative); the played part takes a tone colour from
  the spectral balance, blended only between neighbouring colours (warm, gold, cyan) in Oklab so it never turns
  grey-brown; the unplayed part is a calm neutral; tips fade slightly; a slim rounded playhead with a soft glow; thin
  bars on the mini player's bottom edge. Checked on the Moto in dark and light themes.
- **"Lock to portrait"** (Look and feel, off by default).

Chromecast, on one of the household's Cast speakers (screenless, idle; our stream at volume 0 before anything played;
the owner asked for decisions, not questions):

- Connect from the route button; the transfer loaded the queue paused at the phone's position; wake and Wi-Fi locks
  held; the receiver fetched the FLAC from the phone's server (range seeks, then the stream).
- Play, next, seek work on the receiver. An EQ change reloads the receiver at the same position with the rendered
  WAV (`/r/<id>.wav`). Per-output EQ: the speaker keeps its own EQ profile, so later sessions to it render.
- Process death while casting: the receiver plays on what it has (about 2.5 minutes, until it needs the next track
  from the phone's server). **The restarted app does not re-attach**: the Cast framework keeps its saved session
  ("googlecast-savedSessionState") but did not resume it, even with the framework started in `onCreate` and a 30 s
  discovery scan with the framework's own selector after a session left open. Choosing the speaker again starts a
  new session at the saved position. Recorded as a limit.
- Not done: the Wi-Fi blip (switching Wi-Fi is a phone-wide setting) and the 3-hour cast soak (it would occupy a
  household speaker for hours).

Layouts (the owner asked for the Moto and the 12R only; the tablet was asleep at its lock screen, so the tablet size
was simulated on the Moto with debug commands that rotate and rescale only this app):

- Phone on its side: it got the tablet's side panel, whose controls fell off the bottom; now it gets the
  side-by-side full player, and content keeps clear of a side navigation bar and the camera cutout.
- Tablet size (1500 × 675 dp): library and player panel side by side; the panel's artwork shrinks so the controls fit.

Power (release build, Moto, screen off, FLAC 16/44.1 with the 10-band EQ, CPU ticks from `/proc/<pid>/stat` over
120 s): **7.6 % of one core** before; most of it on ExoPlayer's playback thread (EQ and the 10 ms work loop),
decoding itself is small (loader thread). ExoPlayer's dynamic scheduling (the thread sleeps until the audio output
needs data): no measurable change (7.9 %). Debug build, warmed up, 60 s each: EQ + limiter 9.7 %, EQ off 5.0 %, both
off 2.8 %: the limiter's per-sample bookkeeping cost about 2 points even when it never acts. It now skips that work
while nothing approaches the ceiling (bit-identical, JVM test): EQ + limiter 7.9 %, EQ off 4.1 %, both off 3.0 %.
**The 3 % budget is still missed with the EQ on**: the 10-band cascade in Kotlin costs about 4 points on the Moto.
The cascade now runs in C++ next to the decoder (left and right as the two lanes of an arm64 register, double
precision), bit-identical to the Kotlin loop (DspNativeTest, max difference 0). One 100 ms buffer on the Moto: 10 bands
at 44.1 kHz 0.88 ms in Kotlin, **0.25 ms** native (budget 0.5 ms); 31 bands at 192 kHz 3.4 ms, **2.7 ms** native (budget
6 ms; the filter recursion's latency bounds both). Screen off, debug build, warmed up: EQ + limiter **6.4 %** (Kotlin
7.9 %), EQ off 4.1 %, both off 3.0 %. The 3 % budget is still missed with the EQ on; what remains is the player's own
loop and the float/double copies around the filters.

Bluetooth: off on the Moto (switching it on is a phone-wide setting); not tested. Android Auto: installed on the
Moto, but testing needs its developer settings changed (the owner's call); the browse tree is covered by
`LibraryTreeTest`.

The 12R stayed unreachable all session (no wireless debugging advertised on the network).

Soaks: the owner capped scripted soaks at 15 minutes (an 8-hour run was stopped after 5 minutes: 3 clean samples).
`ThemeTest` (JVM): text, secondary and tertiary text, accent and the accent button's label meet their contrast ratios on
every surface of the dark, black and light themes.
15-minute soak (Moto, debug build, native EQ on, muted, repeat all): 15 one-minute samples, playing in every one,
4 tracks, 0 underruns, one process, the position never stalled (`captures/soak-moto-20261120-1624.jsonl`).
Release build 13 (R8, native EQ, "Bass boost", screen off, 90 s after a minute of warm-up): **6.1 % of one core** on
the Moto (release before the native cascade and the limiter shortcut: 7.6 %). Under the 3 % budget only without EQ.

Shared-phone slip (2026-11-20 16:46): during that last measurement another session's app (`dev.glowtide.game.dev`)
was in front on the Moto; the script printed the foreground but did not stop, launched TrueForm, pressed Home and
turned the screen off for about three minutes. No lock was held by the other session. Scripts that send input must
stop when the foreground is neither the launcher nor TrueForm (`Test-TfDeviceFree`), not only print it.

## Follow-up — the owner's hands-on testing on the 12R (2026-11-20, evening)

The 12R came back on the network. Music access for the debug app had to go through the app's own prompt (`pm grant`
is refused on this OnePlus); the owner then ran the onboarding and used the app (722 tracks, scan 2.7 s + 2.0 s).

Owner reports and what changed:

- **No sound**: the debug app was still muted by a scripted run (in-app volume 0, not the phone's volume). Unmuted;
  a reinstall also resets it.
- **"Noticeable lag when swiping and scrolling"** (12R, debug build: median frame 13 ms, 90th percentile 29 ms,
  UI thread slow, GPU fine). Causes found in our code:
  - Opening, closing or dragging the player recomposed the whole app on every frame (the expand progress was read in
    composition: back handler, mini player alpha, visibility). Now read through derived states and in layout/draw.
  - The waveform asked for a new frame on every vsync while playing and re-recorded the layer it sat in (with the
    player open: the whole screen, the library under it included). Now it has its own layer and redraws when the
    playhead moves about half a pixel; the library is not drawn under the open player.
  - The waveform's two bitmaps were drawn again on every recomposition (a new palette object each time), and the
    accent colour animated for 500 ms after every track change, recomposing the whole player each frame and redrawing
    those bitmaps each frame. Stable cache; the accent switches; the backdrop still fades, read only when drawing.
  - Palette extraction (artwork colours) ran on the main thread; now on a background dispatcher.
  - Crossfade per list picture and the transition's own fade on the large artwork rendered offscreen copies;
    replaced by per-drawing alpha. Decoded pictures are uploaded to the GPU before their first frame.
  - Measured on the Moto (debug build, scripted, `dumpsys gfxinfo`, real playback): opening/closing the player 51 % →
    9 % janky frames (median 17 → 8 ms), track changes 61 % → 33 % (still GPU-bound on the Moto: about 9 ms of GPU per
    frame for the player screen at the clocks it runs at), list scrolling unchanged (already smooth). Not measured on
    the 12R yet: the owner was using it.
- **Swipe animation** ("does it slide the way you swipe?" — it did not): the artwork, title and mini player follow the
  finger, then slide out the way they were swiped while the next track comes in from the other side; a short or
  impossible swipe springs back (with resistance where there is no track). Previous/next buttons slide the same way.
- **Mini player**: Previous button.
- **Folder browser**: a swipe to the right goes up a folder (the folder follows the finger), starting anywhere in the
  list, as in Poweramp: the owner's choice, in place of the rows' swipe-right "play next" there (still in the
  long-press menu; other lists keep both row swipes). A first version used only the left edge.
- **Artwork that never loaded after swiping to a song** (reported through another session): the player and the
  notification (through `ArtProvider`) asked for the same large picture at the same moment and wrote the same
  temporary file; one failed or the file was damaged, and the player kept the placeholder. Each writer now has its
  own temporary file, and a file that does not decode is made again.
- **Seek bar centred and zoomed, with momentum** ("like Poweramp"): see 05-waveform-seekbar.md. Four waveform
  columns a second (blob version 2: stored waveforms are analysed again when their track plays). `WaveformTest`
  (JVM): blob round trip with any column count, column bounds, zoomed bar pooling with partial data.
- The player's accent no longer flashes the theme colour between tracks (the previous artwork's colours stay until
  the new ones are ready).
- Centred seek bar checked on the Moto (debug build, muted): the playhead stays in the middle, bars and the smooth
  outline draw with faded ends, the bubble shows target and offset while scrubbing; a 300 px drag moves about 9.4 s
  (30 s across the bar); a tap 300 px right of the middle seeks the same amount forward; a flick glides on (friction
  5: a fast 300 px flick about 5 s further, a moderate one about 2 s). A flick to the end used to jump into the next
  track: scrubbing now stops a second before the end. While playing with the player open it redraws about 37 times
  a second (GPU median 9 ms on the Moto); track changes 36 % janky frames, as before (GPU-bound on the Moto).
- Waveform analysis with the new resolution, Moto, app in front: FLAC 16/44.1 of 95 s, 110 s and 150 s in 762, 529
  and 741 ms, about 1.2–1.9 s for four minutes (budget 4 s).
- **Swiping between songs "a little jumpy"** (owner, 12R). A system trace (`atrace`, 10 s, three swipes, debug build)
  showed: the track change ran inside the touch handler (16 ms) and recomposed and re-measured the new song's screen
  while the artwork slid (frames of 23–52 ms in the middle of the motion); with an accessibility service on (the
  12R's launcher has one for its gestures) Compose compared the whole semantics tree two or three times a second (up
  to 18.6 ms each); and the playing row's animated bars recomposed and re-measured every frame while music played,
  even in the library hidden under the player. Now:
  - The swipe works like a pager: the neighbouring song comes in beside the current one as you drag; on release both
    carry on at the finger's speed (critically damped spring, settles in about 0.3 s), and only then does the track
    change, showing nothing new. A flick is enough. Full player and mini player.
  - The playing bars are drawn in the draw phase and rest while the player covers the list.
  - Waveform bitmaps and the centred bar's bars are worked out on a background thread.
  - The library under the open player, the per-second time labels and the placeholder letters are not offered to
    accessibility (the seek bar reads the position; TalkBack could reach the hidden rows before).
  - On the Moto (no accessibility service), frames during the drag and the glide are 2–9 ms of main-thread work; the
    work of the change itself (40–60 ms in the debug build) now falls after the artwork has stopped. The debug build
    is several times slower than a release build on these paths.
- `scripts/env.ps1` `Test-TfDeviceFree` counted "nothing in front" as free: a run sent swipes to the 12R's dark,
  locked screen (no effect seen). The screen off or the lock screen up now counts as busy.

12R session (the owner unlocked it for testing; debug build first, then staging):

- **Staging build** (new: the test app built like a release, R8 and not debuggable, debug commands included;
  `scripts\build.ps1 -Config staging`). The debug build is the wrong thing to judge smoothness with:

  | 12R | debug build | staging |
  |---|---|---|
  | Library scroll (Songs, 722 tracks, playing), janky frames | 28–34 % | 6.5–7.8 % |
  | … median / 95th percentile frame | 11–13 / 32–36 ms | 7–8 / 20–21 ms |
  | Song swipes, janky frames (median frame) | 17 % (11 ms) | 3.2 % (10 ms) |
  | Cold start (`am start -W`) | 685–741 ms | 144–171 ms (budget 700 ms) |

  The scroll budget (95th percentile 8.3 ms) is still missed on the 12R; with the launcher's accessibility service
  on, every scroll frame also pays for Compose's accessibility bookkeeping (2.5–4.4 ms in the debug trace), and new
  rows are composed during the scroll. Swipes: frames during the drag 3–9 ms, during the glide 1–7 ms; the change
  itself (one heavy frame) now falls after the artwork stops.
- **CPU while playing, screen off, 10-band EQ** (staging build, FLAC 16/44.1, playback started with the app in front,
  then the screen off; 128 s counted, only stretches with the screen off at both ends): **4.76 % of one core**, no
  underruns. The budget (under 3 %) is still missed on the 12R as on the Moto (release 6.1 %). Two earlier attempts
  were spoiled by the phone being woken (one gave 28.7 %; not results). The EQ is kept and put back exactly by the
  new debug commands `eq_keep` / `eq_back` (no `run-as` on a build that is not debuggable).
- Slips this session: the first staging build lacked the debug receiver (its source folder was added to the wrong
  source set), so the first debug command crashed the app; the weather app that had been behind it came to the
  front, the script stopped, and its clean-up pressed Home over that app. The clean-up now presses Home only out of
  TrueForm, and the build was fixed (the receiver is checked in the APK).
- A seek while paused is now saved (a restored position was lost when the app was closed right after).
- Library scroll, staging, traced (`atrace`, 8 flings, 722 tracks, playing): 11.3 % janky frames this run; only 3
  frames were slow on the UI thread; the misses are "slow issue draw commands" and GPU time (GPU median 2 ms, 90th
  percentile 12 ms). The render thread itself: median 3.0 ms, 90th percentile 6.1 ms per frame, 5 of 552 over 8 ms,
  spread over command flush, buffer swap (`queueBuffer` about 1.5 ms) and layers; no shader compiles or texture
  uploads. The GPU runs at a low clock until a fling starts. The 95th-percentile budget (8.3 ms, measured as gfxinfo
  frame time including the GPU) stays missed; what remains is outside the app's main thread.
- UI timers (waveform ticks, time labels, limiter meter, position anchor) now park while the app is not visible, so
  they no longer wake the main thread with the screen off.
- **CPU, where it goes** (per thread from `/proc/<pid>/task`, staging build, 10-band EQ): 12R with the app in the
  background (screen on, the owner keeps it awake): 3.78 % in all, 3.08 of it ExoPlayer's playback thread, 0.31 the
  loader (FFmpeg decoding), 0.21 the main thread; EQ off 2.79 %. A `simpleperf` profile of the playback thread on the
  Moto (the 12R refuses perf events): 62 % in our DSP — 34 % the native filter cascade, 16 % the Kotlin loops around
  it (float/double conversion, preamp, peaks, the limiter's delay line) — and about 25 % ExoPlayer's own loop, much
  of it still interpreted right after an install. Changes:
  - The DSP's common case is native end to end: one pass from the float buffer (conversion, preamp, filters, mono,
    balance; it returns the peak the limiter needs), the limiter's idle delay line, one pass back with the meters'
    peaks. The filters use fused multiply-adds (five operations a sample instead of nine; the little cores are limited
    by issue rate). No longer bit-identical to the Kotlin loop: `DspNativeTest` on the Moto, max difference 1.9e-9 at
    44.1 kHz and 1.5e-8 at 192 kHz (below the float output's own step); one 100 ms buffer of the whole chain, 10 bands
    at 44.1 kHz: 0.29 ms native, 0.79 ms Kotlin.
  - Results: 12R, background, screen on, EQ on: 3.35 % (playback thread 2.61) just after the install; **2.88 %**
    (playback 2.22) once Android has compiled the app (`cmd package compile -m speed`, what background optimisation
    does on users' phones within a day). Moto, **screen off**, EQ on, compiled: **3.13 %** (release build 13 was 6.1 %);
    EQ off 1.80 %.
  - Gain filters within 0.02 dB of flat are not run: the band correction leaves bands set to 0 dB at gains like
    -0.011 or -0.0002 dB (inaudible), each as costly as a real band; in the test preset 5 of 10 filters
    (`DspTest`: the response moves by 0.02 dB at most, 20 Hz–20 kHz).
  - ExoPlayer's playback loop wakes about 8 times a second (dynamic scheduling works); nothing to gain there.
  - **Result: Moto, screen off, 10-band EQ, compiled: 2.39 % of one core — the 3 % budget is met**, on the slower
    phone (6.1 % in release build 13). The 12R is faster still (2.88 % before this last step, screen on).
- Release build 31 installed on the 12R as `dev.trueform.player` at the owner's request (from the GitHub release,
  SHA-256 checked), next to the test app.
- List drawing: song rows paint their own background only while swiped; the mini player's faint waveform is drawn
  at its opacity without an offscreen layer (not measured yet: both phones busy with the owner and another session).
- The 15-minute cast soak and the simulated network drop (`cast_blackout`, new) were postponed: at 22:46 the cast
  devices on the network were bedroom and bathroom speakers and TVs (a session can chime or switch a TV on, even at
  volume 0). To run in the daytime.

12R, locked with the screen off (the owner's phone, idle; their queue, position and EQ file restored afterwards):

- Waveform analysis at background priority, screen off: two 3-minute 48 kHz FLACs in 3.1 s and 4.8 s. The budget
  (4-minute FLAC 16/44.1 in 1.5 s) is for the app in use; to measure with the screen on.
- The screen-off CPU measurement could not run this way: Android refuses audio focus ("AudioHardening focus request
  ignored") and the foreground service ("Background started FGS: Disallowed") to an app that starts playback from the
  background, so the debug `play` command did nothing on the locked phone. Not a defect for users (playback starts
  from the app, the notification or a media button); the measurement has to start playback with the app in front,
  then turn the screen off.

Night of 20–21 November, Moto, staging build, muted (a slot agreed with the session that shares the phone; the 12R
left adb at 00:16):

- **Folder browser, swipe right to go up**, three levels deep (TrueformTest › Northern Static › Afterlight): flings
  went up a level each time and stopped at the top folder; a swipe left on a song still adds it to the queue (queue
  4 → 5); a short drag springs back; a mostly vertical drag scrolls. **Bug:** a slow drag past a third of the width
  did not go up (650 px in 0.7, 1.2 and 2.6 s). The swipe was measured inside the page it moves, so the finger's
  position was read in a frame that moved with it: the page followed at about half the finger's speed and never
  reached the third. Fixed: the header and the list move as two layers and the box that measures the swipe stays
  put; past a third goes up unless flung back left. Retested: 650 px in 2.6 s and in 1.2 s go up, the rest as
  before, and the page now follows the finger one to one. Release build 31 has the bug; build 33 has the fix.
- **Library scroll, before and after the list drawing cuts** (Songs, 606-track bench library, compiled; two rounds of
  16 flings per build). Paused, not playing as intended: the script's start command passed a folder path with a
  space, which adb's remote shell split (`scripts\device.ps1` quotes such paths; the throwaway script did not). Both
  builds ran the same way, so the comparison holds:

  | Moto | round 1 | round 2 |
  |---|---|---|
  | before (build without the cuts) | 0.06 % janky, 95th percentile 8 ms | 6.0 %, 19 ms |
  | after (build 33) | 6.1 %, 19 ms | 0.00 %, 8 ms |

  Each build has a clean round and a round with about 6 % janky frames in which the GPU's 90th percentile goes from
  5 to 14–15 ms: the misses come and go with the GPU's state, not with the build. Paused, the cuts make no
  measurable difference. **Playing** (the run repeated an hour later, playback started properly, muted):

  | Moto, playing | round 1 | round 2 |
  |---|---|---|
  | before the cuts | 4.9 % janky, 95th percentile 16 ms, 47 frames with slow draw commands | 4.6 %, 16 ms, 50 |
  | after (build 33) | 2.7 %, 15 ms, 8 | 2.7 %, 15 ms, 13 |

  While playing, the cuts (chiefly the mini player's waveform drawn without an offscreen layer) take janky frames
  from about 4.7 % to 2.7 % and the GPU's 90th percentile from 6–9 ms to 5 ms. The 12R is not measured yet.
- **M8 checks that need no Bluetooth hardware** (08-bluetooth-system.md, hardware checks 3, 6 and 7), Moto,
  Android 11, staging build, muted:
  - Shuffle and repeat from the system media controls (the media player in the notification shade): shuffle on →
    off → on, repeat all → one → off → all; the app followed every tap.
  - Sleep timer of 1 minute with fade (app volume at -40 dB, on a speaker whose media volume is 0): the fade starts
    at 50 s and falls evenly to 0 at 60 s; at 62 s playback is paused, the timer is off, and the volume is back for
    the next play.
  - A phone call, simulated by another holder of audio focus (`focus_grab`: transient focus with the voice-call
    usage for 7 s; the Moto has no SIM): with "Resume after an interruption" on, playback is held while the focus is
    away and carries on when it returns; with it off, playback pauses for good. A real call takes the same audio
    focus path; a real call is left for the owner's phone.
  - New debug commands for these: `vol`, `sleep`, `focus_grab`; the dump also gives the track id, the suppression
    reason, the sleep timer's minutes and the cast server's address.
- **Cast server soak with the PC as the receiver** (the night rules out the household's Cast speakers and TVs; the
  real-receiver soak and Wi-Fi blip stay for the daytime with the owner). The PC pulls the rendered WAV of a
  12-minute MP3 (`/r/<id>.wav`, 16-bit 44.1 kHz) from the Moto's server at real-time pace with a 20 s lead and a
  receiver-sized socket buffer, as a receiver's player does, looping the track for 15 minutes; at minute 5 the
  server drops every connection and refuses new ones for 8 s (`cast_blackout`). Log:
  `captures/cast-pc-soak-moto-20261121-0114.jsonl`. Result: 15.7 minutes, one reconnect (the drop: the client saw it
  4 s later, its retries were refused until the 8 s were over, then a `206` resumed at the exact byte), at most
  4.2 s without data, the lead never under the 2 s start buffer, no buffering period, every response a `206`.
- **Found: a resumed range was not bit-identical** to the uninterrupted render (07-chromecast.md says ranges join bit
  for bit). Two whole renders were equal; a range differed only in its dither: every sample within ±2 LSB (55 %
  equal, 43 % ±1), the music itself identical, so inaudible. The 16-bit dither came from a random generator that
  started over with every range. Fixed: the dither is now drawn from the sample's position (splitmix64, cheaper
  than the generator it replaces), so a range rebuilds the same noise. `WavStreamTest` now checks 16-bit seeks too
  (it skipped them, "not repeatable across seeks") and that the dither is triangular (mean 0, variance 1/6).
  Verified on the Moto: a range from the soak's resume point and one from an odd byte inside a sample equal the
  whole render from there, byte for byte.
- **Cold start**, staging build (built like a release), compiled, Moto: 292 ms to the first frame (`am start -W`;
  budget 700 ms). The release build had not been measured on the Moto (M11: debug build 1.66–1.74 s).
- **200 % font pass** (11-testing-hardening.md task 9), in this app only (new debug command `font`; the phone's own
  font setting is untouched): the player and Settings hold (lines wrap or end in "…"). Song and folder rows had a
  fixed height: the second line lost its descenders ("Mixed Baq") and rows touched. Rows now take at least their
  height and grow with the text. The mini player is a 64 dp bar: its two lines follow the system text up to 130 %
  (the open player shows them at full size). Checked again at 200 %: rows readable, nothing clipped.
- The debug overrides (`density`, `font`) recreated the app's whole content when turned on or off, so the screen fell
  back to the library root; a scripted Back then closed the app and the weather app behind it came forward, and one
  scripted tap landed on its first-run screen (on its logo: nothing changed; the phone was put back at the launcher).
  The overrides now keep the app's state; the scripts tap only what the screen dump shows.
- **Memory** (11-testing-hardening.md task 6, capped at 15 minutes): playing (muted), Songs-tab flings every 20 s,
  staging build: total PSS 104 MB at the start, 114.4 MB at 5 minutes, 114.5 at 10, 126.1 at 15 while scrolling,
  107.3 MB a minute later at rest (Java heap 20, native 19, graphics buffers 39 MB). No growth that stays; the
  plan's hour with samples 30 minutes apart is the owner's to run.
- **Lifecycle checks** (task 3, this app only), Moto:
  - Rotation (this app's orientation, not the phone's): **the screen fell back to the library's first tab** (Songs
    became Folders), and an open player or sheet would have closed: navigation lived in plain `remember` and the
    activity was recreated. The activity now handles orientation, size, density, font scale and night-mode changes
    itself (Compose redraws for them), so rotation, split screen and a system dark-mode switch keep every screen.
    Checked: Songs stays Songs, same process; the landscape layout draws.
  - Theme change (Light, then Dark): no crash, state kept.
  - Process death in the background (paused, Home, then the process ended): `am kill` leaves it alone while its
    media service lives, so the debug `die` ended it as the system would; on restart the queue, the track and the
    position (58,363 ms) were exactly as before.
  - Storage permission revoked while running (`pm revoke` on our package): Android ends the app; it opens on its
    welcome screen ("Get started"); with the permission granted again: library (20 tracks), queue and track as
    before.
  - Not run: split screen with another app and removing storage (another app and an SD card would be needed).
- **Resampler alias level** (01-native-decoder.md T6 item 7; new `ResamplerAliasTest` on the Moto): one-second
  tones made at 96 kHz with 50 ms fades, played at 44.1 kHz; output level against the tone:

  | quality | 20 kHz | 22.6 kHz | 23 kHz | 24 kHz | 26 kHz and up |
  |---|---|---|---|---|---|
  | 0 Normal | -1.3 dB | -15.3 | -19.9 | -36.5 | -91.5 to -115 |
  | 1 High (default) | -0.1 | -21.2 | -31.9 | -86.9 | -127 to -136 |
  | 2 Very high | -0.0 | -38.9 | -76.1 | -138.4 | -140 to -143 |

  Passband to 10 kHz within 0.1 dB at every quality, no sample beyond full scale. The default stays above -100 dB
  only for content within 2 kHz above the output's Nyquist frequency (its aliases land at 20–22 kHz, where music
  carries little at those levels); from 26 kHz up it is below -127 dB. libsoxr is not needed (the plan's condition
  read as audible aliasing); "Very high" is there for anyone who wants it. With abrupt tone starts the filter rang:
  one sample reached 1.04 at High for a -1 dBFS 22.6 kHz tone, as any steep filter would on a step.

Left open after this session (21–22 November):

- **12R**: the scroll after the drawing cuts is not measured. The phone left adb at 00:16 on the 21st, came back
  11:14–12:00 while the owner used it, and did not return through 08:45 on the 22nd (a script waited for it). It
  came back on 24 November at 17:57: the waiting script's three tries failed within 8 minutes, and it had swallowed
  the error. On 25 November the owner said to test on emulators instead, so the try was dropped; frame times need a
  real phone, so this stays unmeasured until the owner says the phones are back.
- **The Moto still has the test stay-awake settings** (`scripts\awake.ps1 -On`, set at the owner's request for
  testing; the originals are in `captures\awake-original.json`): stays on while charging, 30-minute timeout
  (originally never, 60 s; left on for the other sessions' runs). Restore with `scripts\awake.ps1 -Off -Devices moto`
  once it is back on adb. The 12R's were restored on 24 November at 18:05 (USB only, 5 minutes).
- The real Chromecast soak and the Wi-Fi blip (the owner's receivers, daytime), Bluetooth and Android Auto (the owner's
  hardware; Android Auto's developer settings), the 12R's screen-off CPU (needs the phone locked), TalkBack (a
  phone-wide setting), split screen and storage removal.

## Follow-up — waveform heights (2026-11-25)

- **Seek bar "too flat during a normal song with quiet and loud parts"** (the owner). Bar height was the absolute RMS
  over a 48 dB range with a 1.4 curve, blended 30 % with the peak: a verse 6 dB under the chorus stood at 84 % of the
  chorus's height, and mastered tracks peak near full scale in quiet and loud parts alike. Now the height is the RMS
  as amplitude against the track's own loud level (the RMS that 98 % of its columns stay at or under, at least
  -30 dB so a silent track stays flat): the chorus at full height, a verse 6 dB under it at half, an intro 18 dB under
  it at an eighth. The peak is no longer drawn. Heights are worked out when drawing, so stored waveforms are not
  analysed again; on a track's first play the bars rescale for a second or two while the analysis reaches its loud
  parts. `WaveformTest` checks the levels.
- Checked on the PC only (both phones off adb): three game soundtracks decoded with ffmpeg through the same columns,
  bytes and pooling (`captures/wave_preview.py`, image `captures/waveform-heights-before-after.png`). The two
  compressed electronic tracks now dip at their breakdowns where the old bars were level; the orchestral one has a
  low opening and a tall climax.
- Released as build 42 (25 November). Then checked on an emulator (Pixel 7 profile, API 35, the staging build;
  `captures/emu-wave-*.png`): in the centred view the orchestral track's quiet passages are short stubs beside
  full-height loud ones; the electronic track's whole-track view shows its ramp-in and both breakdown dips, as on the
  PC. Under the emulator's ARM translation the analysis ran at about four times real time, so the bars filled in over
  about a minute.

## M12 — Music sync with Cloudform on the PC (2026-11-30)

Plan: `docs/plan/12-sync.md` (the owner's answers in its section 12). The PC side was built on Cloudform's branch
`music-sync` and merged into its `main` on 1 December (`d1451b4`, after its build, unit tests, `e2e-smoke.sh`,
`e2e-music.sh` and svelte-check passed on the merge); both repositories pushed the same day (TrueForm `974c51b`).

- **Cloudform (S1).** Settings → Music sync, off by default (off, every music route answers 404 `music_sync_off`).
  Music libraries (kind `music`) stay out of Photos, the photo scanner, backups and groups. A music index in the cache
  database (audio, and artwork in folders that hold audio) with SHA-256 and a change feed (sequence numbers,
  tombstones, `cache_id`), fed by the folder watcher and a checksum worker. TrueForm phones (devices with
  `app = trueform`) may call only `/music/*`, `/device/me` and `/trash*`. Uploads never overwrite, except a replace
  that names the PC copy's checksum; deletes and replaces go to the Trash, only while the PC copy is unchanged, and only
  where the account may (an admin any file, another account what its phones sent; the feed's `deletable` tells the
  phone). An alert per delete batch; a file restored from the Trash is published at once. Web: Settings → Music sync
  (the switch, music folders and who may sync each, phones and their status, pairing by QR code).
- **TrueForm (S2, S3).** `sync/`: `SyncPlanner` (pure, JVM-tested), `SyncDb` (its own `sync.db`), `SyncApi`
  (`HttpURLConnection`), `SyncEngine`, `SyncJob` (JobScheduler: periodic, "Sync now" as a user-initiated job on
  Android 14+, a quick run at app start). `ui/sync/`: the library's review pill and sync line, Sync, Pair (also from a
  `trueform://pair` link), Folders to sync, Review, the Delete sheet in the song and folder menus; Settings → Sync. No
  new dependencies.
- **Decided:** sync state in `sync.db`, not `library.db` (whose `onUpgrade` drops every table). Pairing a TrueForm
  phone lives on Cloudform's Music sync page, not as a "Which app?" question under Devices. Music libraries can't be in
  groups. `.trueform/owner` holds only the app's package; an app no longer installed gives the folder up. No
  `If-Range`: a download resumed after a change on the PC fails the checksum and is fetched whole next run, and
  `.trueform/tmp` is emptied after a full pass. The plan file says all of this.
- **Found by the checks and fixed** (besides what the commits list): a family account's phone could replace a PC file
  it didn't add ("Send to PC" of a copy changed on the phone trashed the PC's); "Delete on PC" was offered where the
  account may not delete; before the first sync, Folders to sync counted Syncthing's copies already on the phone as
  still to copy (Save could be refused for room the phone didn't need) and didn't tick them; a library new on the PC
  never synced under "Everything"; the folder-owner marker and the battery prompt at pairing were missing.
- **Verified.** Cloudform: `cargo test -p cf-server` 44 passed; `scripts/e2e-music.sh` 18 checks passed; svelte-check
  0 errors; the Music sync page and its pairing dialog looked at in headless Edge. TrueForm: 56 JVM tests passed;
  `scripts/sync-emulator.sh` 21 steps passed on `Trueform_API35` (x86_64, the arm64 app under translation) against
  `cloudform.exe serve`: Syncthing's copies adopted; every Review choice; PC adds, edits, renames (moved, not copied
  again) and deletes; delete on the PC and Undo; TrueForm's Delete both ways; 12 removals held for one OK; a library
  new on the PC; one library offline while the other synced; 2,000 files copied in 71 s and, unticked, removed in
  20 s; a run killed mid-download went on from 26 MB; with Wi-Fi off the periodic job waited for an unmetered network;
  a family account refused on others' files and deleting its own. On screen (emulator): a `trueform://pair` link,
  pairing, the battery prompt, Folders to sync opening with what was already on the phone ticked (168 MB there, 225 KB
  to copy) and the run that followed (5 copies checked and kept, 2 copied); Review and the Delete sheet for a family
  account; Sync and Settings → Sync. "Sync now" ran as a user-initiated job (`dumpsys jobscheduler`: started as UIJ,
  ended with `jobFinished`).
- **Not verified:** a real phone (the owner wants the emulator for now); the owner's library and the move off
  Syncthing (S4, plan section 8); the installed Cloudform service; plain HTTP over the home network; a folder refused
  because another installed build claimed it (only the takeover of an uninstalled one ran); OnePlus's battery manager.

## Follow-up — pairing reads the QR code in TrueForm (2026-11-30)

- **"TrueForm isn't pulling up the camera for the qr code scan"** (the owner, pairing the 12R). The plan left the code
  to the phone's camera app (it holds a `trueform://pair` link), and the Pair screen said so; the owner looked for the
  camera in TrueForm, as Cloudform's app has one, and a camera app may not open a custom-scheme link anyway. The Pair
  screen now has "Scan the code": it asks for the camera, shows it at the top of the screen (the intro steps aside) and
  pairs as soon as it reads a TrueForm code; a code for Cloudform's photo app gets its own message. `QrScanner.kt` is
  Cloudform's scanner (CameraX and ZXing's core), M12's only new dependencies; the `CAMERA` permission, with the camera
  not required to install. Cloudform's pairing dialog now points to the scan button (Cloudform `7fc35f3`).
- Checked: `QrDecodeTest` (a pairing link in a camera frame with padded rows decodes; a frame without a code reads
  nothing); on the emulator, in the debug and the R8 staging builds, the button asks for the camera, the preview shows
  its picture inside the rounded frame and the reader gets its frames (640 × 480, about 30 a second). Not checked: a
  real code read through a camera (the emulator's cameras can't be pointed at one headless), the owner's phone.

## Follow-up — a sync check whenever TrueForm comes to the front (2026-12-08)

- **"A quick check each time you open TrueForm? Doesn't seem to be the case in practice"** (the owner). Right: the check
  sat in `MainActivity.onCreate`, so it ran only when the app started from scratch, which a music player that stays in
  memory rarely does, and then only as a JobScheduler job Android may put off. Now `onStart` calls
  `SyncEngine.checkOnOpen()`: with "Sync automatically" on, a check right away in the app, at most one every 2 minutes;
  on mobile data with "Use mobile data" off, the job that waits for Wi-Fi as before. Plan 6.4 says so.
- Checked on the emulator (a read-only `Trueform_API35` on port 5590: another session had the AVD) against a local
  Cloudform: opened again within 2 minutes, no check; back in front after 2 minutes from the home screen, a check;
  started from scratch, a check.


## Follow-up — embedded lyrics on Now Playing (2026-12-08)

- **"Add embedded lyrics support, with a button on the main player screen (maybe next to EQ) to follow along"** (the
  owner; lyrics were a non-goal of version 1 until now, PLAN.md section 2). A Lyrics button after EQ in the bottom row
  puts the track's lyrics in the artwork's place; `04-ui-ux.md` "Lyrics" has the details. The lyrics are read with
  FFmpeg when the player shows a track (`Native.lyrics`: every tag whose name contains "lyrics", the audio stream's
  first), not stored, so nothing needs a rescan. LRC text in a tag makes them synced (`library/Lyrics.kt`): the line
  being sung lights in the accent colour and the list glides along; a tap on a line plays from there; a scroll by hand
  holds the following for 3 s. Plain lyrics scroll by hand. Not read: ID3 `SYLT` frames (FFmpeg skips them) and `.lrc`
  files beside the music (music sync does not copy them either).
- Checked: `LyricsTest` (LRC with headers, an offset, two times on a line, word times, breaks; plain text with
  "[Chorus: Name]" kept; a synced tag preferred). On the emulator (`Trueform_API35`, read-only, port 5590), files made
  with ffmpeg: FLAC `LYRICS`, an MP3 with a real ID3v2.4 `USLT` frame (ffmpeg itself writes `TXXX:USLT`), M4A `©lyr`
  and Opus (the comment on the stream) all showed their lyrics; the synced ones lit the right line at 0:02, 0:07, 0:27
  and 0:32 and moved on; a tap on "Tenth line" played from 0:45; a scroll by hand stayed put and came back after the
  hold; a file without lyrics showed its artwork with the button dimmed; toggling off brought the artwork back; on its
  side the lyrics sit in the artwork's square.
- Not checked: frame times on a phone (the panel draws into a layer of its own for the faded edges); TalkBack.
- Found, not changed: with the phone on its side, the bottom row (EQ, Lyrics, Queue, Timer, More) gets no room on a
  phone the size of a Pixel 7 and is not drawn (the column of controls is taller than the screen).

## Follow-up — rescans that say what they do; tag edits that keep the file's date (2026-12-10)

The owner found two bugs: Rescan now and Full rescan gave no sign of doing anything, and songs whose tags and artwork
they edited on the PC with the file dates kept never reached the phone.

- Rescan now / Full rescan: their rows show the scan as it runs ("Looking for music · N files", "Reading tags x / y",
  with a spinner), then what the last scan found ("Last: 8:02 PM · 4 new, 21 removed"); a snackbar says it when a scan
  asked for there ends. They start at once instead of after the 2 s debounce. Found on the way: requests went through a
  conflated channel of flags, so a quick request (sync, Android's media observer) arriving behind a Full rescan
  replaced it, and the full one never ran; the flags are merged now. Full rescan also looks every picture up again
  (an edited cover keeps the size and date as often as an edited tag), and pictures held in memory are dropped after
  any scan that read tags.
- Music sync: a file sync replaces is marked for reading again (tags, artwork, waveform). The copy gets the PC's date
  back and often keeps its size, so the scanner's size-and-date check kept the old tags even once the new file was
  here. Cloudform (`0cabf9a`, pushed): the music index notices a change by the file's NTFS ChangeTime too, keeps the
  old checksum listed while it reads the file again (before, a changed file dropped out of a listing from scratch, and
  a phone could take its copy for one deleted on the PC), and reads every file once after the update; "Read again" on
  its Music sync page re-reads a whole library.
- Checked on the emulator (`Trueform_API35`, port 5590): the two rows during and after a Full rescan and a Rescan, and
  their snackbars; `scripts/sync-emulator.sh` against Cloudform `0cabf9a`, all passed, with a new step: an MP3's title
  edited on the PC inside its tag's padding and its date put back reaches the phone, and TrueForm shows the new title.
  New debug command `track --es path <file>` (title and tag state of one row) and `scan --ez asked true`.
- Not checked: the owner's real library (Cloudform reads every music file once after the update, at background
  priority); a phone.

## Follow-up — "arrived damaged" on every sync; logs can be copied (2026-12-10, later)

- The owner's sync log said songs "arrived damaged" on every run. A read-only check of the PC's music index (a copy of
  Cloudform's cache database) against the files: 39 of 744 songs, all in the album being worked on, were listed with
  a checksum their file no longer had, at the same size and date: edits made with the dates kept, before Cloudform
  0cabf9a. The phone downloaded each one every run and refused it. Cloudform 0.1.77 reads every music file once after
  the update, which lists them with their real checksums. The log line now says what was checked ("the copy doesn't
  match the PC's checksum (changed on the PC, or damaged on the way)").
- Sync log and Cast log: a Copy button beside the title (a long log fills the half-open sheet, so a button under it
  would be out of sight); "Copied" confirms it. Every message sheet's text can be selected with a long press. Checked
  on the emulator: the copied log pasted into a text field.

## Follow-up — lists keep their place on the way back (2026-12-14)

- The owner: going up a folder with a swipe lost the list's place, and every view should keep it. On the emulator the
  top level of a library with one music folder came back at the top in 4 of 5 tries (system Back too); deeper folders
  kept their place. The cause: the top level read the music folders with an empty list to start, so its first frames
  showed other rows (the list of music folders, or "No music found"), and the position the list restored was cut to
  fit them. The Folders tab now waits for the music folders before it draws a list.
- Each library tab keeps its own place while another tab is shown (before, a tab came back at the top). Playlists
  waits for its rows before drawing, like the other tabs.
- Checked on the emulator (a temporary AVD made like `Trueform_API35`, which is no longer on this PC; port 5650; 40
  folders, one holding 40): the top level 6 of 6 after a swipe or Back, a subfolder after a swipe, Folders and Songs
  after tab switches, a breadcrumb jump to the top, search results after Back. Not checked: a phone; Playlists with
  enough playlists to scroll.

## Follow-up — a folder opened from search is a folder page (2026-12-14)

- A folder opened from search while Albums (or another tab) was shown showed that tab instead of the folder: library
  pages took their tab from the one last shown, and folder pages are library pages. Folder pages now always show the
  folder browser. The tab shown is kept by name, not position: going back from such a folder returns to the tab you
  were on, reordering tabs in Settings keeps the one shown, and a breadcrumb or "Go to folder" lands on Folders
  (before, "Go to folder" chose the first tab, whatever it was).
- Checked on the emulator (the temporary AVD, port 5650): Albums, then search, then a folder shows the folder; a swipe
  goes back to search, Back to Albums; the top breadcrumb lands on Folders; with Albums first in the tab order, "Go to
  folder" from a song's menu lands in Folders.
- With one music folder, "Go to folder" made the top folder a level of its own, so going up showed the top level twice
  (first with an Up button). It leaves it out now, as the breadcrumbs do. Checked on the emulator: from a song in a
  top folder, one swipe reaches the top; from a song two levels down, two.

## Follow-up — UI review: feedback and small fixes (2026-12-14)

From a review of the UI on the emulator (the owner chose items 1–12 but 8, the mini player's waveform under its text;
shown it beside a strip along the bottom and a fainter waveform, the owner kept it as it is):
- Play next and Add to queue, from a swipe or a menu, say so in a snackbar ("Added to queue", "3 songs playing
  next"); a newer one replaces the one shown. "Remove from this playlist" offers Undo.
- A song row's swipe shows when it will act: grey until a quarter of the width, then the accent, with one tick when
  it arms. Its haptics follow the Haptic feedback setting (before, the swipe vibrated with the setting off).
- Counts say "1 song", "1 album", "1 file" (Artists, Songs, Playlists, album and playlist pages, search, the playlist
  menu, Android Auto, the scan line, sync's removals).
- Search opens the keyboard on a fresh search only: back from a result, the results stay in view.
- Menus (sheets) open at full height: half-open, a song's menu hid Track info and Delete under the gesture bar.
- Library tabs tell TalkBack which one is selected. Now Playing has one More (in its row of actions); the top bar
  keeps the cast button's place, so the title stays centred.
- Checked on the emulator (a temporary AVD made like `Trueform_API35`, port 5650): each of the above.
- Long lists (three screens and more: Folders, Albums, Artists, Songs, Playlists, playlist and smart-list pages) have
  a fast scroller: a thumb at the end edge while the list moves and a moment after; held, it widens in the accent,
  follows the finger through the whole list and shows the first letter where it is (Folders: of the subfolders;
  pages in their own order: none). It is the list container's gesture, so it starts only on the shown thumb, and a
  drag on a folder page scrolls instead of going up. `ui/components/FastScroll.kt`.
- Tapping the tab shown again at the top level brings its list back to the top (in a folder it still goes to the top
  folder).
- Two albums with the same name and artist (an album with a folder per disc and no album artist tags) show their
  folder after the artist ("Mixed Bag · Lossless", "Mixed Bag · Lossy").
- Checked on the emulator: the thumb's three looks (held with the letter, released, gone), a drag on Songs and on a
  folder of 40 subfolders, re-tapping Songs, the two "Formats" albums of the demo library.
- Predictive back, as 04-ui-ux.md planned it (it was not built: a plain back handler, and the manifest did not opt
  in): Android's back gesture now brings the page below into view as the finger moves; let go past the point and it
  goes back, return to the edge and it stays. Pages change through a `SeekableTransitionState`; during the gesture the
  page on top slides off whole over the page below (two half-faded pages mixed their text while it was held), other
  page changes keep their shared-axis fade. A sheet still closes and the player still collapses on the gesture, with
  no preview. `enableOnBackInvokedCallback` is on.
- Checked on the emulator: the gesture held half-way, then cancelled and committed; the Back key; the gesture over a
  menu and over the open player; a swipe up a folder in the list; opening pages after a gesture.

## Follow-up — thumbs up (2026-12-15)

The owner asked for a "thumbs up" tag they can give any song from the player.
- Now Playing has a thumbs up beside the title: an outline, filled in the accent once given (TalkBack: "Thumbs up,
  on/off"). One tap gives it, another takes it back. It stays put while the title slides with a track change.
- Playlists › Thumbs up (the first smart list, so also in Android Auto) lists every song given one, newest first,
  with no 200-song cap. An open list follows a change made in the player.
- Kept in the library database, not in the files: `tracks.thumbs_up_at`, when it was given (0 for none). A file that
  is moved or re-tagged keeps it, as it keeps its play count (the scanner keeps the row); a file that is deleted
  loses it.
- **Decided:** `library.db` migrates from now on. Its `onUpgrade` dropped every table (fine before the first release);
  released builds hold playlists and play counts, so version 2 adds the column with `ALTER TABLE` and each later
  version gets its own step. 03-library-scanner.md and 12-sync.md say so.
- Checked on the emulator (temporary AVD, port 5650): build 62's debug app with 21 songs, a play counted and a
  playlist of 2, upgraded in place to this build: version 2, the column added, the play count and the playlist kept.
  Then: the button off and on (the database has the time), next and back show each song's own state, the Thumbs up
  list, removing it from the player while the list is open empties the list, the list's empty text. A fresh install
  creates version 2, and a thumbs up survives a force stop.
- Not checked: a phone; landscape.
- 2026-12-16, the owner: the mark shows in song lists too, as a mark only (not a button). Every song row (folders,
  Songs, albums, artists, playlists, search) ends with a small filled thumb in the accent when the song has one, and
  so do the queue's rows. Lists follow a change made in the player; the queue reads the marks from the database, as
  its own track copies are cached. Checked on the emulator (temporary AVD, port 5650): marks given in the player show
  in the open folder list underneath, after the playing bars and a format pill on a hi-res row, and in the queue.
  Not checked: a phone; landscape.

## Follow-up — deleting songs (2026-12-16)

The owner: deleting a song was "bugged and janked". A screen recording on the emulator showed why. Fixed:
- The red Delete button grew across the sheet while its bar filled, pushing Cancel aside, then snapped back to its
  size once armed: the bar was a child box sized to a share of the row. It is drawn inside the button now, which keeps
  its size (Review's "Delete on PC" sheets share it).
- After Delete the song stayed listed for about 2.5 s, until a rescan found it gone, and then the scan line pushed the
  list down and back up; nothing said it was done. Now the library drops deleted songs at once (`Scanner.forget`: their
  rows and waveforms, folders left empty, playlists relinked) and a snackbar says `Deleted "…"`. Synced files keep sync's
  snackbar with Undo. The scan that still follows is silent: the scan line shows only for a scan still running after a
  second.
- The queue kept deleted songs: reaching one said "Can't play … Source error", and three in a row stopped playback. They
  leave the queue now (`QueueModel.removeTracks`, JVM-tested); the song playing gives way to the next one, and a queue
  left empty closes the player.
- The delete ran in the sheet's coroutine scope, cancelled when the sheet closed: a delete waiting for a sync run was
  dropped without a word, and an error from the PC never showed. It runs on the app's scope.
- Without All files access a delete did nothing and said nothing. It now says the song couldn't be deleted and offers
  the All files access page.
- When paired, opening the Delete sheet read the sync ledger (every synced file) and the PC's index on the main thread.
  They are read off it, before the sheet opens.
- A menu giving way to another sheet (Delete…, Add to playlist) resized in one frame; sheets animate their height now.
- A folder page whose last song is deleted goes up to its parent, and an album or artist page whose last song is
  deleted closes (before: an empty page under the old name). Search results follow library changes, so a song deleted
  from them leaves the list. A playlist's count leaves out songs whose files are gone, as its page does.
- Over the open player, snackbars sit on the artwork under the top bar: at the bottom they covered the play button.
- The sheet says a delete can't be undone, and a folder's says that everything in it goes.
- Sync: deleting a file in a sync folder that was never synced no longer adds an exclusion and offers an Undo that could
  not bring it back (12-sync.md 6.3).
- Checked on the emulator (temporary AVD made like `Trueform_API35`, port 5650, debug build), recorded with
  `screenrecord`: a song deleted from its folder (row gone in about 0.3 s, snackbar, queue 21 to 20, the follow-up scan
  found nothing and stayed hidden); the playing song deleted from the player (the next one plays, the player stays open,
  the snackbar over the artwork, the emptied folder page closed underneath) and from its folder list; a folder deleted
  from its menu (files gone, totals updated); a song deleted from search results; an album's last song deleted on its
  page (back to Albums); a playlist's count after one of its songs was deleted; All files access denied (the message,
  and its button opens the setting). JVM tests: 62 passed.
- Not checked: a phone, so no frame times (the sheet's resize and the arming bar were judged on the emulator's
  recording only); synced files (no PC in this run); landscape.

## Follow-up — a review of the whole app (2026-12-16)

The owner asked for a review (performance, compatibility, stability, bugs, UI/UX) and to release what it found with high
confidence. Fixed:
- **Android 10 (minSdk 29) crashed twice.** The artwork cache wrote WebP with `CompressFormat.WEBP_LOSSY`, which is API 30
  (`NoSuchFieldError` as soon as a cover was scaled); Android 10 now uses the old `WEBP`, lossy below quality 100. Settings ›
  All files access started a page Android 10 does not have (`ActivityNotFoundException`); all three All files access
  buttons go through `openAllFilesAccess`, which falls back to the app's settings page. Found by lint's `NewApi` and
  `InlinedApi` checks (lint is not part of the build); the test phones start at Android 11, so no device ran these paths.
- Sleep timer: cancelled or set again during its 10-second fade, the volume stayed where the fade was for the rest of
  the session (and the next fade started from there). The volume comes back in a `finally`.
- A file opened with "Open with TrueForm" played again, replacing the queue, whenever the activity was created again with
  that intent (back from Recents after Android ended the process, a language change). Only a fresh start handles it.
- Leaks: the player screen's listener stayed on the player after its activity was gone (one per recreation, each
  refreshed on every player event); the playback service's shuffle/repeat button collector ran on in the app's scope
  after the service was destroyed (holding the old service; one more per service start). Both end with their owner;
  the buttons are set only when shuffle, repeat or the setting change.
- Every library list re-ran its query on every settings write (a search saved to the recent list, a pause by unplugging,
  any toggle), because the lists watched all settings; they watch the folder sort, the one setting a query reads.
- "Reset all settings" also wiped private values (the cast key every receiver's links hold, the crash report already
  offered: it came back), and Android 10 tells no listener about `clear()`, so screens kept old values until something
  else changed. It now removes the settings key by key, as export leaves the private ones out.
- The waveform worker: a job cancelled by a skip cleared the reference to the job that replaced it, so after fast skips
  two analyses were queued and the next skip cancelled the wrong one (the old track kept the worker while the current
  one waited).
- Checked on an emulator (a temporary AVD like `Trueform_API35`, port 5650, debug build, the demo library): a file opened
  with "Open with", another folder played, the process ended (`die`) in the background, TrueForm opened from the
  launcher: the activity held the file's intent, the folder stayed queued and nothing played; sleep timer at -60 dB,
  volume 0.000575 in the fade, set again: back to 0.001; folder sort changed with a folder open re-sorted it, another
  setting did not; Reset all settings put theme, sort and haptics back (the dark theme came back on screen at once) and
  kept `_cast_key`, `_cast_port`; the notification's shuffle/repeat buttons followed four changes; three quick skips: the
  current track's waveform was analysed next; a per-app language change recreated the activity and the mini player
  followed the next track; artwork cache files written; no crash. JVM tests: 62 passed. Lint: `NewApi` clean.
- Not checked: Android 10 itself (no image for it here, and an x86_64 Android 10 image cannot run the arm64-only library);
  a phone.

Left open (found, not changed; each needs a decision or a measurement first):
- The media session's library callbacks (Android Auto, Bluetooth browsing, voice search) query the database on the main
  thread; Albums and Artists aggregate the whole library. Futures from `g.io` would move them off it.
- "Ignore tracks shorter than" deletes the short files' rows after reading them, so every scan finds them new again,
  reads their tags and reports them as new.
- `tracksUnder(recursive)` runs three queries per folder; the folders' `dfs_order` could select a subtree at once.
- Restoring a large saved queue reads its tracks on the main thread at start (`QueueController.restore`).
- `WaveformRepo` keeps a flow per track ever shown for the process's life; `presets.json` is written without a
  temporary file; "Reset all settings" asks for no confirmation.

## Follow-up — the review's open items (2026-12-17)

The owner asked for the five items left open above. Fixed:
- The media session's library callbacks answer with futures: reads on `g.io`, and where the queue follows (play, add,
  resume, the search count sent to the browser) on the main thread with the read in `withContext(IO)`. Search there
  reads the songs only (`searchTracks`), not albums and artists made from the whole library twice per search. A page
  is cut with Long arithmetic (a page size of `Int.MAX_VALUE` after page 0 overflowed into a crash). "Add to queue"
  adds the songs that exist; it read the song's whole folder, album or artist only to find the song in it.
- "Ignore tracks shorter than": the files it leaves out go to a new table, `short_files` (database version 3, a
  migration), with their size, date and length; the walk skips them while they are unchanged and still too short, so
  a scan no longer reads them again and reports them as new (nor the first time). Lowering the setting brings them
  back at the next scan.
- `tracksUnder(recursive)` and `libraryOrder` read the tracks in one query over the folders' `dfs_order` (a subtree is
  a run of it, as `nextFolderAfter` already used), where they ran three queries, or one, per folder.
- The saved queue's tracks are read on `g.io` from the start of the process; the player's creation takes the result
  (waiting for it if it is not done, as for the Cast check) and drops it.
- `WaveformRepo` keeps the flows of the last 64 tracks asked for, never one with a collector; a track's flow made again
  gets its waveform from the cache. `presets.json` (and `eq.json`) is written to a temporary file and renamed, one
  write at a time; "Reset all settings" asks first, saying what is kept.
- Debug commands for these checks: `browse` (a real `MediaBrowser`: `--es id`, `--es search`, `--es play`, `--es add`)
  and `check_order` (the one-query orders against a walk of `children()`, for every folder).
- Checked on an emulator (a temporary AVD like `Trueform_API35`, port 5650, debug build, the demo library and a 5 s
  WAV): with "Ignore tracks shorter than" at 10 s the first scan reported 21 new of 22 files, the next scans no new
  file; at 0 the WAV came back, at 10 it left again and stayed out of later quick scans and a full one. `check_order`:
  11 folders, none different, library order the same, in all three folder sorts. Browsing the root, Folders, a folder,
  Albums, Artists, Playlists, Recently added, a search, and play / add through the browser: right items, queue as
  asked; a missing song was not added; a malformed id (`track:5@folder:abc`) failed that request only (it threw on the
  main thread before). StrictMode (main-thread reads, debug build) showed none from the session's callbacks or the
  queue's restore; the ones left are older (the native library's load, settings, `scan_roots` in
  `MainActivity.onCreate`). A 20,000-entry queue at index 5, 30 s, survived `die`: same entry and position, paused.
  Reset all settings: Back left `folder_sort` set; Reset removed it, kept `_noisy_pause_at`, showed its snackbar.
  A preset saved from the equalizer: `presets.json` written, no temporary file left. Waveform shown after skips. No
  crash or ANR. JVM tests: 62 passed.
- Not checked: a phone (no timings: the gain on the main thread is reasoned, not measured), Android Auto or a car's
  Bluetooth browser themselves (the `MediaBrowser` takes the same session path), an upgrade from version 2 of the
  database on a device (the migration is one `CREATE TABLE`; the emulator started empty).

## Follow-up — bugs, optimizations and ideas (2026-12-21)

The owner asked for more optimizations, good ideas and bug fixes. Read in full this time: casting, the second half of
sync, the player screens, the library lists, the equalizer page, the sheets.

Bugs, reproduced on build 67's code on an emulator first:
- **A playlist with the same song twice closed the app when opened** (`Key "16" was already used`): rows were keyed by
  song. Reached by adding a song twice, or saving a queue that holds one twice. Rows are keyed by song and occurrence;
  adding a song a playlist has already is refused with a word; "Remove from this playlist" takes the row it was opened on.
- **"Play … on TrueForm" by voice** (Assistant, a car) never played what was said: the words went unread, and the request's
  empty answer emptied the player. Playing, the song started over (22.8 s to 2.5 s); paused, the queue showed songs and
  the player held none. Now it plays them (below), and what is not found leaves the queue alone.
- **Sleep timer, "End of this track"**: on every phone with Google services the next song was heard for a moment (it
  stopped 67 ms into it): the timer asked whether the player is an ExoPlayer, and there it is Media3's CastPlayer around
  one. It now stops the phone's own player exactly at the end. Set while paused, it cancelled itself within a second (it
  asked every second whether the music was paused); a pause keeps it now. The button said "0 min"; it says "Track end".
- A swipe to the same song (one song on repeat all, or queued twice) left the cover stuck at the edge and the title gone.
- "Keep the screen on while the player is open" kept it on in the whole app.
- The equalizer page's meters ran on with the screen off: 308 main-thread wake-ups and 270 ms of CPU in 10 s, now 8 and
  10 ms, as on any other page.
- "Go to album" on the album's own page opened it a second time (two Backs to leave).

Bugs found by reading, fixed and not reproduced:
- "Check now" said "up to date" without a connection (now a JVM test), and when an update was already downloaded.
  Cancelling Android's install question threw the download away; it stays ready. The APK is copied off the main thread.
- A full phone closed the app when a cover was cached; ticking a folder in Folders to sync with no room left closed it
  (a bar of zero width); stopping one of two sync jobs stopped the other.

New:
- **Playlists, thumbs up and play counts survive** (03-library-scanner.md T8): they hung on rows that go with their files,
  in a database that is not backed up. A song that goes (deleted, its folder excluded, renamed on the PC) and returns gets
  them back, also moved, renamed or converted; a copy of a few kilobytes goes with Android's backup to a new phone;
  Export and Import carry it too. Database version 4.
- **Search** takes words in any order across title, artists, album and file name ("queen bohemian"), without accents or
  apostrophes ("bjork", "dont stop", "acdc"), closest names first. It showed the first 50 matches in the order they were
  scanned. Bluetooth, Android Auto and voice use the same.
- **"Play …"** finds a playlist, artist, song, album or folder by name; `MEDIA_PLAY_FROM_SEARCH` for Assistant.
- Notification buttons can be **Shuffle and thumbs up** (Settings › Bluetooth and outputs), so a song can be rated from
  the lock screen or a car.
- **Import a playlist** (M3U) in Playlists; export had been there alone. Songs are found by the end of their path, so one
  made on the PC works.
- A long press on the app's icon: Shuffle all, Thumbs up, Search. "Go to artist" in a song's menu. "Added to …" when a
  song goes into a playlist, Undo when a playlist is deleted.

Measured, and mostly not done:
- Compiling the app as an update installs (a baseline profile with a `.dm` beside the APK; an update installs uncompiled,
  `status=verify`). Emulator, staging build, 9 cold starts each: not compiled 1266 and 1473 ms, from a profile 1183 ms,
  everything compiled 1235 ms; scrolling the same in all four (1.5–1.8 ms of main thread a frame). Not worth touching the
  updater for. A phone may differ; not measured.
- The audio library (5 MB) is loaded on a background thread now, not while the first screen is built; no difference in the
  cold start could be measured on the emulator (released code 1541 and 1332 ms, this 1810 and 1267 ms: noise).
- Faster natural sorting: Songs takes 6 ms for 741 songs and 0.21–0.24 s for 20,000, off the main thread.

Left for the owner: what the plan keeps for them to decide (PLAN.md section 2: widget, crossfade, playback speed, loudness
of untagged files and so on). New debug commands: `browse --es voice`, `playlist`, `fake` (songs in the database only, to
time a large library) and `bench`.

- Checked on an emulator (a temporary AVD like `Trueform_API35`, port 5650, the demo library): the released build's data
  taken over by this one (database 3 to 4), and a version 2 database; three songs taken off the phone, a scan, and
  brought back in place, moved and renamed: thumbs up, plays and playlist rows back; Android's backup (local transport),
  uninstall, reinstall, scan: all of it back; Export, the app's data wiped, Import: the same; eight "Play …" requests and
  the Assistant's intent; the shortcuts; thumbs up given and taken back in the notification; a PC's M3U with four songs
  (three found, one said to be missing); a song deleted from its menu and brought back; short songs left out and let in
  again; the bugs above again; `LibraryTreeTest`. The new parts again in the staging build (R8). No crash. JVM tests: 73
  passed. No call to a list method that only Android 15 has (`reversed`, `removeLast`…) in the compiled code.
- Not checked: a phone; Assistant and a car themselves (their requests were made by a `MediaBrowser` and an intent); a
  Chromecast ("End of this track" while casting still stops just after the next song begins); Google's own backup.

## Follow-up — the volume while casting (2026-12-21)

The owner: "volume control while chrome casting jumps around a lot. Sometimes even volume down makes the volume go up on
my TV."

- **Cause** (read in the compiled classes of Media3 1.11.1 and play-services-cast 22.3.1): `RemoteCastPlayer` takes a
  step from the level the receiver reported last and lets every report overwrite that level. Reports come late: with a
  TV slower than two presses, the report of the first press arrives while the TV is already lower, and the next press
  down asks for more than the TV is at. Android's slider followed the same late reports. `CastSession.setVolume` tells
  nothing back, and every request also carries the level the phone believes the receiver to be at.
- **Now** `cast/CastVolume.kt`, behind `SessionPlayer` (07-chromecast.md T4): a step counts from what was asked for last,
  one request is on its way at a time, the receiver's reports count again after 3 s of quiet, and the slider shows the
  level asked for. The cast log has every level asked for and reported.
- **Before and after**, on an emulator (a temporary AVD, port 5650): no Chromecast can be reached from there, so a stand-in
  TV was put under the real Media3 and Google cast classes (a `CastSession` whose connection was replaced; temporary code,
  not committed), and the presses went through Android's media session service, as the keys do. The TV took 300 ms a
  request. Only "volume down" was pressed:

  | | the TV went (%) | the slider went (of 20) |
  |---|---|---|
  | before, 8 presses from 50 % | 45 40 35 **40** 35 35 30 25 | 9 8 7 6 5 4 3 2 **7** 6 5 |
  | now | 45 35 20 10 | 9 8 7 6 5 4 3 2 |
  | before, held for 12 steps from 80 % | 75 70 65 60 55 50 **70** 65 60 55 **65** 60 | 15 … 4 **11** 10 **14** 13 12 11 **13** 12 |
  | now | 75 50 20 | 15 … 4 |

  A TV of 900 ms a request, ten presses from 80 %: 75 50 30. The slider dragged from 5 to 15: 25 65 75. The TV's own
  remote to 32 %: the slider followed, one press down asked for 27 %.
  With the stand-in playing a queue, the real volume keys: eight down from 50 %, 10 %; the phone's own volume untouched.
  Wi-Fi gone and back (the TV turned to 70 % meanwhile): the slider at 70 %, three down 55 %. After the cast the keys
  change the phone's volume again. While the receiver is paused the keys are the phone's: Android sends them only to a
  session that plays. No crash.
- JVM: `CastVolumeTest` (8 tests: TVs of 20 to 1500 ms a request, 15 to 100 steps, one that does not follow, its own
  remote, the slider, a held key; and Media3's way, which has to turn the simulated TV up). 81 tests passed.
- Not checked: a real Chromecast or TV. The slider in Google's own cast dialog (the cast button while connected) is
  Google's code and unchanged.

## Follow-up — review with Opus 5.6 (2026-12-26 and 27)

The owner asked for improvements (optimization, bugs, UI/UX), an adversarial audit of them, and a release. Everything named
"reproduced" was seen on build 69's code first, on an emulator (a temporary AVD like `Trueform_API35`, port 5650).

**The one that mattered most: settings that did nothing.** In build 69 as published (seen in pictures, on the emulator) a tap on a
switch stored the value and the switch stayed where it was, a second tap stored the same value again; "Theme: Light" was stored
and the app stayed dark until the next start. Two causes:
- Every build: a row of the settings page has the same parameters before and after a change, so Compose skipped it. Rows read
  their value as state now.
- The released app only: the app followed its preferences through a listener, which SharedPreferences hold weakly; the field that
  kept it alive is only written, and R8 removes such fields, so the first memory collection took it away. Every write tells the app
  itself now (`Settings.edit`); `SettingsTest` uses preferences that never call a listener and fails with the old code.

It was found when the new sorting did not react in the staging build. **For later: a change is checked in the staging build too, and
by what the screen shows, not only by what is stored.**

Crashes and data, reproduced:
- A file that switches between stereo and mono closed the app (SIGSEGV in the resampler), one that switches its sample rate went on
  at the wrong speed. The resampler is drained and set up anew at a change. `DecoderCorpusTest.formatChangesMidFile`, three new files.
- An answer that is not Cloudform's at the PC's address (a hotspot's sign-in page) closed the app at every start with sync on.
- A subfolder that could not be listed for a moment lost its songs, and with them waveforms and dates ("3 removed", then "3 new").
- Songs of a playlist whose files were missing were dropped from it for good by "Remove from this playlist".
- A folder renamed while its songs were queued: "Can't play" for every other song, and a stop after three. The queue follows the
  library now, also for edited tags, deleted songs and covers replaced by sync, without a gap in the song playing.
- "Delete from phone and PC" for more than 200 files (the PC refuses them in one request): 200 at a time, each settled on its own.

Playback and equalizer, reproduced:
- A broken file held playback up for 3.8 s, now 0.28 s; skipping onto one while paused no longer starts the music. "Repeat one"
  counted one play however often the song played. "Previous restarts the track" off was ignored by the notification and headsets.
- "Remember EQ per output" began only when the full player was first opened. The last move of a slider could be lost (read, now a
  test). An update that can't be installed says why; it closed the app.
- "Open with TrueForm" from Android's Files app ("TrueForm can't open that file"), and attachments that are no file here.

UI (04-ui-ux.md has the details): the player on its side shows all its controls (Queue, EQ, Lyrics, Timer and More were missing); a
seek while paused shows at once; the queue shows every title and the whole time left (songs past the 33rd showed "…"); "Playing
from", the artist and the album are links; Songs and Albums can be sorted; a button goes to the song playing; playlists can be put
in order; an album by several artists says "Various artists"; Undo in the equalizer; output profiles can be deleted; exports go
where one chooses; a way on after "Don't allow"; "All files access" starts a scan when it is turned on; the app comes back where it
was after Android ended it in the background; text at 200 % on the player and its sheets.

Measured (the PC was busy with other sessions, so old and new were run in turn):
- A scan of 5,146 unchanged files: app CPU 1,993 ms before, 1,561 and 1,613 ms now; its second phase 55–174 ms before, 1–7 ms now,
  as folders, playlists and lists are touched only when something changed.
- The paused player open, 10 s: 140 main-thread wake-ups and 75 ms of CPU before, 30 and 15 ms now.
- Thirty skips through songs without a stored waveform: 19 analysed within a minute and going on before, 4 now.
- 20,000 songs: by artist or album 0.25–0.27 s (by title 0.72 s), every title for the queue about 0.1 s; off the main thread. A
  queue of 20,000 different songs opens within about a second on the emulator, with all titles.
- Releases: tests and APK took 203 to 353 s in the five runs before (270 s on average, two Gradle runs one after another), 241 s with
  build 91, the first in one run; the whole workflow 263 to 397 s before, 304 s now. Less than hoped: R8 alone needs about two
  minutes and shares the runner's four cores with lint and the tests. `scripts\test.ps1`: 12.5 to 8.3 s with nothing to do, 17.9
  to 14.1 s with every test run again. The tests themselves are the same, 81 before and 111 now, and take 4 s.

Checked:
- 111 unit tests and 24 device tests (`DecoderCorpusTest`, `ScannerWalkTest`, `OpenedFileDeviceTest`, `LibraryTreeTest`, the DSP and
  resampler tests), all passed; the release workflow's command line whole on the PC (version code from `TF_BUILD_NUMBER`, read
  anew when it changes).
- The reproductions above again in the staging build. An update from build 69's code: the same songs, dates, plays, playlists and
  waveforms, no file read again.
- The screens in the dark and the light theme, at 200 % text, on its side at 411, 360 and 327 dp of height; the process ended in the
  background with a folder, an album, the Songs tab and the player open, and with a folder gone by then.
- Android 11 (a temporary AVD): the first run with two refusals and the way over the settings, playback, the queue, the player on its
  side, the return after the process ended.

Not checked: a phone (the owner wants emulators for now), so no frame times; a Chromecast; a real PC for sync (a stand-in server
answered; `scripts\sync-emulator.sh` would have cleared the emulator's music); TalkBack by ear; Bluetooth and a car.

Released as build 91 (27 December 2026): version code, checksum and signing certificate are right. On the emulator build 69 as
published found it, downloaded and installed it by itself; songs, dates and the playlist were still there, the switches of the
settings page moved at every tap, also after memory collections, and the theme changed at once.
