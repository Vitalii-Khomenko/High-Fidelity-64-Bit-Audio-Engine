# HiFi Player — native 64-bit audio engine for Android

**English** · [Русский](README.ru.md)

An Android player for music, audiobooks, internet radio and podcasts, built around its own C++ playback engine:
decoders, 64-bit DSP, a DSD-to-PCM decimator, gapless transitions and an Oboe
output stage, with a Kotlin / Jetpack Compose app on top.

<p>
  <img src="docs/screenshots/player_dark.png" width="200" alt="Player, dark theme">
  <img src="docs/screenshots/player_light.png" width="200" alt="Player, light theme">
  <img src="docs/screenshots/settings_dark.png" width="200" alt="Settings">
  <img src="docs/screenshots/library_dark.png" width="200" alt="Library">
</p>
<p>
  <img src="docs/screenshots/radio_dark.png" width="200" alt="Radio stations">
  <img src="docs/screenshots/podcasts_dark.png" width="200" alt="Podcasts">
  <img src="docs/screenshots/podcast_player_dark.png" width="200" alt="Podcast in the player">
  <img src="docs/screenshots/sound_dark.png" width="200" alt="Sound settings">
</p>

## What the engine does

| | |
|---|---|
| **Formats** | FLAC, WAV / RF64 / W64, AIFF / AIFC, MP3, DSF and DSDIFF (DSD64 – DSD512), WavPack, Monkey's Audio (APE), TTA, Ogg Vorbis, Ogg Opus — own decoders, lossless ones bit-exact. AAC / HE-AAC (M4A, M4B), ALAC and more through the phone's MediaCodec (ALAC only where the phone has a decoder for it: Samsung phones don't). CUE sheets (one file per album) play as separate, gapless tracks. |
| **Precision** | Decoding, EQ, ReplayGain and the DSD decimator run in `double`. Integer PCM up to 32 bit and 64-bit float WAV enter the pipeline bit-exact. The device receives 32-bit float. |
| **DSD** | Two-stage linear-phase FIR decimation to 88.2 / 96 kHz: flat to 24 kHz, aliases suppressed by 110 dB, unity gain. |
| **Gapless** | The next track is pre-opened; same-format tracks join sample-exactly, a format change reopens the stream after the queue drains. |
| **Transport** | Pause and resume stop and restart consumption at an exact frame — no re-seek, no lost samples. Volume and fades act after the buffer, so they are heard immediately. |
| **Speed** | 0.75× – 2.0× with pitch preserved (Sonic, converted to float processing). At exactly 1.00× samples pass untouched. |
| **Loudness** | ReplayGain (track / album) from Vorbis comments, Opus R128 gains, ID3v2, APEv2 and MP4 tags, limited by the tagged peak. Files without tags are measured (EBU R128, true peak) in the background and normalised the same way. A true-peak limiter keeps inter-sample peaks under −1 dBTP (bit-exact below it). |
| **EQ and crossfeed** | Parametric EQ with up to 20 filters, five-band graphic mode, AutoEQ headphone profiles (searchable in the app, ~9000 models) or any Equalizer APO file; headroom from the real response peak. bs2b crossfeed for headphones (three presets). |
| **Robustness** | Device switches (Bluetooth, USB, headphones) reopen the stream with the same format; unsupported multichannel layouts fold down to stereo; Oboe resamples when the device refuses a rate. |

Measured by the native test suite (`tests/native`), on the host:

- DSD64 1 kHz tone: gain error 0.0000 dB; in-band SNR equals the test modulator's own (71.8 vs 71.7 dB) — the decimator adds no measurable noise.
- DSD64 70 kHz tone: the 18.2 kHz alias is 110 dB below the input.
- Time-stretch at 1.25×, −66 dBFS tone: SNR 149.5 dB (the original 16-bit Sonic: 31 dB).
- MP3, 10 minutes: 20 seeks near the end take ~18 ms in total (seek table built while opening).

Details: [docs/AUDIO_ENGINE.md](docs/AUDIO_ENGINE.md).

## The app

- **Player** — cover, title, artist and album, synced lyrics (`.lrc` next to the file or in the tags), format chips (codec, rate, bits, DSD, ReplayGain, output), a pixel spectrum of what is actually being heard, transport, shuffle / repeat, and the queue.
- **Library** — **albums** (cover grid) and **artists** built from the tags of your folders, **folders** (every folder with its own files in file-name order, whatever the artists — for mixes, compilations and podcasts), with search; **sources**: folders through the Storage Access Framework (with a folder browser and CUE sheets), a device scan (MediaStore), DLNA / UPnP servers with folder navigation (FLAC, WAV, WavPack and TTA start playing while they download), and saved playlists. Audio files can also be opened from a file manager (*Open with*) or shared to the player. The interface is in English; Cyrillic file names and tags (UTF-8, Windows-1251) are read and searched as before.
- **Radio** — 32 independent stations without ads (SomaFM, NTS, FIP, KEXP, Radio Paradise, dublab, NRK and others) in five categories, with favourites, the current song's title, and a buffer that rides out short network gaps and reconnects by itself. MP3 and AAC streams play through the same engine as files.
- **Podcasts** — search shows and episodes (Apple's podcast directory, no account), subscribe, see the latest episodes, and play at once while the episode downloads: seeking works anywhere, also in the part not downloaded yet. A queue of its own, −15 / +30 seconds, a speed of its own, the position of every episode, heard marks, and downloads for offline listening.
- **Sound** — volume, speed and time-stretch profile, EQ (5 bands or parametric with AutoEQ), crossfeed, ReplayGain mode, loudness measurement, true-peak limiter.
- **Widget** — home-screen player with cover and transport buttons.
- **DLNA renderer** — optional: the phone shows up on the Wi-Fi as a player (UPnP MediaRenderer) that BubbleUPnP, foobar2000, Windows "Cast to device" or Kodi can send music to, with gapless next track, seek, volume and state events.
- **Settings** — theme (system / dark / light), *Music* or *Books* listening mode (Books keeps a bookmark per file and marks finished chapters), sleep timer with a 30-second fade, the signal path from file to device, and *Share error log* (crashes and tracks that would not play are logged on the phone; nothing is sent unless you share it).

Playback lives in a foreground service with a media session: notification,
lock screen, headset and Bluetooth buttons, audio focus and "becoming noisy"
all work without the UI; the cover shows on the lock screen and in the
notification. **Android Auto** shows the queue, albums (with covers), artists,
saved playlists, folders, radio stations and podcasts and supports voice search ("play … on HiFi Player"). The visual design follows [airwitech.com](https://airwitech.com):
ink and paper colours, violet / amber / cyan tones, Sora and Source Sans 3,
square shapes, hairline rules and pixel glyphs.

## Download

Signed APKs are on the [Releases](https://github.com/Vitalii-Khomenko/High-Fidelity-64-Bit-Audio-Engine/releases) page: the newest version and the one before it.

## Build

Requirements: JDK 17 or 21, Android SDK 35, NDK 28.2.13676358, CMake 3.22.1.

```bash
./gradlew assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Release signing,
the side-by-side `audit` variant and toolchain notes are in
[docs/BUILDING.md](docs/BUILDING.md).

## Tests

```bash
bash tests/native/run.sh                 # engine: ASan + UBSan, real fixtures in every format
TSAN=1 bash tests/native/run.sh          # plus ThreadSanitizer on the player scenarios
./gradlew testDebugUnitTest lintDebug    # JVM tests and Android lint
```

The native suite needs only a C/C++17 compiler (SoX, FLAC and LAME enable the
encoded-file fixtures). See [docs/TESTING.md](docs/TESTING.md).

The app is also being tested on real devices (Samsung Galaxy A55, a Xiaomi phone,
USB DACs) with every release; what is confirmed and what is still in progress is
in [docs/TESTING.md](docs/TESTING.md#on-real-devices).

## Documentation

| | |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Layers, threads, data flow, persistence |
| [docs/AUDIO_ENGINE.md](docs/AUDIO_ENGINE.md) | The native engine in depth |
| [docs/BUILDING.md](docs/BUILDING.md) | Toolchain, variants, signing |
| [docs/TESTING.md](docs/TESTING.md) | Automated tests and the device checklist |
| [docs/ROADMAP.md](docs/ROADMAP.md) | Known limitations and next steps |
| [docs/DIRECT_OUTPUT_PLAN.md](docs/DIRECT_OUTPUT_PLAN.md) | Plan for bit-perfect USB output past the Android mixer |
| [CHANGELOG.md](CHANGELOG.md) | Release notes |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | Bundled libraries and fonts |

## Honest limits

By default Android mixes all apps in shared mode at its own rate (the engine
converts to that rate itself in 64-bit) and applies its volume and effects.
With a USB DAC the app can go past Android: its *own USB driver* (any Android
version, UAC1 / UAC2) or *Bit-perfect USB* (Android 14+, where the phone
supports it), and the player shows whether the output really is bit-perfect.
Bluetooth and the phone's own outputs always go through Android. DSD is
converted to PCM (no DoP yet). Details in
[docs/DIRECT_OUTPUT_PLAN.md](docs/DIRECT_OUTPUT_PLAN.md); other limits are in
[docs/ROADMAP.md](docs/ROADMAP.md).

## Acknowledgements

[@esildooor-commits](https://github.com/esildooor-commits) — help with development,
testing on real devices, ideas and motivation.

## License

MIT — see [LICENSE](LICENSE). Third-party components keep their own licenses
([THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).
