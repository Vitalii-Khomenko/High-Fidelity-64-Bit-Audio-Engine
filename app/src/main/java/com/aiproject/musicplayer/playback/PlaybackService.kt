package com.aiproject.musicplayer.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.os.Process
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.MediaBrowserServiceCompat
import androidx.media.VolumeProviderCompat
import androidx.media.session.MediaButtonReceiver
import com.aiproject.musicplayer.diag.ErrorLog
import com.aiproject.musicplayer.AudioEngine
import com.aiproject.musicplayer.MainActivity
import com.aiproject.musicplayer.PlayerWidget
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.dlna.RendererHost
import com.aiproject.musicplayer.dlna.RendererProtocol
import com.aiproject.musicplayer.dlna.RendererServer
import com.aiproject.musicplayer.dlna.RendererStatus
import com.aiproject.musicplayer.dlna.TransportState
import com.aiproject.musicplayer.library.CoverArt
import com.aiproject.musicplayer.library.CoverProvider
import com.aiproject.musicplayer.library.DlnaPlaybackCache
import com.aiproject.musicplayer.library.LibraryFolders
import com.aiproject.musicplayer.library.LibraryIndex
import com.aiproject.musicplayer.library.MediaStoreScanner
import com.aiproject.musicplayer.library.Playable
import com.aiproject.musicplayer.library.PlaylistOrdering
import com.aiproject.musicplayer.library.RemoteArt
import com.aiproject.musicplayer.library.SafTreeScanner
import com.aiproject.musicplayer.podcast.EpisodeCache
import com.aiproject.musicplayer.podcast.EpisodeUri
import com.aiproject.musicplayer.podcast.PodcastStore
import com.aiproject.musicplayer.podcast.Progress
import com.aiproject.musicplayer.radio.RadioStation
import com.aiproject.musicplayer.radio.RadioStations
import com.aiproject.musicplayer.radio.RadioStore
import com.aiproject.musicplayer.radio.RadioStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Owns playback: the native engine, the queue, audio focus, the media session
 * and the notification. The UI binds to it and observes [state]/[position];
 * notification buttons, headset keys and Bluetooth controls work the same way
 * whether or not the UI exists.
 *
 * All queue/state mutation happens on the main thread. Engine transport calls
 * run in order on a single background thread ([engineDispatcher]).
 */
class PlaybackService : MediaBrowserServiceCompat(), PlayerCommands {

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engineExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "engine-control") }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()
    // Loudness analysis decodes whole files: one at a time, at low priority.
    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "loudness")
    }
    private val analysisDispatcher = analysisExecutor.asCoroutineDispatcher()

    private lateinit var engine: AudioEngine
    private lateinit var store: PlayerStore
    private lateinit var session: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var browseTree: BrowseTree
    private lateinit var library: LibraryIndex
    private var libraryJob: Job? = null
    private var libraryProgress: LibraryIndex.Progress? = null
    private var enrichJob: Job? = null
    private val probed = HashSet<String>()          // queue tracks already completed (or tried)
    private lateinit var loudness: LoudnessAnalyzer
    private var analysisJob: Job? = null            // upcoming queue tracks
    private var libraryAnalysisJob: Job? = null
    private var analysisProgress: Pair<Int, Int>? = null
    // DLNA renderer
    private var renderer: RendererServer? = null
    private val main = Handler(Looper.getMainLooper())

    /** Set first thing in onDestroy: late callbacks (coroutine finally blocks, DLNA commands, device events) then do nothing. */
    private var destroyed = false
    @Volatile private var rendererStatus = RendererStatus(TransportState.NO_MEDIA, "", "", "", "", 0, 0, 100, false)
    private var rendererUri = ""                    // last URI a control point set, with its DIDL metadata
    private var rendererMetadata = ""
    private var rendererNext: Pair<String, String>? = null
    private var rendererStopped = false
    private var muted = false
    private var art: Bitmap? = null                 // cover of the current track
    private var artUri: String? = null
    private var artJob: Job? = null
    private var publishedQueue: List<Track>? = null     // what the session queue currently shows
    private var publishedWindow = 0 to 0
    private var lastError: String? = null               // shown by Android Auto until the next start
    // One queue per source: radio and podcasts leave the music queue as it was.
    private val queues = Source.entries.associateWith { PlaybackQueue() }
    private val music = queues.getValue(Source.MUSIC)
    private val episodes = queues.getValue(Source.PODCAST)
    private var source = Source.MUSIC
    private val queue: PlaybackQueue get() = queues.getValue(source)   // the one being played
    private lateinit var podcastStore: PodcastStore
    private lateinit var locks: NetworkLocks
    // Radio
    private var radio: RadioStream? = null
    private var radioTitleJob: Job? = null
    private var radioStartedAt = 0L
    private var streamTitle = ""
    private var buffering = false
    private var movedAt = 0L                        // when the position last changed
    private val focusPolicy = AudioFocusPolicy()
    private var focusRequest: AudioFocusRequest? = null

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()
    private val _position = MutableStateFlow(PlaybackPosition())
    val position: StateFlow<PlaybackPosition> = _position.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Short user-facing notices (track could not be opened, ...). */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var settings = PlayerSettings()
    private var playedUris: Set<String> = emptySet()

    // Playback bookkeeping (main thread).
    private var wantPlaying = false
    private var loadedUri: String? = null        // track currently loaded in the engine
    private var pendingStartMs = 0L              // where the next load starts
    private var preloadedUri: String? = null     // queued in the engine for gapless
    private var preloadTargetUri: String? = null // being opened by preloadJob
    // Last queued track, kept after invalidation: if the engine had already
    // switched to it audibly, the gapless event still names the right track.
    private var lastPreloadedUri: String? = null
    private var loadJob: Job? = null
    private var preloadJob: Job? = null
    private var monitorJob: Job? = null
    private var idleStopJob: Job? = null
    private var sleepJob: Job? = null
    private var sleepDeadline = 0L
    private var sleepFactor = 1.0
    private var duckFactor = 1.0

    // Bit-perfect USB output (Android 14+); null on older versions.
    private var bitPerfect: BitPerfectOutput? = null
    // The own USB driver (phase 2), any Android version.
    private lateinit var usbDriver: UsbDacDriver
    private var bitPerfectAvailable = false
    private var signalPath: SignalPath? = null
    private var lastProcessedCount = 0
    private var processedAt = Long.MIN_VALUE / 2
    // While the output is direct the system volume does nothing: the keys drive the engine volume.
    private var remoteVolume: VolumeProviderCompat? = null
    private var volumeSaveJob: Job? = null
    private val usbCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = onUsbChanged(added)
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = onUsbChanged(removed)
    }
    private var consecutiveFailures = 0
    private var pendingTransport = 0             // engine calls queued but not yet run
    private var isForeground = false
    private var lastBookmarkSave = 0L
    private var importing: String? = null
    private var activeImports = 0

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && wantPlaying) pause()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (focusPolicy.onFocusChange(change, wantPlaying)) {
            AudioFocusPolicy.Action.PAUSE -> pauseInternal(keepFocus = true)
            AudioFocusPolicy.Action.PAUSE_AND_FORGET -> pauseInternal(keepFocus = false)
            AudioFocusPolicy.Action.DUCK -> { duckFactor = AudioFocusPolicy.DUCK_FACTOR; applyVolume() }
            AudioFocusPolicy.Action.UNDUCK -> { duckFactor = 1.0; applyVolume() }
            AudioFocusPolicy.Action.RESUME -> { duckFactor = 1.0; applyVolume(); play() }
            AudioFocusPolicy.Action.NONE -> Unit
        }
        // Paused by a transient loss that will no longer resume (lost for good, or the user paused).
        if (!focusPolicy.resumeOnGain) dropForegroundIfIdle()
    }

    /** Leaves the foreground kept for an expected resume once nothing plays or loads. */
    private fun dropForegroundIfIdle() {
        if (!wantPlaying && loadJob?.isActive != true && isForeground) leaveForeground(removeNotification = false)
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        store = PlayerStore(this)
        podcastStore = PodcastStore.get(this)
        locks = NetworkLocks(this)
        engine = AudioEngine()
        createNotificationChannel()
        setupSession()
        sessionToken = session.sessionToken   // lets Android Auto and other browsers connect
        browseTree = BrowseTree(this)
        library = LibraryIndex(this)
        loudness = LoudnessAnalyzer(this)
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        restoreState()
        setupBitPerfect()
        usbDriver = UsbDacDriver(this, engine, engineExecutor, onState = { publish() }, onLost = {
            // Like ACTION_AUDIO_BECOMING_NOISY: never carry on through the phone's speaker.
            if (wantPlaying) pause()
        })
        if (settings.ownUsbDriver) usbDriver.enable()
        startMonitor()
        if (settings.renderer) startRenderer()
        // First start after an update (or a cleared index): build the library in the background.
        scope.launch {
            val empty = runCatching { library.count().first() == 0 }.getOrDefault(false)
            if (empty && LibraryFolders.load(this@PlaybackService).isNotEmpty()) updateLibrary()
        }
    }

    /** Media browsers (Android Auto) get the browser binder; our own UI gets [LocalBinder]. */
    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    // ── Media browser (Android Auto) ────────────────────────────────────────

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot =
        if (isTrustedBrowser(clientPackageName, clientUid)) {
            BrowserRoot(MediaId.Root.encode(), BrowseTree.rootExtras())
        } else {
            // Others may still control playback through the session, but not read the library.
            BrowserRoot(MediaId.Empty.encode(), null)
        }

    private fun isTrustedBrowser(packageName: String, uid: Int): Boolean =
        uid == Process.myUid() || uid == Process.SYSTEM_UID || packageName in TRUSTED_BROWSERS

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaItem>>) {
        when (val id = MediaId.parse(parentId)) {
            MediaId.Root -> result.sendResult(browseTree.rootChildren().toMutableList())
            MediaId.Queue -> result.sendResult(browseTree.queueChildren(queue.tracks, queue.currentIndex).toMutableList())
            MediaId.Radio -> result.sendResult(browseTree.radioChildren().toMutableList())
            MediaId.Podcasts -> result.sendResult(browseTree.podcastChildren(episodes.tracks).toMutableList())
            MediaId.Playlists, MediaId.Folders, is MediaId.Playlist, is MediaId.Folder,
            MediaId.Albums, MediaId.Artists, is MediaId.Album, is MediaId.Artist -> {
                result.detach()
                scope.launch {
                    val items = try {
                        withContext(Dispatchers.IO) {
                            when (id) {
                                MediaId.Playlists -> browseTree.playlistsChildren()
                                MediaId.Folders -> browseTree.foldersChildren()
                                is MediaId.Playlist -> browseTree.playlistChildren(id.id)
                                is MediaId.Folder -> browseTree.folderChildren(contentResolver, id)
                                MediaId.Albums -> browseTree.albumsChildren()
                                MediaId.Artists -> browseTree.artistsChildren()
                                is MediaId.Album -> browseTree.albumChildren(id.key)
                                is MediaId.Artist -> browseTree.artistChildren(id.key)
                                else -> emptyList()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    result.sendResult(items.toMutableList())
                }
            }
            else -> result.sendResult(mutableListOf())
        }
    }

    override fun onSearch(query: String, extras: Bundle?, result: Result<MutableList<MediaItem>>) {
        val q = MediaSearch.normalize(query)
        val items = queue.tracks.withIndex()
            .filter { (_, t) -> q.isNotEmpty() && MediaSearch.normalize(t.title).contains(q) }
            .take(50)
            .map { (i, t) -> MediaItem(browseTree.description(MediaId.QueueTrack(i, t.uri), t), MediaItem.FLAG_PLAYABLE) }
        result.sendResult(items.toMutableList())
    }

    /** Plays a browse-tree item chosen in the car. */
    private fun playMediaId(mediaId: String?) {
        when (val id = MediaId.parse(mediaId)) {
            is MediaId.QueueTrack -> {
                val index = if (queue.tracks.getOrNull(id.index)?.uri == id.uri) id.index
                else queue.tracks.indexOfFirst { it.uri == id.uri }
                if (index >= 0) playIndex(index)
            }
            is MediaId.Playlist -> playPlaylist(id.id, 0)
            is MediaId.PlaylistTrack -> playPlaylist(id.playlistId, id.index)
            is MediaId.Folder -> importFolder(id.treeUri, id.documentId, id.label, play = true)
            is MediaId.FolderTrack -> scope.launch {
                val tracks = runCatching {
                    withContext(Dispatchers.IO) { browseTree.folderTracks(contentResolver, id.treeUri, id.documentId, id.label) }
                }.getOrDefault(emptyList())
                if (id.index in tracks.indices) setQueue(tracks, id.index, true) else reportError(id.label)
            }
            is MediaId.Album -> playLibrary { browseTree.albumTracks(id.key) }
            is MediaId.AlbumTrack -> playLibrary(id.index) { browseTree.albumTracks(id.key) }
            is MediaId.Artist -> playLibrary { browseTree.artistTracks(id.key) }
            MediaId.Queue -> play()
            is MediaId.Station -> playStation(id.id)
            is MediaId.Episode -> playEpisode(browseTree.podcastTracks(episodes.tracks).firstOrNull { it.uri == id.uri } ?: return)
            else -> Unit
        }
    }

    /** A station by id, with all stations as the list next / previous walk. */
    private fun playStation(id: String) {
        val stations = browseTree.radioStations()
        val index = stations.indexOfFirst { it.id == id }
        if (index >= 0) playRadio(stations, index)
    }

    private fun playLibrary(index: Int = 0, load: suspend () -> List<Track>) {
        scope.launch {
            val tracks = runCatching { withContext(Dispatchers.IO) { load() } }.getOrDefault(emptyList())
            if (index in tracks.indices) setQueue(tracks, index, true)
        }
    }

    private fun playPlaylist(playlistId: Int, index: Int) {
        scope.launch {
            val (tracks, shuffle) = runCatching {
                withContext(Dispatchers.IO) { browseTree.playlistTracks(playlistId) to browseTree.playlistShuffle(playlistId) }
            }.getOrDefault(emptyList<Track>() to false)
            if (index !in tracks.indices) return@launch
            setQueue(tracks, index, true)
            if (shuffle != queue.shuffle) setShuffle(shuffle)
        }
    }

    /** Voice: "play <query> on HiFi Player". An empty query resumes playback. */
    fun playFromSearch(query: String?) {
        if (query.isNullOrBlank()) {
            play()
            return
        }
        val inQueue = MediaSearch.bestMatch(query, queue.tracks.map { it.title })
        if (inQueue >= 0) {
            playIndex(inQueue)
            return
        }
        val stations = RadioStations.all
        val named = MediaSearch.normalize(query)
        stations.firstOrNull { MediaSearch.normalize(it.name) == named }?.let {
            playStation(it.id)
            return
        }
        scope.launch {
            val playlist = runCatching { withContext(Dispatchers.IO) { browseTree.playlistByName(query) } }.getOrNull()
            if (playlist != null) {
                playPlaylist(playlist.first, 0)
                return@launch
            }
            val fromLibrary = runCatching { withContext(Dispatchers.IO) { browseTree.searchLibrary(query) } }.getOrDefault(emptyList())
            if (fromLibrary.isNotEmpty()) {
                setQueue(fromLibrary, 0, true)
                return@launch
            }
            val folder = runCatching { withContext(Dispatchers.IO) { browseTree.matchingFolder(query) } }.getOrNull()
            val station = stations.getOrNull(MediaSearch.bestMatch(query, stations.map { it.name }))
            if (folder != null) importFolder(folder.treeUri, folder.documentId, folder.label, play = true)
            else if (station != null) playStation(station.id)
            else reportError(query)
        }
    }

    private fun reportError(subject: String) {
        val message = getString(R.string.error_cannot_play, subject)
        lastError = message
        _messages.tryEmit(message)
        updateSessionState()
    }

    /** Mirrors the queue (a window around the current track) into the session for the car's queue view. */
    private fun publishSessionQueue() {
        val tracks = queue.tracks
        val window = queueWindow(tracks.size, queue.currentIndex)
        if (tracks === publishedQueue && window == publishedWindow) return
        val tracksChanged = tracks !== publishedQueue
        publishedQueue = tracks
        publishedWindow = window
        session.setQueue(
            (window.first until window.second).map { i ->
                android.support.v4.media.session.MediaSessionCompat.QueueItem(
                    browseTree.description(MediaId.QueueTrack(i, tracks[i].uri), tracks[i]), i.toLong(),
                )
            },
        )
        session.setQueueTitle(getString(R.string.queue))
        if (tracksChanged) notifyChildrenChanged(MediaId.Queue.encode())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started with startForegroundService(): promote at once, as required.
        // Stay foreground while the command (e.g. a media button "play") is
        // handled: on Android 15+ audio focus is only granted to a foreground app.
        if (!isForeground) promoteToForeground()
        // Only media-button intents are acted on: the service is exported for
        // media browsers, so other apps can start it with arbitrary intents.
        MediaButtonReceiver.handleIntent(session, intent)
        // The key event reaches the session callback asynchronously (through the
        // system, and play/pause waits out a double-tap). Leaving the foreground
        // now would make that "play" start from the background, where Android 12+
        // refuses the foreground service and Android 15+ the audio focus.
        scope.launch {
            delay(MEDIA_BUTTON_GRACE_MS)
            if (!focusPolicy.resumeOnGain) dropForegroundIfIdle()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away keeps music playing; an idle player goes away.
        if (!wantPlaying) stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)   // DLNA commands posted but not yet run
        stopRenderer()
        saveResumePoint()
        if (volumeSaveJob?.isActive == true) store.saveSettings(settings)   // a volume change not yet saved
        closeRadio()
        EpisodeCache.retainOnly(null)
        locks.hold(false)
        scope.cancel()
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        usbDriver.disable()   // queued before engine.release() on the engine thread
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) bitPerfect?.let { output ->
            audioManager.unregisterAudioDeviceCallback(usbCallback)
            output.enabled = false
            output.release()   // hand the DAC back to the system mixer
        }
        abandonFocus()
        session.isActive = false
        session.release()
        // Release on the engine thread so it runs after any queued transport call.
        engineExecutor.execute { engine.release() }
        engineExecutor.shutdown()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    // ── Queue commands (UI) ──────────────────────────────────────────────────

    /** Replaces the queue and starts [startIndex]. */
    override fun setQueue(tracks: List<Track>, startIndex: Int, play: Boolean) {
        rememberCurrentPosition()
        activate(Source.MUSIC)
        queue.replace(tracks, -1)
        queue.repeat = settings.repeat
        queueChanged(saveTracks = true)
        if (startIndex in queue.tracks.indices) {
            if (play) playIndex(startIndex) else selectIndex(startIndex)
        } else {
            stopEngine()
        }
    }

    /** Adds tracks not already queued (sorted with the current sort mode). Returns the count added. */
    override fun addTracks(tracks: List<Track>): Int {
        val added = music.append(tracks)
        if (added > 0) {
            music.sort(PlaylistOrdering.comparator(settings.sortMode))
            queueChanged(saveTracks = true, of = Source.MUSIC)
        }
        return added
    }

    /** Removes from the queue being played (stations are not removed). */
    override fun removeAt(index: Int) {
        if (source == Source.RADIO) return
        val wasCurrent = queue.removeAt(index)
        if (wasCurrent) {
            val next = queue.peekNext(auto = false)
            if (next >= 0 && wantPlaying) {
                queue.advance(auto = false)
                startCurrent(startMs = bookmarkFor(queue.current))
            } else {
                stopEngine()
            }
        }
        queueChanged(saveTracks = true)
    }

    override fun clearQueue() {
        stopEngine()
        queue.clear()
        if (source == Source.MUSIC) store.saveResumePoint(null, 0)
        queueChanged(saveTracks = true)
    }

    override fun sortQueue(mode: SortMode) {
        updateSettings(settings.copy(sortMode = mode))
        music.sort(PlaylistOrdering.comparator(mode))
        queueChanged(saveTracks = true, of = Source.MUSIC)
    }

    override fun setShuffle(enabled: Boolean) {
        music.setShuffle(enabled)
        queueChanged(saveTracks = false, of = Source.MUSIC)
    }

    override fun cycleRepeat() {
        val next = settings.repeat.next()
        music.repeat = next
        updateSettings(settings.copy(repeat = next))
        queueChanged(saveTracks = false, of = Source.MUSIC)
    }

    // ── Radio and podcasts ───────────────────────────────────────────────────

    /** Makes [to] the source being played. The caller has remembered the position and starts or selects a track next. */
    private fun activate(to: Source) {
        if (to == source) return
        invalidatePreload()
        lastPreloadedUri = null
        loadJob?.cancel()
        closeRadio()
        EpisodeCache.retainOnly(null)
        transport { engine.stop() }   // the old source must not be heard while the new one opens
        source = to
        loadedUri = null
        pendingStartMs = 0L
        lastError = null
        store.saveSource(to)
        applySpeed()
    }

    override fun switchSource(source: Source) {
        if (source == this.source) return
        if (wantPlaying || loadJob?.isActive == true) pauseInternal(keepFocus = false) else rememberCurrentPosition()
        activate(source)
        selectCurrent(resumePosition())
    }

    override fun playRadio(stations: List<RadioStation>, index: Int) {
        val station = stations.getOrNull(index) ?: return
        val same = source == Source.RADIO && queue.current?.uri == station.toTrack().uri
        if (!same) rememberCurrentPosition()
        activate(Source.RADIO)
        queue.replace(stations.map { it.toTrack() }, index)
        queue.repeat = RepeatMode.ALL
        consecutiveFailures = 0
        queueChanged(saveTracks = true)
        if (!same || !wantPlaying) startCurrent(startMs = 0L)
    }

    override fun playEpisode(episode: Track) {
        rememberCurrentPosition()
        activate(Source.PODCAST)
        val id = EpisodeUri.id(episode.uri)
        var index = queue.tracks.indexOfFirst { EpisodeUri.id(it.uri) == id }
        if (index < 0) {
            queue.append(listOf(episode))
            index = queue.currentIndex + 1
            queue.move(queue.size - 1, index)
        }
        queue.jumpTo(index)
        consecutiveFailures = 0
        queueChanged(saveTracks = true)
        startCurrent(startMs = bookmarkFor(queue.current))
    }

    override fun playEpisodes(episodes: List<Track>) {
        if (episodes.isEmpty()) return
        rememberCurrentPosition()
        activate(Source.PODCAST)
        queue.replace(episodes, 0)
        consecutiveFailures = 0
        queueChanged(saveTracks = true)
        startCurrent(startMs = bookmarkFor(queue.current))
    }

    override fun queueEpisode(episode: Track): Boolean {
        val id = EpisodeUri.id(episode.uri)
        if (episodes.tracks.any { EpisodeUri.id(it.uri) == id }) return false
        episodes.append(listOf(episode))
        queueChanged(saveTracks = true, of = Source.PODCAST)
        return true
    }

    override fun removeEpisode(index: Int) {
        if (source == Source.PODCAST) {
            removeAt(index)
        } else {
            episodes.removeAt(index)
            queueChanged(saveTracks = true, of = Source.PODCAST)
        }
    }

    override fun moveEpisode(from: Int, to: Int) {
        episodes.move(from, to)
        queueChanged(saveTracks = true, of = Source.PODCAST)
    }

    override fun clearEpisodes() {
        if (source == Source.PODCAST) {
            clearQueue()
        } else {
            episodes.clear()
            queueChanged(saveTracks = true, of = Source.PODCAST)
        }
    }

    override fun skipBy(deltaMs: Long) {
        val now = _position.value
        val target = (now.positionMs + deltaMs).coerceAtLeast(0L)
        seekTo(if (now.durationMs > 0L) target.coerceAtMost((now.durationMs - 1_000L).coerceAtLeast(0L)) else target)
    }

    private fun closeRadio() {
        radioTitleJob?.cancel()
        radioTitleJob = null
        radio?.close()
        radio = null
        streamTitle = ""
        buffering = false
    }

    /** Connects to a station and starts it once enough is buffered; returns why it failed, or null. */
    private suspend fun openRadio(track: Track): String? {
        val station = RadioStations.byTrack(track.uri) ?: return "unknown station"
        delay(RADIO_SETTLE_MS)   // skipping through the list connects only to the last one
        val stations = RadioStore.get(this)
        val stream = RadioStream(station, stations.urls(station)) { url -> stations.rememberUrl(station, url) }
        radio = stream
        radioTitleJob = scope.launch {
            stream.title.collect { title ->
                if (title == streamTitle) return@collect
                streamTitle = title
                publish()
                updateSessionMetadata()
            }
        }
        if (!stream.awaitReady()) return stream.failure ?: "no audio received"
        return withContext(engineDispatcher) {
            if (!engine.loadLive(stream.streamId)) return@withContext engine.lastLoadError().ifEmpty { "could not open the stream" }
            ensureActive()
            if (engine.play()) null else "loaded, but playback did not start (output stream)"
        }.also { radioStartedAt = SystemClock.elapsedRealtime() }
    }

    /** The engine reached the end of a live stream. */
    private fun onRadioEnded() {
        val track = queue.current ?: return
        val reason = radio?.failure
        // Still connected: the station switched to another format. Open it again, but not in a circle.
        if (reason == null && SystemClock.elapsedRealtime() - radioStartedAt > RADIO_REOPEN_MS) startCurrent(startMs = 0L)
        else failCurrent(track, auto = false, reason = reason ?: "the stream ended")
    }

    /** Opens an episode and starts it at [startMs]; returns why it failed, or null. */
    private suspend fun openEpisode(track: Track, startMs: Long): String? {
        val id = EpisodeUri.id(track.uri) ?: return "bad episode id"
        val url = EpisodeUri.url(track.uri) ?: return "bad episode address"
        val playable = EpisodeCache.resolve(this, id, url)
        loadAndPlay(playable, null, startMs)?.let { reason ->
            if (playable.streamId == 0L) return reason
            // Not every format can be followed while it downloads: get all of it first.
            ErrorLog.warn("podcast", "\"${track.title}\" cannot be streamed ($reason): downloading it first")
            return loadAndPlay(EpisodeCache.resolve(this, id, url, allowStream = false), null, startMs)
        }
        return null
    }

    private suspend fun loadAndPlay(playable: Playable, measured: DoubleArray?, startMs: Long): String? = withContext(engineDispatcher) {
        if (!engine.load(this@PlaybackService, playable.uri, settings.replayGain, measured, playable)) {
            return@withContext engine.lastLoadError().ifEmpty { "could not open the file" }
        }
        if (startMs > 0L) engine.seekTo(startMs)
        ensureActive()  // a newer request replaced this one: load, but do not start
        if (engine.play()) null else "loaded, but playback did not start (output stream)"
    }

    private fun onEpisodeEnded(positionMs: Long, durationMs: Long) {
        val track = queue.current ?: return
        // The decoder also ends where a broken download ends: that is not the end of the episode.
        val error = EpisodeUri.id(track.uri)?.let(EpisodeCache::lastError)
        if (error != null && positionMs < durationMs - EPISODE_END_MS) failCurrent(track, auto = false, reason = error)
        else onTrackEnded()
    }

    private fun activeSpeed(): Float = when (source) {
        Source.MUSIC -> settings.speed
        Source.RADIO -> 1f
        Source.PODCAST -> settings.podcastSpeed
    }

    private fun applySpeed() {
        engine.setSpeed(activeSpeed().toDouble())
        engine.setSpeedMode(if (source == Source.PODCAST) SpeedMode.SPEECH.id else settings.speedMode.id)
    }

    /** Replaces queued tracks by URI (completed tags, durations) without disturbing playback. */
    private fun applyTracks(updates: Map<String, Track>) {
        if (updates.isEmpty()) return
        val updated = music.tracks.map { t -> updates[t.uri] ?: t }
        music.restore(updated, music.currentIndex, music.shuffle, music.playOrder())
        queueChanged(saveTracks = true, of = Source.MUSIC)
        if (queue.current?.uri in updates) updateSessionMetadata()
    }

    /** Reads tags and durations of queued tracks that lack them, in small batches. */
    private fun scheduleEnrichment() {
        if (enrichJob?.isActive == true) return
        val pending = music.tracks.filter { it.uri !in probed && TrackProbe.needs(it) }
        if (pending.isEmpty()) return
        enrichJob = scope.launch {
            val keepTitle = settings.contentMode == ContentMode.BOOKS
            for (batch in pending.chunked(16)) {
                val found = withContext(Dispatchers.IO) {
                    batch.mapNotNull { track ->
                        probed += track.uri
                        runCatching { TrackProbe.complete(this@PlaybackService, library, track, keepTitle) }
                            .getOrNull()?.let { track.uri to it }
                    }.toMap()
                }
                applyTracks(found)
            }
            enrichJob = null
            scheduleEnrichment()   // tracks added meanwhile
        }
    }

    // ── Transport commands ───────────────────────────────────────────────────

    override fun playIndex(index: Int) {
        if (index !in queue.tracks.indices) return
        consecutiveFailures = 0
        rememberCurrentPosition()
        queue.jumpTo(index)
        startCurrent(startMs = bookmarkFor(queue.current))
    }

    override fun togglePlayPause() = if (wantPlaying) pause() else play()

    fun play() {
        val track = queue.current
        if (track == null) {
            if (queue.size > 0) {
                queue.advance(auto = false)
                startCurrent(startMs = bookmarkFor(queue.current))
            }
            return
        }
        focusPolicy.onUserAction()
        // Already opening: starting over would lose the place it opens at.
        if (wantPlaying && loadJob?.isActive == true) return
        val engineState = engine.state()
        if (loadedUri == track.uri && engineState == AudioEngine.State.ENDED) {
            // Paused right at the end: continue with what comes next. Repeat-one
            // restarts the same track in place, so take foreground and focus here.
            enterForeground()
            if (!requestFocus()) {
                leaveForeground(removeNotification = false)
                return
            }
            wantPlaying = true
            onTrackEnded()
            publish()
        } else if (loadedUri == track.uri &&
            (engineState == AudioEngine.State.PAUSED || engineState == AudioEngine.State.PLAYING)
        ) {
            // PLAYING here means a pause is still queued: play() lands after it.
            // Foreground first: Android 15+ refuses focus to a background service.
            enterForeground()
            if (!requestFocus()) {
                leaveForeground(removeNotification = false)
                return
            }
            wantPlaying = true
            publish()
            pendingTransport++
            scope.launch {
                val ok = try {
                    withContext(engineDispatcher) { engine.play() }
                } finally {
                    pendingTransport--
                }
                if (!ok && wantPlaying && queue.current?.uri == track.uri && loadedUri == track.uri) failCurrent(track, auto = false, reason = "resume failed: playback did not start")
                publish()
            }
        } else {
            startCurrent(startMs = pendingStartMs)
        }
    }

    fun pause() {
        focusPolicy.onUserAction()
        pauseInternal(keepFocus = false)
        dropForegroundIfIdle()   // already paused by a call: the user's pause ends the wait for focus
    }

    override fun stop() {
        focusPolicy.onUserAction()
        rememberCurrentPosition()
        wantPlaying = false
        loadJob?.cancel()
        closeRadio()
        EpisodeCache.retainOnly(null)
        transport { engine.stop() }
        // The connection is gone: "play" opens the station or the episode (where it was) again.
        if (source != Source.MUSIC) loadedUri = null
        pendingStartMs = if (source == Source.PODCAST) bookmarkFor(queue.current) else 0L
        _position.value = _position.value.copy(positionMs = pendingStartMs)
        abandonFocus()
        publish()
        leaveForeground(removeNotification = true)
        stopSelf()
    }

    override fun next() {
        rememberCurrentPosition()
        if (queue.advance(auto = false) < 0) return
        if (wantPlaying) startCurrent(startMs = bookmarkFor(queue.current)) else selectCurrent()
    }

    override fun previous() {
        if (source == Source.RADIO) {
            if (queue.peekPrevious() < 0) return
        } else if (_position.value.positionMs > RESTART_THRESHOLD_MS || queue.peekPrevious() < 0) {
            seekTo(0L)
            return
        }
        rememberCurrentPosition()
        queue.retreat()
        if (wantPlaying) startCurrent(startMs = bookmarkFor(queue.current)) else selectCurrent()
    }

    override fun seekTo(positionMs: Long) {
        if (source == Source.RADIO) return
        val target = positionMs.coerceAtLeast(0L)
        _position.value = _position.value.copy(positionMs = target)
        if (loadedUri != null && loadedUri == queue.current?.uri) {
            transport { engine.seekTo(target) }
            invalidatePreload()
        } else {
            pendingStartMs = target
        }
        updateSessionState()
    }

    // ── Sound settings ───────────────────────────────────────────────────────

    override fun setVolume(volume: Float) = changeVolume(volume, fromSystem = false)

    /**
     * Called for every slider movement and key press, so it stays light: the
     * engine and the screen at once, the settings file once the slider rests,
     * and the system volume control only when the change did not come from it.
     */
    private fun changeVolume(volume: Float, fromSystem: Boolean) {
        val v = volume.coerceIn(0f, 1f)
        if (v == settings.volume) return
        settings = settings.copy(volume = v)
        applyVolume()
        _state.value = _state.value.copy(settings = settings)
        if (renderer != null) updateRendererStatus()
        if (!fromSystem) remoteVolume?.let { provider ->
            val step = VolumeCurve.step(v)
            if (provider.currentVolume != step) provider.currentVolume = step
        }
        volumeSaveJob?.cancel()
        volumeSaveJob = scope.launch {
            delay(VOLUME_SAVE_DELAY_MS)
            store.saveSettings(settings)
        }
    }

    override fun setSpeed(speed: Float) {
        val clamped = PlaybackSpeed.clamp(speed)
        when (source) {
            Source.MUSIC -> updateSettings(settings.copy(speed = clamped))
            Source.PODCAST -> updateSettings(settings.copy(podcastSpeed = clamped))
            Source.RADIO -> return
        }
        engine.setSpeed(clamped.toDouble())
        updateSessionState()
    }

    override fun setSpeedMode(mode: SpeedMode) {
        updateSettings(settings.copy(speedMode = mode))
        applySpeed()
    }

    override fun setEq(eq: EqSettings) {
        val normalized = eq.normalized()
        updateSettings(settings.copy(eq = normalized))
        applyEq(normalized)
    }

    override fun setReplayGain(mode: ReplayGainMode) {
        if (mode == settings.replayGain) return
        updateSettings(settings.copy(replayGain = mode))
        // Takes effect from the next load; refresh the queued next track now.
        invalidatePreload()
    }

    override fun setCrossfeed(mode: CrossfeedMode) {
        updateSettings(settings.copy(crossfeed = mode))
        engine.setCrossfeed(mode)
    }

    override fun setLimiter(enabled: Boolean) {
        updateSettings(settings.copy(limiter = enabled))
        engine.setLimiter(enabled)
    }

    override fun setBitPerfect(enabled: Boolean) {
        updateSettings(settings.copy(bitPerfect = enabled))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val output = bitPerfect ?: return
        output.enabled = enabled
        engineExecutor.execute {
            engine.reopenOutput()
            if (!enabled) output.release()   // also when no stream was open
        }
    }

    override fun setOwnUsbDriver(enabled: Boolean) {
        updateSettings(settings.copy(ownUsbDriver = enabled))
        if (enabled) usbDriver.enable() else usbDriver.disable()
    }

    // ── Bit-perfect USB output ───────────────────────────────────────────────

    private fun setupBitPerfect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val output = BitPerfectOutput(audioManager).also { it.enabled = settings.bitPerfect }
        bitPerfect = output
        bitPerfectAvailable = output.capableDevice() != null
        engineExecutor.execute { engine.setDirectOutput(output) }
        audioManager.registerAudioDeviceCallback(usbCallback, null)
    }

    private fun onUsbChanged(devices: Array<out AudioDeviceInfo>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || destroyed) return
        val output = bitPerfect ?: return
        if (devices.none { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }) return
        bitPerfectAvailable = output.capableDevice() != null
        // The own driver taking the DAC makes Android drop it: nothing to reopen for that.
        if (usbDriver.state is UsbDriverState.Active || usbDriver.state is UsbDriverState.WaitingForPermission) {
            publish()
            return
        }
        // A DAC plugged in while playing: reopen so the stream goes direct (or back to the mixer).
        if (settings.bitPerfect) engineExecutor.execute { engine.reopenOutput() }
        publish()
    }

    /** Re-evaluates what reaches the device; publishes only on a change. */
    private fun updateSignalPath() {
        val format = if (loadedUri != null) engine.format() else null
        val now = SystemClock.elapsedRealtime()
        if (format != null && format.processedSamples != lastProcessedCount) {
            lastProcessedCount = format.processedSamples
            processedAt = now
        }
        val path = format?.let { SignalPath.of(it, settings.copy(speed = activeSpeed()), engineVolume(), now - processedAt < PROCESSED_HOLD_MS) }
        if (path == signalPath) return
        signalPath = path
        updateRemoteVolume()
        publish()
    }

    private fun updateRemoteVolume() {
        val direct = signalPath.let { it != null && it.kind != SignalPath.Kind.MIXED }
        if (direct && remoteVolume == null) {
            // The keys move in 2 dB steps on the same decibel scale as the slider.
            val provider = object : VolumeProviderCompat(VOLUME_CONTROL_ABSOLUTE, VolumeCurve.STEPS, VolumeCurve.step(settings.volume)) {
                override fun onSetVolumeTo(volume: Int) {
                    val step = volume.coerceIn(0, VolumeCurve.STEPS)
                    currentVolume = step
                    changeVolume(step / VolumeCurve.STEPS.toFloat(), fromSystem = true)
                }
                override fun onAdjustVolume(direction: Int) {
                    // Only raise / lower (±1). Mute codes (ADJUST_MUTE -100, UNMUTE 100,
                    // TOGGLE_MUTE 101) added as steps would jump to silence or full volume.
                    if (direction != AudioManager.ADJUST_RAISE && direction != AudioManager.ADJUST_LOWER) return
                    val step = (VolumeCurve.step(settings.volume) + direction).coerceIn(0, VolumeCurve.STEPS)
                    currentVolume = step
                    changeVolume(step / VolumeCurve.STEPS.toFloat(), fromSystem = true)
                }
            }
            remoteVolume = provider
            session.setPlaybackToRemote(provider)
        } else if (!direct && remoteVolume != null) {
            remoteVolume = null
            session.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
        }
    }


    override fun setAutoAnalyze(enabled: Boolean) {
        updateSettings(settings.copy(autoAnalyze = enabled))
        if (enabled) scheduleAnalysis() else analysisJob?.cancel()
    }

    override fun analyzeLibrary() {
        if (libraryAnalysisJob?.isActive == true) return
        libraryAnalysisJob = scope.launch {
            try {
                val pending = withContext(Dispatchers.IO) { loudness.libraryPending() }
                pending.forEachIndexed { i, uri ->
                    analysisProgress = i to pending.size
                    publish()
                    withContext(analysisDispatcher) { loudness.analyze(uri) }
                }
            } finally {
                analysisProgress = null
                libraryAnalysisJob = null
                publish()
            }
        }
    }

    override fun cancelAnalysis() {
        libraryAnalysisJob?.cancel()
    }

    /** Measures the current and the next two tracks if they have no ReplayGain tags, one at a time. */
    private fun scheduleAnalysis() {
        if (source != Source.MUSIC || !settings.autoAnalyze || analysisJob?.isActive == true) return
        val upcoming = buildList {
            val next = queue.peekNext(auto = true)
            queue.tracks.getOrNull(next)?.let(::add)
            queue.current?.let(::add)
        }.map { it.uri }.distinct()
        if (upcoming.isEmpty()) return
        analysisJob = scope.launch {
            for (uri in upcoming) {
                val needed = withContext(Dispatchers.IO) { loudness.needsAnalysis(uri) }
                if (!needed) continue
                withContext(analysisDispatcher) { loudness.analyze(uri) }
                // A measured next track replaces the pre-loaded one so its gain applies.
                if (uri == preloadedUri) invalidatePreload()
            }
        }
    }

    override fun setRenderer(enabled: Boolean) {
        updateSettings(settings.copy(renderer = enabled))
        if (enabled) startRenderer() else stopRenderer()
        publish()
    }

    private fun rendererName(): String = "HiFi Player (${Build.MODEL})"

    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    private var rendererStartJob: Job? = null

    /** A stable device id, so control points remember this renderer. */
    private fun rendererUdn(): String {
        val prefs = getSharedPreferences("dlna_renderer", MODE_PRIVATE)
        return prefs.getString("udn", null) ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString("udn", it).apply() }
    }

    private fun startRenderer() {
        if (renderer?.isRunning == true || rendererStartJob?.isActive == true) return
        val server = RendererServer(rendererHost, rendererName(), rendererUdn())
        rendererStartJob = scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { server.start() }.getOrDefault(false) }
            if (ok && settings.renderer) {
                renderer = server
                // Some phones drop multicast (SSDP searches) without a lock.
                multicastLock = runCatching {
                    (applicationContext.getSystemService(WIFI_SERVICE) as? android.net.wifi.WifiManager)
                        ?.createMulticastLock("hifi-renderer")?.apply { setReferenceCounted(false); acquire() }
                }.getOrNull()
            } else {
                stopInBackground(server)
                if (settings.renderer) _messages.tryEmit(getString(R.string.renderer_no_network))
            }
            publish()
        }.also { job ->
            // Switched off while starting: the started server must not stay up.
            job.invokeOnCompletion { cause -> if (cause != null) stopInBackground(server) }
        }
    }

    private fun stopRenderer() {
        rendererStartJob?.cancel()
        rendererStartJob = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
        val server = renderer ?: return
        renderer = null
        stopInBackground(server)
    }

    /** stop() sends a goodbye over the network: never on the main thread, and also after the scope is gone. */
    private fun stopInBackground(server: RendererServer) {
        Thread({ runCatching { server.stop() } }, "dlna-renderer-stop").start()
    }

    // ── Renderer host: called on the renderer's threads ─────────────────────

    private fun onMain(block: () -> Unit) {
        // A command that arrives as the renderer is switched off or the service ends is dropped.
        main.post { if (!destroyed && renderer != null) block() }
    }

    private fun rendererTrack(uri: String, metadata: String): Track {
        val info = RendererProtocol.parseDidl(metadata)
        val name = Uri.parse(uri).lastPathSegment?.substringBeforeLast('.').orEmpty()
        return Track(uri, info.title.ifBlank { name.ifBlank { uri } }, folder = getString(R.string.renderer_folder), artist = info.artist, album = info.album)
    }

    private val rendererHost = object : RendererHost {
        override fun status(): RendererStatus = rendererStatus.copy(positionMs = _position.value.positionMs)

        override fun setUri(uri: String, metadata: String) = onMain {
            rendererUri = uri
            rendererMetadata = metadata
            rendererNext = null
            rendererStopped = false
            // Like a hardware renderer: a new URI replaces what plays and keeps playing if it was.
            setQueue(listOf(rendererTrack(uri, metadata)), 0, wantPlaying)
        }

        override fun setNextUri(uri: String, metadata: String) = onMain {
            val current = music.current ?: return@onMain
            if (uri.isEmpty()) {
                rendererNext = null
                music.restore(listOf(current), 0, false, emptyList())
            } else {
                rendererNext = uri to metadata
                music.restore(listOf(current, rendererTrack(uri, metadata)).distinctBy { it.uri }, 0, false, emptyList())
            }
            queueChanged(saveTracks = true, of = Source.MUSIC)
        }

        override fun play() = onMain {
            rendererStopped = false
            this@PlaybackService.play()
        }

        override fun pause() = onMain { this@PlaybackService.pause() }

        override fun stop() = onMain {
            // Stopped, not shut down: the renderer and the service stay.
            pauseInternal(keepFocus = false)
            seekTo(0L)
            rendererStopped = true
            publish()
        }

        override fun seek(positionMs: Long) = onMain { seekTo(positionMs) }
        override fun next() = onMain { this@PlaybackService.next() }
        override fun previous() = onMain { this@PlaybackService.previous() }
        override fun setVolume(percent: Int) = onMain { this@PlaybackService.setVolume(percent / 100f) }

        override fun setMute(muted: Boolean) = onMain {
            this@PlaybackService.muted = muted
            applyVolume()
            publish()
        }
    }

    /** Snapshot for control points (read on the renderer's threads). */
    private fun updateRendererStatus() {
        if (renderer == null) return
        val track = queue.current
        val state = when {
            track == null -> TransportState.NO_MEDIA
            loadJob?.isActive == true -> TransportState.TRANSITIONING
            wantPlaying -> TransportState.PLAYING
            rendererStopped -> TransportState.STOPPED
            else -> TransportState.PAUSED
        }
        val uri = track?.uri.orEmpty()
        val metadata = if (uri == rendererUri && rendererMetadata.isNotEmpty()) rendererMetadata
        else track?.let { RendererProtocol.didl(it.uri, it.title, it.artist, it.album, it.durationMs) }.orEmpty()
        val next = queue.tracks.getOrNull(queue.peekNext(auto = true))
        rendererStatus = RendererStatus(
            transport = state,
            uri = uri,
            metadata = metadata,
            nextUri = next?.uri.orEmpty(),
            nextMetadata = if (next != null && next.uri == rendererNext?.first) rendererNext?.second.orEmpty() else "",
            positionMs = _position.value.positionMs,
            durationMs = _position.value.durationMs.coerceAtLeast(track?.durationMs ?: 0L),
            volume = (settings.volume * 100).toInt(),
            muted = muted,
        )
        renderer?.notifyChanged()
    }

    override fun setContentMode(mode: ContentMode) {
        updateSettings(settings.copy(contentMode = mode))
    }

    // ── Sleep timer ──────────────────────────────────────────────────────────

    override fun startSleepTimer(durationMs: Long) {
        cancelSleepTimer()
        if (durationMs <= 0L) return
        sleepDeadline = SystemClock.elapsedRealtime() + durationMs
        publish()
        sleepJob = scope.launch {
            while (isActive) {
                val left = sleepDeadline - SystemClock.elapsedRealtime()
                if (left <= 0L) break
                // Fade over the last 30 seconds.
                sleepFactor = (left / SLEEP_FADE_MS.toDouble()).coerceIn(0.0, 1.0)
                applyVolume()
                delay(if (left > SLEEP_FADE_MS) left - SLEEP_FADE_MS else 250L)
            }
            sleepDeadline = 0L
            pauseInternal(keepFocus = false)
            sleepFactor = 1.0
            // Restore the level on the engine thread, after the pause has faded
            // out: set at once, the fade-out would start at full volume.
            val restored = engineVolume()
            transport { engine.setVolume(restored) }
            publish()
        }
    }

    override fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        sleepDeadline = 0L
        sleepFactor = 1.0
        applyVolume()
        publish()
    }

    // ── Library import ───────────────────────────────────────────────────────

    override fun importFolder(treeUri: String, documentId: String?, label: String, play: Boolean) {
        runImport(label, scan = {
            val tree = Uri.parse(treeUri)
            SafTreeScanner.scanTracks(contentResolver, tree, documentId ?: DocumentsContract.getTreeDocumentId(tree), label)
        }) { tracks ->
            when {
                tracks.isEmpty() -> _messages.tryEmit(getString(R.string.no_tracks_in, label))
                play -> setQueue(tracks, 0, true)
                else -> _messages.tryEmit(getString(R.string.added_tracks, addTracks(tracks), label))
            }
        }
    }

    override fun importDeviceLibrary() {
        val label = getString(R.string.device)
        runImport(label, scan = { MediaStoreScanner.scan(contentResolver) }) { tracks ->
            _messages.tryEmit(getString(R.string.added_tracks, addTracks(tracks), label))
        }
    }

    override fun updateLibrary() {
        if (libraryJob?.isActive == true) return
        libraryJob = scope.launch {
            libraryProgress = LibraryIndex.Progress("", 0)
            publish()
            val accessible = LibraryFolders.accessibleUris(this@PlaybackService)
            val sources = LibraryFolders.load(this@PlaybackService).filter { it.uriString in accessible }
            try {
                library.update(sources) { progress ->
                    scope.launch {
                        libraryProgress = progress
                        publish()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _messages.tryEmit(getString(R.string.library_update_failed))
            } finally {
                libraryProgress = null
                libraryJob = null
                publish()
            }
        }
    }

    override fun forgetLibraryFolder(treeUri: String) {
        scope.launch {
            runCatching { library.remove(com.aiproject.musicplayer.library.LibraryFolderEntry(treeUri, "")) }
        }
    }

    /** Scans on IO in the service scope (sorted), then hands the result to [onDone] on the main thread. */
    private fun runImport(label: String, scan: () -> List<Track>, onDone: (List<Track>) -> Unit) {
        importing = label
        activeImports++
        publish()
        scope.launch {
            val tracks = try {
                withContext(Dispatchers.IO) { PlaylistOrdering.sortTracks(scan(), settings.sortMode) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            // Another scan may still be running; keep its indicator.
            if (--activeImports == 0) importing = null
            onDone(tracks)
            publish()
        }
    }

    /** Levels for the visualiser (reads native state, never blocks). */
    override fun readSpectrum(bands: FloatArray) = engine.spectrum(bands)

    // ── Internals: loading and transitions ───────────────────────────────────

    /** Runs an engine call in order on the engine thread; the monitor waits for it. */
    private fun transport(block: () -> Unit) {
        pendingTransport++
        scope.launch {
            try {
                withContext(engineDispatcher) { block() }
            } finally {
                pendingTransport--
            }
        }
    }

    private fun startCurrent(startMs: Long, auto: Boolean = false) {
        val track = queue.current ?: return
        idleStopJob?.cancel()
        invalidatePreload()
        // DLNA downloads for tracks that are neither current nor next are no longer needed.
        DlnaPlaybackCache.retainOnly(setOfNotNull(track.uri, queue.tracks.getOrNull(queue.peekNext(auto = true))?.uri))
        lastPreloadedUri = null
        loadJob?.cancel()
        closeRadio()
        EpisodeCache.retainOnly(EpisodeUri.id(track.uri))
        // Connecting can take seconds: what played before must not go on meanwhile.
        if (source != Source.MUSIC) transport { engine.stop() }
        wantPlaying = true
        loadedUri = null
        pendingStartMs = 0L
        _position.value = PlaybackPosition(startMs, track.durationMs)
        publish(loading = true)
        // Connecting takes a moment: name the new station or episode at once.
        if (source != Source.MUSIC) updateSessionMetadata()
        saveQueuePosition()
        enterForeground()  // before focus: Android 15+ grants focus only to foreground apps
        if (!requestFocus()) {
            wantPlaying = false
            pendingStartMs = startMs
            transport { engine.stop() }   // the previous track may still be playing
            publish()
            leaveForeground(removeNotification = false)
            return
        }
        loadJob = scope.launch {
            val failure = try {
                when (source) {
                    Source.MUSIC -> {
                        val resolved = DlnaPlaybackCache.resolve(Uri.parse(track.uri), cacheDir)
                        val measured = if (settings.replayGain != ReplayGainMode.OFF) {
                            withContext(Dispatchers.IO) { runCatching { loudness.fallbackFor(track.uri) }.getOrNull() }
                        } else {
                            null
                        }
                        loadAndPlay(resolved, measured, startMs)
                    }
                    Source.RADIO -> openRadio(track)
                    Source.PODCAST -> openEpisode(track, startMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.toString()   // e.g. a download or a revoked folder permission
            }
            // Reaching here means no newer request cancelled this one.
            loadJob = null
            if (failure != null) {
                failCurrent(track, auto, failure)
                return@launch
            }
            consecutiveFailures = 0
            lastError = null
            loadedUri = track.uri
            onTrackStarted(track)
            // A seek that arrived while the track was opening (seekTo() keeps it in pendingStartMs).
            if (pendingStartMs > 0L) {
                val target = pendingStartMs
                pendingStartMs = 0L
                seekTo(target)
            }
        }
    }

    /** Selects the current track without playing it; it loads on play(). */
    private fun selectCurrent(startMs: Long = bookmarkFor(queue.current)) {
        loadJob?.cancel()
        closeRadio()
        EpisodeCache.retainOnly(null)
        invalidatePreload()
        if (wantPlaying) {
            // Selecting without playing ends playback: release focus and the foreground state.
            wantPlaying = false
            abandonFocus()
            leaveForeground(removeNotification = false)
        }
        loadedUri = null
        val track = queue.current
        pendingStartMs = startMs
        _position.value = PlaybackPosition(pendingStartMs, track?.durationMs ?: 0L)
        transport { engine.stop() }
        saveQueuePosition()
        publish()
        updateSessionMetadata()
    }

    private fun selectIndex(index: Int) {
        queue.jumpTo(index)
        selectCurrent()
    }

    private fun onTrackStarted(track: Track) {
        val duration = engine.durationMs()
        if (duration > 0 && track.durationMs != duration) {
            fillDuration(track.uri, duration)
        }
        _position.value = PlaybackPosition(engine.positionMs(), duration)
        publish()
        updateSessionMetadata()
        updateNotification()
        scheduleAnalysis()
    }

    private fun failCurrent(track: Track, auto: Boolean, reason: String) {
        ErrorLog.error("playback", "cannot play \"${track.title}\" <${track.uri}>: $reason")
        consecutiveFailures++
        loadedUri = null
        if (source != Source.MUSIC) {
            // Radio and podcasts fail when the network does: skipping on would not
            // help, and "play" tries again from the same place.
            rememberCurrentPosition()
            pendingStartMs = if (source == Source.PODCAST) _position.value.positionMs else 0L
            closeRadio()
        }
        lastError = getString(if (source == Source.MUSIC) R.string.error_cannot_play else R.string.error_cannot_reach, track.title)
        _messages.tryEmit(lastError!!)
        // Skip broken files during continuous playback, but never loop forever.
        if (source == Source.MUSIC && auto && consecutiveFailures < MAX_SKIPS && queue.advance(auto = false) >= 0) {
            startCurrent(startMs = 0L, auto = true)
            return
        }
        // A failed open leaves the previous track loaded (and possibly still
        // playing): silence it so state, session and focus agree.
        wantPlaying = false
        transport { engine.stop() }
        abandonFocus()
        publish()
        leaveForeground(removeNotification = false)
    }

    private fun onTrackEnded() {
        val finished = queue.current
        finished?.let { markFinished(it) }
        val wasIndex = queue.currentIndex
        val next = queue.advance(auto = true)
        when {
            next < 0 -> {
                // End of the queue: stay on the last track, rewound and paused.
                wantPlaying = false
                pendingStartMs = 0L
                loadedUri = null
                _position.value = _position.value.copy(positionMs = 0L)
                if (source == Source.MUSIC) store.saveResumePoint(null, 0L)
                abandonFocus()
                publish()
                leaveForeground(removeNotification = false)
            }
            next == wasIndex && loadedUri == finished?.uri -> {
                transport { engine.seekTo(0L); engine.play() }
            }
            else -> startCurrent(startMs = if (source == Source.PODCAST) bookmarkFor(queue.current) else 0L, auto = true)
        }
    }

    private fun onGaplessAdvanced() {
        // A switch to a track loaded meanwhile (startCurrent clears both) is stale:
        // the engine forgets it when the new track opens.
        val target = preloadedUri ?: lastPreloadedUri ?: return
        if (loadJob?.isActive == true) return
        val finished = queue.current
        finished?.let { markFinished(it) }
        preloadedUri = null
        lastPreloadedUri = null
        queue.advance(auto = true)
        if (target != null && queue.current?.uri != target) {
            val index = queue.tracks.indexOfFirst { it.uri == target }
            if (index >= 0) queue.jumpTo(index)
        }
        loadedUri = target
        saveQueuePosition()
        queue.current?.let { onTrackStarted(it) }
    }

    private fun maybePreload(positionMs: Long, durationMs: Long) {
        if (source != Source.MUSIC || preloadedUri != null || preloadJob?.isActive == true) return
        if (durationMs <= 0L || durationMs - positionMs > PRELOAD_WINDOW_MS) return
        val nextIndex = queue.peekNext(auto = true)
        val track = queue.tracks.getOrNull(nextIndex) ?: return
        val replayGain = settings.replayGain
        preloadTargetUri = track.uri
        preloadJob = scope.launch {
            val ok = try {
                val resolved = DlnaPlaybackCache.resolve(Uri.parse(track.uri), cacheDir)
                val playable = resolved.uri
                // loadNext only touches the engine's next-track slot; no need to
                // wait behind transport calls.
                withContext(Dispatchers.IO) {
                    val measured = if (replayGain != ReplayGainMode.OFF) runCatching { loudness.fallbackFor(track.uri) }.getOrNull() else null
                    // Invalidated while the database answered: the open below would take
                    // the engine's new generation and install a stale next track.
                    ensureActive()
                    engine.loadNext(this@PlaybackService, playable, replayGain, measured, resolved).also { loaded ->
                        if (!loaded) engine.lastLoadError().takeIf { it.isNotEmpty() }?.let {
                            ErrorLog.warn("preload", "\"${track.title}\" <${track.uri}>: $it")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorLog.warn("preload", "\"${track.title}\" <${track.uri}>", e)
                false
            }
            preloadTargetUri = null
            if (!ok) return@launch
            if (queue.tracks.getOrNull(queue.peekNext(auto = true))?.uri == track.uri) {
                preloadedUri = track.uri
                lastPreloadedUri = track.uri
            } else {
                engine.clearNext()  // the queue changed while it was opening
            }
        }
    }

    private fun invalidatePreload() {
        // Cancelling the coroutine cannot interrupt a JNI open already running;
        // clearNext() bumps the native generation so that open is discarded.
        val inFlight = preloadJob?.isActive == true
        preloadJob?.cancel()
        preloadJob = null
        preloadTargetUri = null
        if (inFlight || preloadedUri != null) engine.clearNext()
        preloadedUri = null
    }

    private fun pauseInternal(keepFocus: Boolean) {
        if (!wantPlaying && loadJob?.isActive != true) return
        wantPlaying = false
        rememberCurrentPosition()
        if (loadJob?.isActive == true) {
            loadJob?.cancel()
            pendingStartMs = _position.value.positionMs
            // The engine may be waiting for the first bytes: give it up, "play" starts again.
            if (source == Source.PODCAST) EpisodeCache.retainOnly(null)
        }
        transport { engine.pause() }
        if (source == Source.RADIO) {
            // Live: nothing to come back to. "Play" connects again.
            closeRadio()
            loadedUri = null
            pendingStartMs = 0L
            _position.value = PlaybackPosition()
        }
        if (!keepFocus) abandonFocus()
        publish()
        // A transient loss (a call) resumes on its own when focus returns, maybe
        // with the app in the background: stay foreground so that is allowed.
        if (keepFocus) updateNotification() else leaveForeground(removeNotification = false)
    }

    private fun stopEngine() {
        wantPlaying = false
        loadJob?.cancel()
        invalidatePreload()
        closeRadio()
        EpisodeCache.retainOnly(null)
        loadedUri = null
        pendingStartMs = 0L
        transport { engine.stop() }
        _position.value = PlaybackPosition()
        abandonFocus()
        publish()
        leaveForeground(removeNotification = false)
    }

    // ── Monitor ──────────────────────────────────────────────────────────────

    private fun startMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                if (engine.consumeTrackAdvanced()) onGaplessAdvanced()
                updateSignalPath()
                val engineState = engine.state()
                val loaded = loadedUri != null && loadJob?.isActive != true && pendingTransport == 0
                if (loaded) {
                    val pos = engine.positionMs()
                    val dur = engine.durationMs()
                    val now = SystemClock.elapsedRealtime()
                    if (pos != _position.value.positionMs || engineState != AudioEngine.State.PLAYING) movedAt = now
                    _position.value = PlaybackPosition(pos, dur)
                    setBuffering(source != Source.MUSIC && wantPlaying && now - movedAt > BUFFERING_AFTER_MS)
                    when (engineState) {
                        AudioEngine.State.PLAYING -> {
                            maybePreload(pos, dur)
                            periodicSave(pos)
                        }
                        AudioEngine.State.ENDED -> if (wantPlaying) when (source) {
                            Source.MUSIC -> onTrackEnded()
                            Source.RADIO -> onRadioEnded()
                            Source.PODCAST -> onEpisodeEnded(pos, dur)
                        }
                        AudioEngine.State.ERROR -> if (wantPlaying) queue.current?.let { failCurrent(it, auto = true, reason = "decoder or output error while playing, at $pos ms") }
                        else -> Unit
                    }
                }
                if (!loaded) {
                    movedAt = SystemClock.elapsedRealtime()
                    setBuffering(false)
                }
                holdLocks()
                delay(if (wantPlaying) 200L else 750L)
            }
        }
    }

    private fun setBuffering(now: Boolean) {
        if (now == buffering) return
        buffering = now
        publish()
    }

    private fun holdLocks() = locks.hold(source != Source.MUSIC && wantPlaying)

    private fun periodicSave(positionMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBookmarkSave < 5_000L) return
        lastBookmarkSave = now
        queue.current?.let { savePosition(it, positionMs) }
    }

    // ── State, persistence ───────────────────────────────────────────────────

    private fun restoreState() {
        settings = store.loadSettings()
        playedUris = store.playedUris()
        for ((from, target) in queues) {
            val saved = store.loadQueue(from)
            // A station of an older list may be gone.
            val known = if (from == Source.RADIO) saved.tracks.filter { RadioStations.byTrack(it.uri) != null } else saved.tracks
            target.restore(known, known.indexOfFirst { it.uri == saved.tracks.getOrNull(saved.index)?.uri }, saved.shuffle, saved.order)
        }
        music.repeat = settings.repeat
        queues.getValue(Source.RADIO).repeat = RepeatMode.ALL
        source = store.loadSource().takeIf { queues.getValue(it).current != null } ?: Source.MUSIC
        pendingStartMs = resumePosition()
        _position.value = PlaybackPosition(pendingStartMs, queue.current?.durationMs ?: 0L)
        applySpeed()
        engine.setCrossfeed(settings.crossfeed)
        engine.setLimiter(settings.limiter)
        applyEq(settings.eq)
        applyVolume()
        publish()
        updateSessionMetadata()
    }

    private fun queueChanged(saveTracks: Boolean, of: Source = source) {
        if (of != source) {   // edited while something else plays: only stored and shown
            if (saveTracks) store.saveTracks(of, queues.getValue(of).tracks)
            saveQueuePosition(of)
            publish()
            if (of == Source.MUSIC) scheduleEnrichment()
            return
        }
        // A queued next track that is no longer next must not play.
        val nextUri = queue.tracks.getOrNull(queue.peekNext(auto = true))?.uri
        if ((preloadedUri != null && preloadedUri != nextUri) ||
            (preloadJob?.isActive == true && preloadTargetUri != nextUri)
        ) {
            invalidatePreload()
        }
        if (saveTracks) store.saveTracks(source, queue.tracks)
        saveQueuePosition()
        publish()
        updateSessionMetadata()
        scheduleEnrichment()
    }

    private fun saveQueuePosition(of: Source = source) {
        val saved = queues.getValue(of)
        store.savePosition(of, saved.currentIndex, saved.shuffle, saved.playOrder())
    }

    private fun saveResumePoint() {
        queue.current?.let { savePosition(it, _position.value.positionMs, bookmark = source != Source.MUSIC) }
    }

    /** Stores bookmark/resume point of the track being left. */
    private fun rememberCurrentPosition() {
        queue.current?.let { savePosition(it, _position.value.positionMs) }
    }

    private fun savePosition(track: Track, positionMs: Long, bookmark: Boolean = true) {
        when (source) {
            Source.MUSIC -> {
                store.saveResumePoint(track.uri, positionMs)
                if (bookmark && settings.contentMode.remembersPosition && positionMs > MIN_BOOKMARK_MS) store.saveBookmark(track.uri, positionMs)
            }
            Source.PODCAST -> {
                val id = EpisodeUri.id(track.uri) ?: return
                if (positionMs <= EPISODE_MIN_MS) return
                val duration = _position.value.durationMs.takeIf { it > 0L } ?: track.durationMs
                val progress = Progress(positionMs, duration)
                if (podcastStore.progress.value[id] != progress) podcastStore.saveProgress(id, progress)
            }
            Source.RADIO -> Unit
        }
    }

    /** Where the current track of a source just restored or switched to goes on. */
    private fun resumePosition(): Long {
        val current = queue.current ?: return 0L
        if (source == Source.MUSIC) store.resumePoint()?.let { (uri, position) -> if (uri == current.uri) return position }
        return bookmarkFor(current)
    }

    private fun bookmarkFor(track: Track?): Long {
        if (track == null) return 0L
        if (source == Source.PODCAST) {
            val saved = EpisodeUri.id(track.uri)?.let { podcastStore.progress.value[it] } ?: return 0L
            val nearEnd = saved.durationMs > 0L && saved.positionMs > saved.durationMs - EPISODE_END_MS
            return if (saved.positionMs > EPISODE_MIN_MS && !nearEnd) saved.positionMs else 0L
        }
        if (source == Source.RADIO || !settings.contentMode.remembersPosition) return 0L
        val pos = store.bookmark(track.uri)
        val duration = track.durationMs
        return if (pos > MIN_BOOKMARK_MS && (duration <= 0L || pos < duration - MIN_BOOKMARK_MS)) pos else 0L
    }

    private fun markFinished(track: Track) {
        if (source == Source.PODCAST) {
            EpisodeUri.id(track.uri)?.let { podcastStore.setHeard(it, true) }
            return
        }
        if (!settings.contentMode.remembersPosition) return
        store.clearBookmark(track.uri)
        if (track.uri !in playedUris) {
            playedUris = playedUris + track.uri
            store.savePlayedUris(playedUris)
        }
    }

    override fun clearPlayedMarks() {
        playedUris = emptySet()
        store.savePlayedUris(playedUris)
        publish()
    }

    private fun fillDuration(uri: String, durationMs: Long) {
        val index = queue.tracks.indexOfFirst { it.uri == uri }
        if (index < 0) return
        val updated = queue.tracks.toMutableList()
        updated[index] = updated[index].copy(durationMs = durationMs)
        queue.restore(updated, queue.currentIndex, queue.shuffle, queue.playOrder())
        store.saveTracks(source, queue.tracks)
    }

    private fun updateSettings(newSettings: PlayerSettings) {
        settings = newSettings
        store.saveSettings(newSettings)
        publish()
    }

    private fun publish(loading: Boolean = loadJob?.isActive == true) {
        if (destroyed) return   // e.g. a cancelled job's finally block: no zombie notification or widget update
        holdLocks()
        _state.value = PlayerState(
            source = source,
            speed = activeSpeed(),
            streamTitle = streamTitle,
            isBuffering = buffering,
            podcastQueue = episodes.tracks,
            tracks = queue.tracks,
            currentIndex = queue.currentIndex,
            isPlaying = wantPlaying,
            isLoading = loading,
            shuffle = queue.shuffle,
            settings = settings,
            format = if (loadedUri != null) engine.format() else null,
            signalPath = signalPath,
            bitPerfectAvailable = bitPerfectAvailable,
            usbDriver = if (::usbDriver.isInitialized) usbDriver.state else UsbDriverState.Off,
            playedUris = playedUris,
            sleepTimerEndsAt = sleepDeadline,
            importing = importing,
            libraryUpdate = libraryProgress,
            analysis = analysisProgress,
            rendererName = if (renderer != null) rendererName() else null,
        )
        if (::browseTree.isInitialized) publishSessionQueue()
        updateSessionState()
        updateRendererStatus()
        val track = queue.current
        PlayerWidget.update(this, track?.title, streamTitle.ifBlank { track?.artist?.ifBlank { track.folder } }, wantPlaying, art?.takeIf { artUri == track?.uri })
    }

    private fun engineVolume(): Double = if (muted) 0.0 else VolumeCurve.gain(settings.volume) * duckFactor * sleepFactor

    private fun applyVolume() {
        engine.setVolume(engineVolume())
    }

    private fun applyEq(eq: EqSettings) = engine.setEq(eq)

    // ── Audio focus ──────────────────────────────────────────────────────────

    private fun requestFocus(): Boolean {
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
                .build()
                .also { focusRequest = it }
            audioManager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            _messages.tryEmit(getString(R.string.error_audio_focus))
            return false
        }
        // A fresh grant does not call the listener: drop any stale ducking.
        resetDuck()
        return true
    }

    private fun resetDuck() {
        if (duckFactor != 1.0) {
            duckFactor = 1.0
            applyVolume()
        }
    }

    private fun abandonFocus() {
        resetDuck()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
    }

    // ── Media session ────────────────────────────────────────────────────────

    private fun setupSession() {
        session = MediaSessionCompat(this, "HiFiPlayer").apply {
            setSessionActivity(contentIntent())
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = stop()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = previous()
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onRewind() = skipBy(-SKIP_BACK_MS)
                override fun onFastForward() = skipBy(SKIP_FORWARD_MS)
                override fun onCustomAction(action: String?, extras: Bundle?) = when (action) {
                    ACTION_BACK -> skipBy(-SKIP_BACK_MS)
                    ACTION_FORWARD -> skipBy(SKIP_FORWARD_MS)
                    else -> Unit
                }
                override fun onSkipToQueueItem(id: Long) = playIndex(id.toInt())
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = playMediaId(mediaId)
                override fun onPlayFromSearch(query: String?, extras: Bundle?) = playFromSearch(query)
            })
            isActive = true
        }
    }

    private fun updateSessionState() {
        if (!::session.isInitialized) return
        val playbackState = when {
            _state.value.isLoading || (wantPlaying && buffering) -> PlaybackStateCompat.STATE_BUFFERING
            wantPlaying -> PlaybackStateCompat.STATE_PLAYING
            queue.current != null -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_NONE
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        (if (source == Source.RADIO) 0L else PlaybackStateCompat.ACTION_SEEK_TO) or
                        (if (source == Source.PODCAST) PlaybackStateCompat.ACTION_REWIND or PlaybackStateCompat.ACTION_FAST_FORWARD else 0L) or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM or
                        PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH,
                )
                .setState(
                    if (lastError != null && !wantPlaying) PlaybackStateCompat.STATE_ERROR else playbackState,
                    _position.value.positionMs,
                    if (wantPlaying && !buffering) activeSpeed() else 0f,
                    SystemClock.elapsedRealtime(),
                )
                .setActiveQueueItemId(queue.currentIndex.toLong())
                .apply {
                    if (source == Source.PODCAST) {
                        addCustomAction(ACTION_BACK, getString(R.string.skip_back), R.drawable.ic_rewind)
                        addCustomAction(ACTION_FORWARD, getString(R.string.skip_forward), R.drawable.ic_forward)
                    }
                    lastError?.let { setErrorMessage(PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR, it) }
                }
                .build(),
        )
    }

    private fun updateSessionMetadata() {
        if (!::session.isInitialized) return
        val track = queue.current
        // Radio: the song is the title and the station the artist, once the station names a song.
        val title = streamTitle.ifBlank { track?.title.orEmpty() }
        val artist = if (streamTitle.isNotBlank()) track?.title.orEmpty() else track?.artist?.ifBlank { null } ?: track?.folder.orEmpty()
        val duration = if (source == Source.RADIO) -1L else _position.value.durationMs.coerceAtLeast(track?.durationMs ?: 0L)
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track?.album.orEmpty())
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration)
                .apply {
                    if (track != null && art != null && artUri == track.uri) {
                        putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                        if (CoverArt.isLocal(track.uri)) putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, CoverProvider.uri(this@PlaybackService, track.uri).toString())
                    }
                }
                .build(),
        )
        if (isForeground || wantPlaying) updateNotification()
        loadArt(track)
    }

    /** Loads the current track's cover for the lock screen, notification and car, then republishes. */
    private fun loadArt(track: Track?) {
        val uri = track?.uri
        if (uri == artUri) return   // loaded, loading, or known to have none
        val web = track?.artUrl.orEmpty()
        artJob?.cancel()
        if (uri == null || (web.isEmpty() && !CoverArt.isLocal(uri))) {
            art = null
            artUri = uri
            return
        }
        artUri = uri
        art = null
        if (web.isEmpty()) CoverProvider.allow(uri)
        artJob = scope.launch {
            val bitmap = runCatching {
                if (web.isEmpty()) CoverArt.load(this@PlaybackService, uri, 512) else RemoteArt.load(this@PlaybackService, web, 512)
            }.getOrNull()
            if (artUri != uri) return@launch
            art = bitmap
            artJob = null
            if (bitmap != null) {
                updateSessionMetadata()
                publish()
            }
        }
    }

    // ── Notification / foreground ────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun buildNotification(): Notification {
        val track = queue.current
        val stopIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_STOP)
        val format = engine.format()
        val podcast = source == Source.PODCAST
        val subtitle = listOfNotNull(
            streamTitle.ifBlank { track?.artist?.ifBlank { null } ?: track?.folder }?.takeIf { it.isNotBlank() },
            format?.let { FormatText.short(it) },
        ).joinToString("  ·  ")
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(track?.title ?: getString(R.string.app_name))
            .setContentText(subtitle)
            .setLargeIcon(art?.takeIf { artUri == track?.uri })
            .setContentIntent(contentIntent())
            .setDeleteIntent(stopIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(wantPlaying)
            .addAction(
                if (podcast) R.drawable.ic_rewind else R.drawable.ic_skip_previous,
                getString(if (podcast) R.string.skip_back else R.string.action_previous),
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, if (podcast) PlaybackStateCompat.ACTION_REWIND else PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
                ),
            )
            .addAction(
                if (wantPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                getString(if (wantPlaying) R.string.action_pause else R.string.action_play),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE),
            )
            .addAction(
                if (podcast) R.drawable.ic_forward else R.drawable.ic_skip_next,
                getString(if (podcast) R.string.skip_forward else R.string.action_next),
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, if (podcast) PlaybackStateCompat.ACTION_FAST_FORWARD else PlaybackStateCompat.ACTION_SKIP_TO_NEXT,
                ),
            )
            .setStyle(
                MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
                    .setShowCancelButton(true)
                    .setCancelButtonIntent(stopIntent),
            )
            .build()
    }

    private fun updateNotification() {
        if (destroyed) return
        if (!isForeground && !wantPlaying && queue.current == null) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied: playback continues without a visible notification.
        }
    }

    private fun enterForeground() {
        idleStopJob?.cancel()
        if (isForeground) {
            updateNotification()
            return
        }
        try {
            // The started state keeps the service alive after the UI unbinds.
            ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java))
        } catch (_: Exception) {
            // Not allowed from the background (Android 12+); if the service is
            // already started (paused notification) promotion below still works.
        }
        promoteToForeground()
    }

    private fun promoteToForeground() {
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
            )
            isForeground = true
        } catch (_: Exception) {
            isForeground = false
        }
    }

    private fun leaveForeground(removeNotification: Boolean) {
        if (isForeground) {
            ServiceCompat.stopForeground(
                this,
                if (removeNotification) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH,
            )
            isForeground = false
        }
        if (removeNotification) {
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        } else {
            updateNotification()
        }
        // A paused player lingers for a while so the notification can resume it.
        idleStopJob?.cancel()
        idleStopJob = scope.launch {
            delay(IDLE_STOP_MS)
            if (!wantPlaying) {
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                stopSelf()
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 1
        private const val PRELOAD_WINDOW_MS = 20_000L
        /** Longer than a double-tap timeout plus the media-button round trip through the system. */
        private const val MEDIA_BUTTON_GRACE_MS = 1_500L
        private const val RESTART_THRESHOLD_MS = 3_000L
        private const val MIN_BOOKMARK_MS = 2_000L
        private const val SLEEP_FADE_MS = 30_000L
        /** How long the indicator says "processed" after the engine last rounded a sample. */
        private const val PROCESSED_HOLD_MS = 1_500L
        private const val VOLUME_SAVE_DELAY_MS = 500L
        private const val IDLE_STOP_MS = 10 * 60_000L
        private const val MAX_SKIPS = 5
        private const val RADIO_SETTLE_MS = 250L
        private const val RADIO_REOPEN_MS = 10_000L
        /** The position stands still this long: the network does not keep up. */
        private const val BUFFERING_AFTER_MS = 900L
        /** An episode is resumed from here on, and counts as heard this close to its end. */
        private const val EPISODE_MIN_MS = 5_000L
        private const val EPISODE_END_MS = 15_000L
        const val SKIP_BACK_MS = 15_000L
        const val SKIP_FORWARD_MS = 30_000L
        private const val ACTION_BACK = "com.aiproject.musicplayer.BACK_15"
        private const val ACTION_FORWARD = "com.aiproject.musicplayer.FORWARD_30"

        /** Hosts allowed to read the library (they can always control playback). */
        private val TRUSTED_BROWSERS = setOf(
            "com.google.android.projection.gearhead",       // Android Auto
            "com.google.android.carassistant",               // Assistant in the car
            "com.google.android.googlequicksearchbox",       // Google Assistant
            "com.android.car.media",                         // Android Automotive media centre
            "com.android.systemui",                          // media controls
            "com.android.bluetooth",                         // AVRCP browsing
        )
    }
}
