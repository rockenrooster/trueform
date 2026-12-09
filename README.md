<div align="center">

<img src="docs/images/icon.svg" width="96" height="96" alt="TrueForm icon">

# TrueForm

**A hi-fi music player for Android, built around your own folders.**

No account, no ads, no streaming. Your files, played true to the recording.

<a href="https://github.com/rockenrooster/trueform/releases/latest/download/trueform.apk"><img src="https://img.shields.io/badge/Download-APK-FF7F4C?style=for-the-badge&logo=android&logoColor=white" alt="Download the APK" height="40"></a>

<a href="https://github.com/rockenrooster/trueform/releases/latest"><img src="https://img.shields.io/github/v/release/rockenrooster/trueform?label=latest&color=FFA14B" alt="Latest build"></a>
<img src="https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white" alt="Android 10 or later">
<img src="https://img.shields.io/badge/CPU-64--bit%20ARM-7CE4FF" alt="64-bit ARM">

<br><br>

<img src="docs/images/banner.png" alt="TrueForm: the library, the player and synced lyrics">

</div>

## Why TrueForm

- 📁 **Folders first.** Browse your music the way it sits on your phone, with Albums, Artists, Songs and Playlists
  next to it. When a folder ends, the next one plays.
- 🎧 **Sound you can trust.** FFmpeg decodes every file at its own sample rate, gapless, up to 32-bit / 384 kHz. With
  every effect off, the audio is untouched.
- 🎚️ **An equalizer that never clips.** 5, 10, 15 or 31 bands, or simple sub-bass / bass / mid / treble dials. The preamp follows
  the curve by itself, a limiter catches the rest, and each output (speaker, headphones, every Bluetooth device)
  remembers its own EQ.
- 🌊 **Waveform seekbar.** See the whole song's loudness and jump straight to the part you want.
- 🎤 **Lyrics.** Lyrics stored in your files show on the player. Synced lyrics follow the song line by line; tap a line
  to jump there.
- 📺 **Chromecast without dropouts.** The Chromecast fetches whole tracks from your phone and keeps its own queue, so
  a busy phone or a Wi-Fi blip doesn't stop the music.
- 🚗 **Bluetooth and cars.** Buttons, artwork and song info in the car, library browsing and voice search, and
  (if you want) playback that resumes when your headphones or car connect.
- 💻 **Sync with your PC.** Keep chosen folders of your PC's music library on your phone, kept up to date by
  [Cloudform](https://github.com/rockenrooster/cloudform).
- 🔄 **Always up to date.** TrueForm checks GitHub for new builds and updates itself in a couple of taps.
- 🎨 **Yours to tune.** Dark, light, black or follow-the-system themes, colours taken from the album art, and every
  setting searchable.

## Screens

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/now-playing.png" width="250" alt="Now playing"><br><b>Now playing</b></td>
    <td align="center"><img src="docs/screenshots/lyrics.png" width="250" alt="Synced lyrics"><br><b>Synced lyrics</b></td>
    <td align="center"><img src="docs/screenshots/library.png" width="250" alt="Folder browsing"><br><b>Your folders</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/equalizer.png" width="250" alt="Equalizer"><br><b>Equalizer</b></td>
    <td align="center"><img src="docs/screenshots/sync.png" width="250" alt="Sync with your PC"><br><b>Sync with your PC</b></td>
    <td align="center"><img src="docs/screenshots/settings.png" width="250" alt="Settings"><br><b>Searchable settings</b></td>
  </tr>
</table>

## Get started

1. **Download** [`trueform.apk`](https://github.com/rockenrooster/trueform/releases/latest/download/trueform.apk) on
   your phone and open it. TrueForm isn't on the Play Store, so Android asks you to allow installs from your browser
   (or file manager) once.
2. **Open TrueForm** and allow access to your music.
3. **Choose your music folders.** TrueForm scans them and picks up new music as it arrives.
4. **Play.** Tap a folder, album or song. Swipe a song right to play it next, left to add it to the queue.

New builds show up in the app by themselves (Settings › Updates). Your library, playlists, EQ and settings stay when
you update.

## Lyrics

Tap **Lyrics** on the player (next to EQ) to swap the artwork for the song's lyrics. The button is dimmed when the
file has none.

- **Synced lyrics** (LRC text with times, like `[01:02.50] a line`) light up line by line. Tap a line to play from
  there; scroll freely, and the lyrics catch up again after a few seconds.
- **Plain lyrics** scroll by hand.

TrueForm reads the lyrics stored in the file itself: MP3 (`USLT`), FLAC, Ogg and Opus (`LYRICS` or
`UNSYNCEDLYRICS`), M4A (`©lyr`), APE and WMA. A tag editor such as [Mp3tag](https://www.mp3tag.de/) or
[MusicBrainz Picard](https://picard.musicbrainz.org/) can add them. Separate `.lrc` files are not read.

## Sync your music from your PC

If your music lives on a Windows PC, [Cloudform](https://github.com/rockenrooster/cloudform/releases/latest) can keep
it on your phone:

1. On the PC, install Cloudform and turn on **Settings › Music sync**, then choose **Pair a phone**.
2. In TrueForm, open **Settings › Sync › Sync with your PC** and scan the code.
3. Pick the folders you want on the phone.

Changes on the PC reach the phone by themselves, on Wi-Fi by default. Changes made on the phone wait for your OK
before they touch the PC, and nothing on the PC is deleted without asking.

## Formats

| Kind | Formats |
| --- | --- |
| Lossless | FLAC, ALAC, WAV, AIFF, WavPack, APE, TTA, WMA Lossless |
| Hi-res | DSD (DSF, DFF), up to 32-bit / 384 kHz PCM |
| Lossy | MP3, AAC / M4A, Ogg Vorbis, Opus, WMA, Musepack, AC-3, DTS |
| Playback | gapless, ReplayGain (track or album) |

## Questions

<details>
<summary><b>Android warns about installing the app. Is it safe?</b></summary>

TrueForm comes from this repository's GitHub releases, not the Play Store, so Android treats it as an app from an
unknown source. Every release is built from the public code here by GitHub Actions and signed with the same key, and
its SHA-256 checksum is published next to the APK (`trueform.apk.sha256`).
</details>

<details>
<summary><b>A song or folder is missing.</b></summary>

Check that its folder is in **Settings › Library › Music folders**, then tap **Rescan now**. Folders with a `.nomedia`
file, and APE, WavPack and DSD files, need **All files access** (same page).
</details>

<details>
<summary><b>Does my phone work?</b></summary>

Any phone with Android 10 or later and a 64-bit ARM processor, which is nearly every phone from the last several
years.
</details>

<details>
<summary><b>What does TrueForm send over the internet?</b></summary>

Nothing about you. It asks GitHub whether a newer build exists (you can turn that off in Settings › Updates), talks to
your own Chromecast when you cast, and to your own PC when you sync. Your music never leaves your devices.
</details>

<details>
<summary><b>Casting stops when the screen is off.</b></summary>

Let TrueForm run without battery restrictions: **Settings › Cast › Battery restrictions**.
</details>

## Build it yourself

You need JDK 17, the Android SDK (compile SDK 37.2, NDK 28.2.13676358, CMake 3.22.1) and a Linux shell (WSL on Windows)
to build FFmpeg once:

```sh
NDK=/path/to/android-ndk-r28c bash scripts/build-ffmpeg.sh   # without NDK= the script downloads the Linux NDK
./gradlew assembleDebug
```

The debug build installs as `dev.trueform.player.debug`, next to the release app. More in [`docs/`](docs): how releases
and the updater work ([RELEASE_PIPELINE.md](docs/RELEASE_PIPELINE.md)), the design ([plan](docs/plan/PLAN.md)) and
what was built and measured ([PROGRESS.md](docs/PROGRESS.md)).

## Licenses

TrueForm uses FFmpeg (LGPL 2.1 or later), AndroidX and Media3 (Apache 2.0), the Google Cast framework, the Inter
typeface (OFL) and Material Symbols (Apache 2.0). Details and the recipe for rebuilding FFmpeg:
[docs/LICENSES.md](docs/LICENSES.md).
