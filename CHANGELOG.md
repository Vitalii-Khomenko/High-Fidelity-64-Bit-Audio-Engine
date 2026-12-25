# Changelog

## 0.23.1 — 2026-12-25

- **Quick switching** (found in a review with Gemini, each point checked in the code):
  - Leaving a podcast that is still connecting no longer blocks the player until the network answers.
  - *Play* pressed while an episode is opening no longer restarts it from the beginning.
  - After *Stop* from a headset or the car, radio connects again and an episode goes on where it was. Stop also ends its download.
  - A podcast no longer sounds on for a moment under the music track that is opening.
- **Podcast downloads:** cancelling frees the connection at once; cancelling or deleting and downloading again right away works; *Retry* continues a broken download; two downloads that finish together are both kept.
- **Oboe 1.11.2** (audio output library). Its new default lets Android spatialize sound; the player turns that off, so music stays as it was mixed.

## 0.23.0 — 2026-12-25

Internet radio and podcasts, modelled on [technolovers-radio](https://github.com/Vitalii-Khomenko/technolovers-radio).

- **Radio tab:** 32 independent stations in five categories, with favourites.
  - The current song's title shows in the player, the list, the notification and the lock screen.
  - The sound a station sends ahead (about 20 seconds with most) is kept in memory: a short network gap is not heard, and after a longer one the app reconnects by itself.
  - Next and previous walk through the list you started from.
- **Podcasts tab:** search (Apple's directory; only the search words are sent), subscriptions with a *New* mark, the latest episodes, a queue of its own and downloads for listening offline.
  - An episode plays while it downloads, and seeking works anywhere at once: the app fetches the part you jump to.
  - The position of every episode is kept; finished ones are marked as heard. −15 / +30 seconds in the player, the notification and on the lock screen. Podcasts have their own speed.
- **Three queues:** music, radio and podcasts each keep their own queue and place. *Back to music* in the player returns to the music queue.
- **Five tabs:** Player, Library, Radio, Podcasts, Sound. Settings open from the gear at the top. A tab stays as you left it: search text, open album or podcast, scroll position.
- **Android Auto** shows the stations and podcasts too.
- **MP3 sounds a little cleaner:** it is decoded to floating point instead of being rounded to 16 bits first.
- **Fixed:** a damaged old Monkey's Audio file could close the app (a table size in its header was not checked; found by fuzzing).

## 0.22.0 — 2026-12-18

Design review with Gemini; each point was checked against the code first.

- **Easier to hit:** every button, segment, slider and queue row is at least 48 dp tall. The queue's remove button grew from 40 to 48 dp.
- **Contrast** (WCAG AA): in the light theme, amber and cyan text went from 4.3:1 to 5.6:1. Outlines of anything you can tap (buttons, segments, text fields, the slider track) use a new border colour with at least 3:1 in both themes; the hairline before was 1.4:1. Format chips have no outline any more, so a frame means "tap me".
- **TalkBack:**
  - Section titles are headings, and segments are a radio group.
  - Shuffle and repeat say whether they are on; the seek bar reads "1:23 of 4:56".
  - The playing queue row says "Now playing", and the remove button says which track it removes. The speed button says "Speed".
  - Shuffle and repeat also show an underline when on, not only a colour.
- **Steadier numbers:** times and counts use tabular digits, so the running clock no longer jiggles. Labels are 12 sp (were 10.5–11).
- **Feedback:** buttons fill slightly while pressed and show a ring when focused from a keyboard. The slider thumb grows while it is dragged. A disabled play button no longer glows.
- **Fixes:**
  - After a seek, the slider no longer jumps back for a moment.
  - A drag that is still held when the track changes no longer seeks the new track.
  - Lyrics show "Loading" instead of "No lyrics" while they load.
  - The section header's accent bar is 2 dp, as designed (it was clipped to 1 dp).
  - No empty gap above the spectrum when nothing is loaded.
  - Previous and Next are disabled with an empty queue.
  - The speed shows once (on its button, amber when not 1.00×), and Books mode is violet.
- **Less work while playing:** a position tick redraws only the seek bar, lyrics and mini player instead of the whole player screen. The spectrum redraws its canvas 30 times a second without recomposing anything.

## 0.21.1 — 2026-12-18

- **CodeQL now reports every alert, vendored libraries included**, and each one is fixed or dismissed on GitHub with a reason. Before, alerts in vendored code were filtered out unseen. Reviewing them found two real defects, both fixed (`src/decoders/DR_LIBS_CHANGES.md`):
  - MP3: the length from a Xing header was multiplied in 32 bits, so a very long or corrupt file showed a wrong duration.
  - FLAC: a picture block could make dr_flac try to allocate up to 4 GiB before checking the size. The app never reaches this code, because it does not read FLAC pictures through dr_flac.

  The rest are false positives: float maths, sizes bounded by the player's own buffers, SIMD pointer steps, and encoder or cross-lap code a player never calls.

## 0.21.0 — 2026-12-18

- **Error log on the phone** (*Settings → About → Share error log*). The app writes to a local log:
  - crashes, with the stack trace;
  - what Android reports on the next start about an earlier process that died in native code (with the system's tombstone), froze (ANR, with the thread dump) or was killed for memory;
  - tracks that would not play, with the reason from the engine (for example "no decoder opened it (looks like MP4, 2252045 bytes)");
  - DLNA downloads that failed (HTTP status or the network error), and USB DACs the driver could not use (vendor and product id and the USB descriptors, so the case can be replayed in the host tests).

  Nothing is sent anywhere: *Share error log* hands the files to an app you pick. Over USB the files are in `Android/data/com.aiproject.musicplayer/files/logs`.
- Toolchain: Gradle 9.9, Android Gradle Plugin 9.5, Kotlin 2.5 (Room through KSP instead of kapt), Compose BOM 2026.12, compileSdk 37.1, current androidx libraries.
- Instrumented tests run on the phone again, all seven pass. The SAF scanner test had never worked: its fake document provider was not found (wrong class name, then a test APK without the Kotlin runtime) and returned fewer columns than the scanner asks for.

## 0.20.0 — 2026-12-17

- **Settings → Keep screen on**: while the app is open, the display stays on and the phone does not lock (lyrics, a car or desk stand, long tests).
- **Bit-perfect USB never actually switched on.** Android 14's `setPreferredMixerAttributes` needs the `MODIFY_AUDIO_SETTINGS` permission. The app did not declare it, so the call failed with a swallowed `SecurityException` and output stayed mixed. The permission is now declared.
- **Damaged files can no longer crash or freeze the player.** Fuzzing every file reader (libFuzzer with AddressSanitizer and UndefinedBehaviorSanitizer) found these, all fixed:
  - FLAC: seeking back in a damaged file read subframe samples that were never decoded (a NULL read, a crash), a seek target was computed from a negative or infinite estimate, and corrupt predictor coefficients overflowed (now defined, wrapping arithmetic).
  - TTA: corrupt rice parameters read past the end of libtta's tables (out-of-bounds read). Now the file is refused (`libtta/CHANGES`).
  - WAV / AIFF: a chunk claiming to be 2^64 bytes long was skipped in 2 GiB steps, billions of them, which froze the app while the file was opened. Seeking past the end of a file now fails at once.
- **No out-of-memory crash from huge side files.** Lyrics, covers, CUE sheets and imported EQ profiles are read only up to their limit instead of whole into memory first. The EQ import also moved off the main thread.
- **Playback service fixes from a code review with Gemini (each checked against the code; the queue crash is reproduced by a new test):**
  - Shuffle: removing the current track and then the one played before it left the play order pointing past its end. The next *Add* crashed the app.
  - DLNA: a download that failed before the first 512 KiB left the track loading forever. Skipping away and quickly back to a DLNA track failed with "download failed".
  - A seek made while a track was still opening (DLNA, slow storage) was lost.
  - Resuming after a phone call with the app in the background could be refused by Android 12+ (the service left the foreground during the call). It now stays in the foreground until the call ends, or until the user pauses.
  - Play from a headset or Bluetooth button with the app idle: the service no longer leaves the foreground before the button's command arrives.
  - Pressing play at the end of a track with *Repeat one* restarted it without audio focus or the foreground notification.
  - When the sleep timer ended, the volume came back for a moment before the pause had faded out.
  - A gapless switch noticed after the user had already picked another track moved the queue one track too far.
  - A next track invalidated while its gain was looked up could still be queued for gapless playback.
  - When focus was refused while switching tracks, the previous track kept playing.
  - Late callbacks after the service ended (DLNA commands, cancelled jobs, USB events) could post a notification that stayed after the app closed.
  - Mute codes from a remote control set the USB DAC volume to full.
  - A voice search ran again when the screen rotated. Files opened from other apps are read off the main thread. Tapping a track in a list with duplicates played the wrong one.
- **Bluetooth codec display and USB on older Android**: guarded calls that need Android 14, found by lint.
- **New signing keys.** The old keys are gone, so this version cannot update an installed earlier version: uninstall the old app once (your playlists and settings are lost with it), then install this one.
- Development: Linux only (Windows scripts removed). Fuzz targets and 95 regression inputs live in `tests/fuzz` and run with the native tests. GitHub Actions run the native tests (also under ThreadSanitizer), unit tests, lint and the debug build on every push. CodeQL scans Kotlin and C++, the parsers are fuzzed weekly, and Dependabot proposes dependency updates. Shared agent rules are in `AGENTS.md` (Claude Code and Gemini).

## 0.19.2 — 2026-10-10

- **Smooth volume with a USB DAC.** With direct or own-driver output the app's volume is the only one, and it was a linear gain: the top half of the slider covered 6 dB and the bottom tenth everything from −20 dB to silence, and the keys moved in 5 % linear steps. The volume is now a decibel scale (0 to −60 dB, then silence; equal travel, equal change in loudness), the keys move 2 dB, and the Sound screen shows the level in dB. Saved volumes are converted at the same loudness; the top stays exactly unity gain, so bit-perfect is unaffected.
- **No stutter while dragging.** A volume change used to publish the whole player state (media session over IPC), rewrite the settings file and update the system volume control on every slider step. Now only the engine and the screen update at once; the settings are saved when the slider rests, and the system control is updated only for changes that did not come from it.

## 0.19.1 — 2026-10-10

- **DLNA renderer: switching it off closed the app** (also when the app was closed with it on). Stopping interrupts the server's threads, and the SSDP announcement loop let the `InterruptedException` of its sleep escape, which ends the process on Android. The loop now ends quietly, and every server task is guarded so that no exception can leave a server thread. Found with a test that runs the renderer with discovery on (the earlier tests ran without it).

## 0.19.0 — 2026-10-10

- **Library → Folders**: every indexed folder with the files directly in it, in file-name order (natural: "2" before "10"), whatever their artists and albums — for mixes, compilations and podcast folders. Path shown under the name, search by name or path, play / shuffle / add.
- **Open with / Share**: audio files open in the player from a file manager or any app that shares them (one or several files); the player shows and plays them at once. Playlist files and unsupported types are refused with a message.
- **English only**: the Russian translation of the interface is removed (also library strings, via `resourceConfigurations`). Russian file names, tags (UTF-8 and Windows-1251), CUE sheets and Cyrillic search work as before.

## 0.18.0 — 2026-10-10

### Own USB driver (phase 2 of docs/DIRECT_OUTPUT_PLAN.md)

- **Settings → Signal path → Own USB driver**: the app drives a USB Audio Class 1 or 2 DAC itself, on any Android version and on phones without bit-perfect support: Android's audio is bypassed completely, the file's samples go to the DAC at the file's rate. Android asks once for access; other apps play through the phone's speaker meanwhile.
- Written from scratch over the kernel's usbfs (no libusb): descriptor parser, rates from the DAC's clock, packet scheduling that follows the DAC's own clock through its feedback endpoint (no drift), 16-bit, 24-bit and 24-in-32-bit formats, drain on pause, unplug detection.
- A rate the DAC lacks is converted in 64-bit to one it has. Volume is the engine's (64-bit, dither); the volume keys drive it. Unplugging the DAC pauses playback instead of carrying on through the speaker; switching the driver off hands the DAC back to Android.
- The indicator names it: `BIT-PERFECT 96 kHz / 24-bit · USB DRIVER`.
- Not yet: DoP (DSD is still converted to PCM), hardware volume, implicit feedback.
- Tests (`tests/native/usb_tests.cpp`) against a simulated DAC: UAC1 / UAC2 descriptors, rates, setup and release, a DAC clock 80 ppm off followed for 60 s with a 1.7-frame buffer swing (212 frames of drift without feedback), feedback in both formats and from a DAC that reports the wrong unit, bit-exact playback through the player with pause, conversion to a DAC rate, hand-back, unplug while playing.

### Fixes

- DLNA renderer: it could not be switched off reliably and could take the app down with it (work handed to a stopped server threw on a server thread; with the setting saved as on, again on every launch). Stopping is now safe from any thread, never on the main thread, and a start that is switched off half-way stops the server it started.

## 0.17.0 — 2026-10-10

- **64-bit conversion to the mixer's rate.** In shared mode (speaker, Bluetooth, and USB without bit-perfect) the stream now opens at the mixer's own rate (usually 48 kHz) and the engine converts files at other rates (44.1, 88.2, 96, 192 kHz, DSD) itself, so Android's mixer no longer resamples. Exact rational polyphase filter, Kaiser-windowed sinc in double precision: flat to 20 kHz (±0.001 dB), images and aliases at least 130 dB down, 2 ms delay, about 1–2 % of one core. Ratios that would need an impractically large filter fall back to Oboe's converter.
- The output line shows it (`Out 48 kHz float · 64-bit SRC · mixer`); the indicator for the shared path reads `MIXER 48 kHz`.
- Tests: level, residual (< −120 dB), passband, 96 → 48 kHz alias rejection, identical output for any callback size; a player run at 44.1 kHz into a 48 kHz device with pause / resume and exact position.

## 0.16.0 — 2026-10-10

### Bit-perfect USB output (phase 1 of docs/DIRECT_OUTPUT_PLAN.md)

- **Settings → Signal path → Bit-perfect USB** (Android 14+): with a USB DAC that offers bit-perfect formats, every track's stream opens at the file's own rate past Android's mixer (`setPreferredMixerAttributes` with `MIXER_BEHAVIOR_BIT_PERFECT`). The best format the DAC offers at that rate is used (32-bit, 24-bit, float, 16-bit). Rates the DAC does not offer, and phones that refuse, fall back to the mixer. Oboe's own conversions are disabled on this path, so a mismatch can never resample silently.
- **Integer output with dither**: the engine writes 16, 24 or 32-bit integers itself. Samples the format holds exactly pass unchanged (an untouched 16-bit file reaches a 24-bit DAC bit for bit; silence stays digital silence); only rounded samples get TPDF dither.
- **Honest indicator** on the player and in Settings: `BIT-PERFECT 96 kHz / 24-bit`, `DIRECT … · PROCESSED` (volume below 100 %, EQ, ReplayGain, crossfeed, speed, DSD, downmix, or the engine rounding samples, e.g. the limiter catching a peak), or `MIXED · SYSTEM MIXER` (`MIXER 48 kHz` from 0.17.0).
- On the direct path the system volume does nothing, so the volume keys drive the engine volume (remote volume on the media session). The output limiter only acts on real overs there (full scale instead of −0.1 dBFS).
- Plugging in or removing a DAC while playing, and switching the setting, reopen the stream without losing the position or queued audio.
- Native tests: bit-exact 16 → 24-bit output, exact −6 dB volume without dither, dither statistics, fallback, rate change across tracks, mode switch while playing. JVM tests for the format choice and the indicator rules.

## 0.15.0 — 2026-10-09

- **Lyrics**: a *Lyrics* panel on the player. Synced LRC (several time tags per line, `[offset:]`, word timings) follows the position and highlights the current line; plain lyrics scroll. Taken from `<name>.lrc` next to the file, else from the tags (`USLT`, `LYRICS`, `©lyr`); UTF-8 and Windows-1251 files.
- **Home-screen widget**: cover, title, artist and previous / play-pause / next, working with the app closed.
- Screenshots in the README show the current interface (covers, albums, parametric EQ).
- Roadmap rewritten for the current state.

## 0.14.0 — 2026-10-09

### DLNA

- **Streaming**: FLAC, WAV / AIFF, WavPack and TTA from a media server start playing after 512 KiB while the rest downloads. The engine waits for bytes that have not arrived; a pause or seek during a stall is handled without losing or repeating audio, and a broken download ends the track instead of hanging. One download per URL is shared by playback and the gapless pre-load; downloads that are no longer needed are cancelled.
- **Renderer** (Settings → *Play to this phone*): the phone appears on the Wi-Fi as a UPnP / DLNA MediaRenderer. Control points (BubbleUPnP, foobar2000, Windows "Cast to device", Kodi…) can send music to it, with gapless next track (`SetNextAVTransportURI`), play / pause / stop / seek / next / previous, volume and mute, and state events (GENA `LastChange`). Local network only, http(s) URLs only, off by default.

## 0.13.0 — 2026-10-09

### Sound

- **Parametric EQ** (up to 20 filters: peak, shelves, low / high pass) replaces the fixed five-band EQ in the engine; the five sliders remain as the *5 bands* mode. Headroom comes from the real peak of the response, so an EQ never clips.
- **AutoEQ**: search ~9000 measured headphones from the app and apply their correction, or import any AutoEQ / Equalizer APO `ParametricEQ.txt`.
- **Crossfeed** for headphones (bs2b, Chu Moy, Jan Meier presets), in double precision; mono passes at unity, *Off* is bit-exact.
- **True-peak limiter** (−1 dBTP, 4x oversampled detection, 1.5 ms look-ahead, 50 ms release) in the decode path: no inter-sample overs after gain and EQ, bit-exact below the ceiling, no samples added or lost (its latency is accounted for at gapless boundaries).
- **EBU R128 loudness**: files without ReplayGain tags are measured in the background (the current and next track, or the whole library on request) and normalised to −18 LUFS with their true peak, like tagged files. Album gain from the album's measured tracks.

### Engine

- Native tests for all of it (`tests/native/dsp_tests.cpp`, EBU Tech 3341 reference sine) and a player test that switches the limiter and crossfeed while playing and across a gapless boundary.
- Database version 7 (loudness measurements).

## 0.12.0 — 2026-10-09

### Library

- **Albums** (cover grid) and **Artists** pages built from the tags of the saved folders, with album and artist pages (play, shuffle, add) and **search** across albums, artists and tracks (Cyrillic case-insensitive). Folders, the device scan, DLNA and playlists moved to **Sources**.
- The index is incremental: unchanged files are not read again, removed files and folders disappear. It is built in the background on first start, after adding a folder and from *Update library*; progress is shown.
- Track lengths come from the file headers without decoding (FLAC, MP4, MP3 Xing/VBRI/CBR, Ogg, and a headers-only open for WAV, AIFF, DSD, WavPack, APE, TTA), so thousands of files index quickly.
- Albums group by album artist and album across folders, or per folder for compilations without an album artist.

### Covers

- Embedded pictures (FLAC, ID3, MP4, APE, Ogg) and folder pictures (`cover.jpg`, `folder.jpg`, `front.jpg`, …), scaled and cached once per picture.
- Shown in the player, the mini player, the library, on the **lock screen**, in the **notification** and in **Android Auto** (album grid; via a read-only content provider that only serves library tracks).

### Player and queue

- The player shows the cover, artist and album; queue rows show the artist.
- Queued tracks get their tags and lengths in the background (from the library or the file); in Books mode titles keep the file names.
- Android Auto: new **Albums** and **Artists** nodes; voice search also finds albums, artists and tracks of the library.

## 0.11.0 — 2026-10-09

### Formats

- New own decoders: **WavPack** (libwavpack 5.7), **Monkey's Audio / APE** (official SDK 13.27), **TTA** (libtta++ 2.3, as the separate LGPL library `libtta.so`), **Ogg Vorbis** (libvorbis 1.3.7) and **Ogg Opus** (libopus 1.5.2 + opusfile 0.12). Lossless formats decode bit-exact; all seeks are sample-exact (Opus: sample-aligned, the decoder converges within 100 ms).
- **AAC / HE-AAC (M4A, M4B, MP4, ADTS), ALAC** and anything else the phone decodes, through `MediaExtractor` + `MediaCodec`: float output where the codec offers it, encoder delay and padding trimmed (gapless AAC albums), HE-AAC / parametric stereo handled, sample-exact seeks.
- **CUE sheets**: a folder with `album.cue` + `album.flac` (or `.ape`, `.wv`, …) shows the sheet's tracks instead of the big file. Tracks of one file join without a gap; the pregap stays with the previous track. UTF-8, Windows-1251 and Windows-1252 sheets are detected; a sheet that says `.wav` finds the `.flac` next to it.
- Container detection skips an ID3v2 tag in front of any format and tells Ogg Opus / Vorbis / FLAC apart; multichannel Vorbis and Opus are reordered to the WAVE channel order.

### Tags

- One native tag reader for everything: Vorbis comments (FLAC, Ogg), ID3v2.2–2.4 (with unsynchronisation, data length indicators, UTF-16 BOM quirks), ID3v1, APEv2, MP4 `ilst` (incl. freeform items), WAV `LIST/INFO`, covers (FLAC `PICTURE`, `APIC`, `covr`, APE binary items, `METADATA_BLOCK_PICTURE`). Cyrillic text stored as "Latin-1" by Windows tools is shown correctly.
- ReplayGain now also from Opus R128 gains, APEv2 and MP4 tags.
- The media session (lock screen, car, Bluetooth) shows artist and album when known.

### App

- New queue order **Album** (album, disc, track number, then file name; CUE tracks in sheet order), the default for new installs. The sort button cycles A–Z → 1–9 → Album.
- Track durations for APE, WavPack, TTA and DSD come from the engine when Android's metadata reader does not know the format.
- Playlists keep artist, album and track numbers (database version 5, migrated in place).

### Docs

- New [docs/DIRECT_OUTPUT_PLAN.md](docs/DIRECT_OUTPUT_PLAN.md): where the audio goes today (the Android mixer, since the first version), and the plan for bit-perfect USB output.
- Engine, testing, third-party notices updated.

## 0.10.0 — 2026-10-09

### Android Auto

- `PlaybackService` is now a media browser service: Android Auto (and Android Automotive, Assistant, AVRCP browsing) shows **Queue**, **Playlists** and **Folders** (saved SAF folders with subfolders) and plays what is picked there.
- The session publishes the queue (up to 300 tracks around the current one), the active item, and supports play-from-media-id and voice search ("play … on HiFi Player"): queue titles, then playlist names, then folder names; an empty query resumes.
- Errors (a file that cannot be opened) are shown on the car screen.
- Only trusted hosts (Android Auto, Assistant, system UI, Bluetooth, the app itself) may read the library; any app can still control playback through the media session, as before.
- The exported service ignores everything except media-button intents (the unused internal stop action was removed).
- Voice search also works on the phone (`MEDIA_PLAY_FROM_SEARCH`).

## 0.9.2 — 2026-10-09

Fixes for the code audit of 0.9.1 (IDs from `AUDIT_CODE_2026-10-09.md`).

### Engine

- **A01** `play()` / `seekToMs()` no longer read the decoder owned by the decode thread (data race found by TSan); an atomic "loaded" flag is used instead.
- **A02** A pause that lands while a block is being decoded keeps the processed block and writes it on resume — no 21 ms gap.
- **A03** A next track shorter than the look-ahead: the previous decoder is kept until its boundary is heard, and only one look-ahead switch happens at a time, so seeks and `clearNext()` still apply to the audible track.
- **A04** For a format-change transition the next track is taken only after the output drained; clearing it during the drain now cancels the transition.
- **A05** Pre-loads: the JNI generation check and publishing the decoder happen under one lock with `clearNext()` / `load()`; the service invalidates an in-flight pre-load (not only a finished one) and verifies the track by URI.
- **A07** Format and spectrum queries no longer wait for a stream being opened (lock-free "configured" flag).
- **A08** NaN/Inf samples (e.g. a damaged float WAV) become silence before the DSP, with a final guard in the output callback; finite over-full-scale samples are kept.

### App

- **A06** Foreground promotion before requesting audio focus (Android 15+ refuses focus to background services); a started command keeps the service foreground until it is handled.
- **A09** DLNA picks the first resource the engine can decode (by extension, else by the `protocolInfo` MIME); items with only unsupported resources are skipped.
- **A10** DLNA responses are size-limited (1 MiB description, 8 MiB per Browse page, 100 pages).
- **A11** DLNA cache: hit checked before pruning, room made before and after a download, the playing file is never pruned, only really deleted files are counted.
- **A12** Selecting a track without playing ends playback cleanly (focus, foreground, state).
- **A13** Folders with a session-only SAF grant are usable until restart and the user is told so.
- Concurrent library scans keep the progress indicator until the last one finishes; playlist database errors show a message instead of failing silently.

## 0.9.1 — 2026-10-09

### Fixed

- **Adding a folder added nothing.** The system folder picker stops the activity, which unbound the playback service and tore down the screen waiting for the picker's result. The service now stays bound for the activity's lifetime, and folder / device scans run in the service, so switching tabs during a scan no longer loses it.
- **Engine instances are per service.** A destroyed service could release the native player a new service had just started using (JNI now addresses instances by id).
- **Device reconnect** counts as recovered only when the new stream actually started; if the device stays unavailable the player reports an error instead of silently "playing".
- **Gapless look-ahead.** While the end of a track is still audible and the decoder already runs on the next one, a seek applies to the audible track and clearing the next track undoes the switch.
- **Failed track open** silences the previous track and releases audio focus instead of leaving it playing behind a paused UI.
- **Ducking** is reset when focus is granted again, so playback can no longer stay at a quarter of the volume.
- **Bookmarks from 0.8.x** (stored by hash) are migrated on first read.

## 0.9.0 — 2026-10-09

A rewrite of the playback core and the app around it.

### Engine

- **Output stage moved into the Oboe callback**: volume (30 ms linear ramp), pause/resume fades and a −0.1 dBFS peak limiter act after the buffer and are heard immediately.
- **Pause/resume is sample-exact**: consumption stops at a frame and the stream is paused; resume continues with the next sample, no decoder seek. The stream powers down while paused.
- **Buffering by time** (300 ms target, 750 ms ring) instead of a fixed 8192 frames, which was only 46 ms for DSD output.
- **Position model by segments** of consumed output frames: position, duration and the "track changed" event follow what is heard, also across gapless switches and speed changes.
- **Format-change transitions**: a next track with another rate or channel count plays after the queue drains and the stream reopens, instead of stopping.
- **New DSD decimator**: two-stage linear-phase FIR to 88.2/96 kHz (110 dB alias rejection, flat to 24 kHz, unity gain) replacing a 16-sample box filter; sample-exact seeking; DSD64–DSD512.
- **Sonic converted to float**: time-stretching no longer quantises to 16 bit or clips above full scale (−66 dBFS tone: SNR 149.5 dB instead of 31 dB). EQ and ReplayGain now run before the stretcher so gain changes land on the right sample at gapless boundaries.
- **MP3 seek table** built in the same pass that counts frames: seeking in long audiobooks is instant instead of decoding from the start; encoder delay handled.
- **ReplayGain tag reader**: FLAC Vorbis comments, ID3v2 TXXX (Latin-1/UTF-16/UTF-8) in MP3, WAV, AIFF and DSF, track/album/off, peak protection. MP3 ReplayGain was never found before.
- **Robust output**: usage media / content music, normal-power mode, Oboe format/channel/rate conversion allowed, stereo fold-down when a multichannel layout is refused, reconnect keeps the format and queued audio.
- **Non-blocking queries**: position/duration/format never wait for decoding or seeking (previously a long MP3 seek could freeze the UI).
- **Spectrum from the output**: shows what is being heard.
- Decoders read through a private `pread` file source; no shared file offsets. AIFF and 64-bit float WAV read natively.
- Removed dead code: ALSA/USB endpoint stubs, dither processor, unused helpers.
- Tests rewritten: DSD quality measured with a sigma-delta modulator, ReplayGain fixtures, Sonic resolution, 14 player scenarios on a simulated Oboe stream; ASan, UBSan and ThreadSanitizer clean.

### App

- **Playback owned by the service**: queue, shuffle/repeat, gapless pre-load, auto-advance, focus, notification and media session work without the UI; the activity only renders state.
- New queue model: shuffle as a permutation (next/previous/pre-load always agree), stable while adding, removing and sorting.
- Library: SAF folders with a browser, device scan limited to playable formats, DLNA with folder navigation and paging, saved playlists.
- Sound: volume, speed presets and profile, 5-band EQ with automatic preamp, ReplayGain mode. Settings: theme, Music/Books mode, sleep timer, signal path.
- Broken files are skipped during continuous playback (up to five in a row).
- Speed, volume, ReplayGain and repeat are remembered; data from 0.8.x installs is kept.

### Design

- New UI in the airwitech.com style: ink/paper palette with violet, amber and cyan, Sora and Source Sans 3 (Latin + Cyrillic), square shapes, hairline rules, glowing pixel accents, pixel transport icons, dark and light themes. New launcher and notification icons.
- English and Russian translations.

### Documentation

- New README (English and Russian), architecture, engine, building, testing and roadmap documents, third-party notices.

## 0.8.7 — 2026-10-08

Audit release: DSF header and seek fixes, DFF channel interleaving, EOF draining, reconnect thread safety, JNI generation guards, Android 7/8 compatibility fixes, NDK 28 and Oboe 1.9.3 for 16 KiB pages.
