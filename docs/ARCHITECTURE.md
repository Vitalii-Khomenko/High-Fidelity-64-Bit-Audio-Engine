# Architecture

```
┌──────────────────────────── app (Kotlin) ─────────────────────────────┐
│ MainActivity ── binds ──► PlaybackService ◄── MediaSession / buttons  │
│   └ Compose UI (ui/)         │  owns the queue, focus, notification   │
│      observes StateFlow      │  persists state (PlayerStore)          │
│      sends PlayerCommands    ▼                                        │
│                         AudioEngine (JNI wrapper)                     │
└──────────────────────────────┬────────────────────────────────────────┘
                               │ JNI (libaudioengine.so)
┌──────────────────────────────▼────────────────────────────────────────┐
│ AudioPlayer ── decode thread ──► RingBuffer ──► OboeOutput ──► device │
│ decoders · EQ · ReplayGain · time-stretch · DSD decimator · spectrum  │
└───────────────────────────────────────────────────────────────────────┘
```

The engine is described in [AUDIO_ENGINE.md](AUDIO_ENGINE.md). This page covers
the Android app.

## Packages

| Package | Contents |
|---|---|
| `com.aiproject.musicplayer` | `MainActivity`, `AudioEngine` (JNI names depend on this location) |
| `…playback` | `PlaybackService`, `PlaybackQueue`, `PlayerStore`, `AudioFocusPolicy`, models (`Track`, modes), `FormatText`, `OutputDevice` |
| `…library` | SAF folder scanning and browsing (CUE sheets expanded into tracks, `CueSheet.kt`), MediaStore scan, DLNA discovery / protocol / download cache, sorting, supported formats |
| `…playback` (`PlayableUri`) | A CUE track's URI is the audio file's URI plus `#hifi-cue=<startUs>-<endUs>`; `AudioEngine` splits it and passes the range to the engine |
| `…radio` | Station list, favourites, `RadioStream` (connection, reconnect, ICY titles) |
| `…podcast` | Directory search (`PodcastApi`), subscriptions and progress (`PodcastStore`), playing while downloading (`EpisodeCache`), offline files (`EpisodeDownloads`, `PodcastDownloadService`) |
| `…net` | `Http`: redirects across http/https, bounded reads |
| `…db` | Room database: saved playlists and the library index (`LibraryEntities.kt`) |
| `…ui` | Compose screens (Player, Library, Radio, Podcasts, Sound, Settings), theme and components |
| `…diag` | `ErrorLog`: crashes, earlier process deaths from `ApplicationExitInfo` (native crash tombstones, ANR traces), failed tracks with the engine's reason (`AudioEngine.lastLoadError()`), DLNA and USB failures. Files in `Android/data/<package>/files/logs` (two rotated 256 KiB logs, at most six traces); shared only through *Settings → Share error log* (a `FileProvider` limited to that folder) |

## Playback service

`PlaybackService` is the single owner of playback. The activity only binds to
it, renders `state` / `position` and calls `PlayerCommands`.

- **Queue** — `PlaybackQueue` (pure Kotlin) holds the tracks, the current index
  and the play order. Shuffle is a permutation walked by a cursor, so *next*,
  *previous* and the gapless pre-load always agree. Repeat-one repeats only on
  automatic advance; a user *next* still moves on.
- **Sources** — music, radio and podcasts each have their own `PlaybackQueue`,
  saved separately; `activate(Source)` switches between them. Commands act on the
  active one. Radio has no position or seeking; podcasts use their own speed.
- **Threads** — queue and state change on the main thread; engine transport
  calls run in order on one `engine-control` thread. Queries go to the engine
  directly (they never block).
- **Monitor** — every 200 ms while playing (750 ms otherwise) the service reads
  the engine state and position, handles `Ended` (advance, repeat, end of
  queue), gapless switches and errors (skips up to five broken files during
  continuous playback), pre-loads the next track 20 s before the end, and saves
  the resume point every 5 s.
- **Library import** — folder and device scans run in the service scope, so
  they finish even if the user leaves the screen; results arrive as messages.
- **Binding** — `MainActivity` binds in `onCreate` and unbinds in `onDestroy`.
  System pickers stop the activity; unbinding there used to drop the UI that
  was waiting for the picker result.
- **Loading** — DLNA URLs are downloaded to the cache first
  (`DlnaPlaybackCache`); everything else opens through the content resolver and
  the descriptor is handed to native code.
- **Pre-load cancellation** — cancelling the coroutine cannot stop a JNI
  open in progress, so invalidation always calls `clearNext()` (the native
  generation discards a late result) and a finished pre-load is accepted only
  if its URI is still the next track.
- **Foreground before focus** — the service promotes itself before requesting
  audio focus; Android 15+ grants focus only to foreground apps and services.
- **Audio focus** — `AudioFocusPolicy` (pure Kotlin): transient loss pauses and
  resumes on gain, permanent loss pauses for good, duck lowers the volume. A
  user action cancels any pending resume. Unplugging headphones pauses.
- **Foreground** — the service starts itself and goes to the foreground when
  playback starts; on pause it detaches the notification and stays for ten
  minutes so the notification can resume; on stop it removes the notification.
- **Sleep timer** — lives in the service (monotonic clock), fades the volume over
  the last 30 seconds and pauses.

## Android Auto

`PlaybackService` extends `MediaBrowserServiceCompat`. Android Auto binds with
the `MediaBrowserService` action and receives the browser binder; the app's own
activity binds without an action and receives `LocalBinder`.

| Node | Children |
|---|---|
| root | Queue, Albums, Artists, Radio, Podcasts, Playlists, Folders |
| Radio | the stations |
| Podcasts | the podcast queue and downloaded episodes |
| Queue | tracks of the queue (window of 300 around the current one) |
| Playlists → playlist | saved playlists → their tracks |
| Folders → folder | saved SAF folders → subfolders and tracks of that level |

Media IDs (`playback/MediaIds.kt`) carry everything needed to play an item
(queue index + URI, playlist id + index, tree URI + document id + index), Base64
encoded. Picking a playlist or folder track replaces the queue with that list
and starts at the item. Voice search matches queue titles, then playlists, then
folders. `onGetRoot()` only gives the library to trusted hosts; everyone else
gets an empty root but can still use the media session.

Testing without a car: install the Desktop Head Unit from the SDK manager
(`extras;google;auto`), enable developer mode and "Unknown sources" in Android
Auto, then follow docs/TESTING.md.

## Library index and covers

`LibraryIndex` walks every saved folder (`SafTreeScanner.walk`), reads the
tags of each file natively (`NativeTags`: title, artist, album, album artist,
numbers, year, genre, embedded-cover flag) and its length from the headers
(`DurationProbe.h`, no decoding), and stores one row per file or CUE track in
`library_tracks`. Files whose size and modification time did not change are
not read again; rows of deleted files and removed folders are dropped. It runs
in the service scope: on the first start with folders but an empty index,
after a folder is added, and from *Update library*.

Albums group by album artist + album across folders, or by folder + album
when there is no album artist (compilations stay together). Search uses a
lower-cased text column because SQLite `LIKE` folds only ASCII case.

`CoverArt` returns the embedded picture of a file, else the folder picture
(`cover`, `folder`, `front`, `album`, `albumart` jpg/png/webp, or the only
picture in the folder), scaled to 600 px, cached once per picture under
`cacheDir/covers` (150 MB budget, least recently used dropped) and in memory
per size. `CoverProvider` serves them to Android Auto; it only answers for
library tracks and the track being played.

`LoudnessAnalyzer` measures files without ReplayGain tags (EBU R128, native)
on a single low-priority thread: the current and the next track while
playing, or the whole library on request. Results live in the `loudness`
table; a file found to carry tags is marked so it is never decoded for this.
Before a load or pre-load the service looks up the measured track and album
values and passes them to the engine, which uses them only when the file has
no tags.

`TrackProbe` completes queued tracks that lack tags or a length (from the
index, else from the file) in the background; in *Books* mode titles keep the
file names.

## DLNA

**Client.** `DlnaDiscovery` finds media servers (SSDP) and browses them
(ContentDirectory, paged, size-limited). `DlnaPlaybackCache` downloads tracks
into the cache; one download per URL is shared by playback and the gapless
pre-load, and downloads that are neither the current nor the next track are
cancelled. For FLAC, WAV / AIFF, WavPack and TTA with a known length the
download registers a native stream (`NativeStreams`) and playback starts after
512 KiB; the engine waits for later bytes (see AUDIO_ENGINE.md).

**Renderer** (`dlna/`, optional, off by default). `RendererServer` serves a
UPnP MediaRenderer:1 on the Wi-Fi address: device and service descriptions,
SOAP control (`RendererControl`: AVTransport incl. `SetNextAVTransportURI`,
RenderingControl volume / mute, ConnectionManager protocol info), GENA
subscriptions with `LastChange` events, and SSDP answers and announcements.
Only clients on the local network are served and only http(s) URLs are
accepted. The service implements the host: a new URI replaces the queue, a
next URI becomes the queue's next track (gapless), *Stop* stops without
shutting the service down, volume is the engine volume. It runs while the
service exists (app open or playing).

## Radio

`RadioStream` runs one station: it connects (following redirects), removes the
ICY metadata (`IcyDemuxer`) and pushes the audio into a native `LiveBuffer`
(1 MiB; how much is in it depends on how far ahead the station sends, about 20 s with SomaFM). When the connection drops it reconnects with growing
pauses, for up to ten minutes, while the buffer plays on; stations with several
addresses try the next one, and the last address that worked is tried first the
next time. Skipping quickly through the list connects only to the last station.
After a pause radio continues live, not where it stopped.

## Podcasts

`PodcastApi` queries the iTunes Search API (search words or a show id, no
account, no personal data). `EpisodeCache` keeps the episode being played as a
sparse file: a loader fetches with HTTP `Range` from where the decoder waits
(`NativeStreams.wanted`), so a seek jumps the download to the new place, and
gaps are filled afterwards. If a server ignores ranges, or a format needs the
whole file, it is downloaded in order. `EpisodeDownloads` stores files to keep
in the app's private storage; `PodcastDownloadService` (`dataSync`) keeps the
download alive in the background. While radio or a streamed episode plays, the
service holds a CPU and a Wi-Fi lock (`NetworkLocks`).

## Lyrics and widget

`LyricsLoader` looks for `<name>.lrc` (or `.txt`) next to the file in
path-style document trees, then for lyrics in the tags (`USLT`, `LYRICS`,
`©lyr`); `LrcParser` turns LRC into timed lines (several time tags per line,
`[offset:]`, word timings removed) or keeps plain text. The player shows them
in a panel that follows the position.

`PlayerWidget` (home screen) shows the cover, title and artist with previous /
play-pause / next. The buttons are media-button intents, so they work with the
app closed; the service pushes a new state only when something visible changed.

## Persistence

| Where | What |
|---|---|
| `player_state` preferences | queue (JSON), index, shuffle order, resume point, settings (incl. EQ mode and profile, crossfeed, limiter, auto-measure), per-file bookmarks (`pos_uri_<uri>`), saved SAF folders |
| `audiobook_progress` preferences | finished files (Books mode) |
| `radio`, `podcasts`, `podcast_progress` preferences | favourite stations and last working addresses; subscriptions, downloaded episodes, positions, heard marks |
| `ui` preferences | theme, whether permissions were requested |
| Room `musicplayer_database` | saved playlists and their tracks, the library index, loudness measurements (schema 7; migrations 3→4, 4→5 album fields, 5→6 library, 6→7 loudness) |
| `filesDir/podcasts` | downloaded episodes; `cacheDir/podcasts`: the episode being streamed |
| `cacheDir/covers` | scaled cover pictures (can be cleared by the system) |

Keys are compatible with 0.8.x installs, so an update keeps the queue, folders,
bookmarks and EQ.

## UI

Five tabs — Player, Library, Radio, Podcasts, Sound — with a mini player on the
non-player tabs; Settings opens from the gear in the header. The look follows airwitech.com: tokens in
`ui/theme/Theme.kt` (ink, paper, violet / amber / cyan, hairlines, glow
strength per theme), Sora for display text and labels, Source Sans 3 for body
text (Latin + Cyrillic subset), square shapes, pixel glyph icons
(`ui/components/PixelIcons.kt`) and section headers with a glowing tone bar.
`AppContent` renders the whole UI from plain state (the playback position as
a lambda, so a tick recomposes only what shows it).

Rules the components keep (`ui/components/Components.kt`): touch targets of at
least 48 dp; `line` for passive hairlines, `border` (at least 3:1 against the
background) for anything tappable, no outline on information-only chips; text
colours at least 4.5:1 in both themes; toggles state their state for TalkBack
and do not rely on colour alone; numbers in `Aw.mono` use tabular digits.
