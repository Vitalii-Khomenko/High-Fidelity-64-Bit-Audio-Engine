package com.aiproject.musicplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.playback.PlayerCommands
import com.aiproject.musicplayer.playback.PlayerState
import com.aiproject.musicplayer.playback.Source
import com.aiproject.musicplayer.playback.TimeFormat
import com.aiproject.musicplayer.playback.Track
import com.aiproject.musicplayer.podcast.DownloadState
import com.aiproject.musicplayer.podcast.Episode
import com.aiproject.musicplayer.podcast.EpisodeDownloads
import com.aiproject.musicplayer.podcast.EpisodeUri
import com.aiproject.musicplayer.podcast.PodcastApi
import com.aiproject.musicplayer.podcast.PodcastFeed
import com.aiproject.musicplayer.podcast.PodcastStore
import com.aiproject.musicplayer.podcast.Progress
import com.aiproject.musicplayer.podcast.Show
import com.aiproject.musicplayer.ui.components.AwButton
import com.aiproject.musicplayer.ui.components.ChoiceRow
import com.aiproject.musicplayer.ui.components.Cover
import com.aiproject.musicplayer.ui.components.EmptyNote
import com.aiproject.musicplayer.ui.components.Eyebrow
import com.aiproject.musicplayer.ui.components.PixelIcons
import com.aiproject.musicplayer.ui.components.SearchField
import com.aiproject.musicplayer.ui.components.SectionHeader
import com.aiproject.musicplayer.ui.components.Segmented
import com.aiproject.musicplayer.ui.components.SquareIconButton
import com.aiproject.musicplayer.ui.components.ToneChip
import com.aiproject.musicplayer.ui.components.pixelGlow
import com.aiproject.musicplayer.ui.theme.Aw
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Keeps the open show across tab changes and rotation. */
private val ShowSaver = Saver<Show?, String>(
    save = { show -> show?.let { PodcastStore.encodeShows(listOf(it)) } },
    restore = { PodcastStore.decodeShows(it).firstOrNull() },
)

private enum class PodcastMode(val label: Int) {
    SHOWS(R.string.podcast_shows), SEARCH(R.string.podcast_search), QUEUE(R.string.queue), OFFLINE(R.string.podcast_offline),
}

/** What a list is waiting for, showing, or why it is not there. */
private sealed interface Loaded<out T> {
    data object Loading : Loaded<Nothing>
    data object Failed : Loaded<Nothing>
    data class Ready<T>(val value: T) : Loaded<T>
}

private suspend fun <T> loaded(block: suspend () -> T): Loaded<T> = try {
    Loaded.Ready(withContext(Dispatchers.IO) { block() })
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    Loaded.Failed
}

/** What the episode rows need to know, collected once per screen. */
private class EpisodeInfo(
    val store: PodcastStore,
    val heard: Set<String>,
    val progress: Map<String, Progress>,
    val downloaded: Set<String>,
    val downloads: Map<String, DownloadState>,
    val currentId: String?,
    val isPlaying: Boolean,
    val commands: PlayerCommands,
    val onMessage: (String) -> Unit,
)

@Composable
fun PodcastScreen(state: PlayerState, commands: PlayerCommands, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val aw = Aw.colors
    val store = remember { PodcastStore.get(context) }
    val subscriptions by store.subscriptions.collectAsState()
    val downloaded by store.downloads.collectAsState()
    val heard by store.heard.collectAsState()
    val progress by store.progress.collectAsState()
    val downloads by EpisodeDownloads.states.collectAsState()
    var mode by rememberSaveable { mutableStateOf(PodcastMode.SHOWS) }
    var show by rememberSaveable(stateSaver = ShowSaver) { mutableStateOf<Show?>(null) }
    // Kept here, so coming back from a show finds the search as it was left.
    var query by rememberSaveable { mutableStateOf("") }
    val info = EpisodeInfo(
        store, heard, progress, remember(downloaded) { downloaded.mapTo(HashSet()) { it.id } }, downloads,
        currentId = if (state.source == Source.PODCAST) state.current?.let { EpisodeUri.id(it.uri) } else null,
        isPlaying = state.isPlaying, commands = commands, onMessage = onMessage,
    )
    BackHandler(enabled = show != null) { show = null }
    show?.let {
        ShowPage(it, subscriptions.any { s -> s.id == it.id }, info, onBack = { show = null })
        return
    }
    Column(Modifier.fillMaxSize()) {
        Segmented(
            PodcastMode.entries, mode, label = { stringResource(it.label) }, onSelect = { mode = it },
            modifier = Modifier.padding(horizontal = 20.dp).padding(top = 10.dp, bottom = 6.dp), tone = aw.violet,
        )
        when (mode) {
            PodcastMode.SHOWS -> ShowsPage(subscriptions, info, onOpen = { show = it }, onSearch = { mode = PodcastMode.SEARCH })
            PodcastMode.SEARCH -> SearchPage(query, { query = it }, info, onOpen = { show = it })
            PodcastMode.QUEUE -> QueuePage(state, info)
            PodcastMode.OFFLINE -> OfflinePage(downloaded, info)
        }
    }
}

// ── Pages ───────────────────────────────────────────────────────────────────

@Composable
private fun ShowsPage(shows: List<Show>, info: EpisodeInfo, onOpen: (Show) -> Unit, onSearch: () -> Unit) {
    val aw = Aw.colors
    if (shows.isEmpty()) {
        EmptyNote(
            stringResource(R.string.podcast_no_shows_title), stringResource(R.string.podcast_no_shows_text), Modifier.padding(horizontal = 20.dp),
        ) { AwButton(stringResource(R.string.find_podcasts), onSearch, tone = aw.violet) }
        return
    }
    val seen by info.store.seen.collectAsState()
    var refreshes by remember { mutableIntStateOf(0) }
    var latest by remember { mutableStateOf<Loaded<List<Episode>>>(Loaded.Loading) }
    LaunchedEffect(shows, refreshes) {
        val result = loaded { PodcastFeed.latest(shows, force = refreshes > 0) }
        latest = if (result is Loaded.Ready) result.value?.let { Loaded.Ready(it) } ?: Loaded.Failed else Loaded.Failed
    }
    val episodes = (latest as? Loaded.Ready)?.value.orEmpty()
    val newShows = remember(episodes, seen, info.heard) {
        episodes.filter { it.released > seen[it.showId].orEmpty() && it.id !in info.heard }.mapTo(HashSet()) { it.showId }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(shows, key = { "show-" + it.id }) { show ->
            ShowRow(show, isNew = show.id in newShows) { onOpen(show) }
        }
        item(key = "latest") {
            SectionHeader("01", stringResource(R.string.podcast_latest), aw.violet, Modifier.padding(horizontal = 20.dp).padding(top = 20.dp)) {
                SquareIconButton(Icons.Outlined.Refresh, stringResource(R.string.refresh), { latest = Loaded.Loading; refreshes++ }, iconSize = 18.dp)
            }
        }
        loadedItems(latest) { list -> episodeItems(list, info, showNames = true) }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun SearchPage(query: String, onQuery: (String) -> Unit, info: EpisodeInfo, onOpen: (Show) -> Unit) {
    val aw = Aw.colors
    var forEpisodes by rememberSaveable { mutableStateOf(false) }
    var shows by remember { mutableStateOf<Loaded<List<Show>>?>(null) }
    var episodes by remember { mutableStateOf<Loaded<List<Episode>>?>(null) }
    LaunchedEffect(query, forEpisodes) {
        val words = query.trim()
        if (words.length < 2) {
            shows = null
            episodes = null
            return@LaunchedEffect
        }
        delay(SEARCH_DELAY_MS)
        if (forEpisodes) {
            episodes = Loaded.Loading
            episodes = loaded { PodcastApi.searchEpisodes(words) }
        } else {
            shows = Loaded.Loading
            shows = loaded { PodcastApi.searchShows(words) }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "field") {
            Column(Modifier.padding(horizontal = 20.dp)) { SearchField(query, stringResource(R.string.podcast_search_hint), onQuery) }
            Spacer(Modifier.height(8.dp))
            ChoiceRow(
                listOf(false, true), forEpisodes,
                label = { stringResource(if (it) R.string.podcast_search_episodes else R.string.podcast_search_shows) },
                onSelect = { forEpisodes = it }, tone = aw.violet,
            )
            Spacer(Modifier.height(8.dp))
        }
        val results = if (forEpisodes) episodes else shows
        if (results == null) {
            item(key = "note") {
                Text(stringResource(R.string.podcast_search_note), Modifier.padding(horizontal = 20.dp), style = Aw.small, color = aw.muted)
            }
        } else if (forEpisodes) {
            episodes?.let { found -> loadedItems(found) { list -> episodeItems(list, info, showNames = true) } }
        } else {
            shows?.let { found -> loadedItems(found) { list -> items(list, key = { "show-" + it.id }) { ShowRow(it, isNew = false) { onOpen(it) } } } }
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ShowPage(show: Show, subscribed: Boolean, info: EpisodeInfo, onBack: () -> Unit) {
    val aw = Aw.colors
    var query by rememberSaveable(show.id) { mutableStateOf("") }
    var attempts by remember(show.id) { mutableIntStateOf(0) }
    var episodes by remember(show.id) { mutableStateOf<Loaded<List<Episode>>>(Loaded.Loading) }
    LaunchedEffect(show.id, attempts) {
        episodes = Loaded.Loading
        episodes = loaded { PodcastFeed.episodes(show.id) }
    }
    val all = (episodes as? Loaded.Ready)?.value.orEmpty()
    LaunchedEffect(all, subscribed) {
        if (subscribed) all.firstOrNull()?.let { info.store.markSeen(show.id, it.released) }
    }
    val words = query.trim()
    val shown = remember(all, words) {
        if (words.isEmpty()) all
        else all.filter { it.title.contains(words, ignoreCase = true) || it.description.contains(words, ignoreCase = true) }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "head") {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SquareIconButton(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.back), onBack)
                Spacer(Modifier.width(6.dp))
                Eyebrow(stringResource(R.string.tab_podcasts), Modifier.weight(1f), color = aw.violet)
            }
            Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Cover(null, 96.dp, Modifier.size(96.dp).pixelGlow(aw.violet, aw.glow, 8.dp), seed = show.title, artUrl = show.artUrl)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(show.title, style = Aw.heading, color = aw.head, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Text(show.author, style = Aw.small, color = aw.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (all.isNotEmpty()) {
                        Text(pluralStringResource(R.plurals.episode_count, all.size, all.size), style = Aw.small, color = aw.muted)
                    }
                }
            }
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AwButton(
                    stringResource(if (subscribed) R.string.subscribed else R.string.subscribe),
                    { info.store.setSubscribed(show, !subscribed) }, Modifier.weight(1f), tone = if (subscribed) aw.violet else null,
                )
                AwButton(
                    stringResource(R.string.play_all), { info.commands.playEpisodes(shown.map { it.toTrack() }) }, Modifier.weight(1f),
                    enabled = shown.isNotEmpty(),
                )
            }
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                SearchField(query, stringResource(R.string.search_episodes), { query = it })
            }
        }
        loadedItems(episodes, onRetry = { attempts++ }) { episodeItems(shown, info, showNames = false) }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun QueuePage(state: PlayerState, info: EpisodeInfo) {
    val aw = Aw.colors
    val queue = state.podcastQueue
    if (queue.isEmpty()) {
        EmptyNote(stringResource(R.string.queue_empty_title), stringResource(R.string.podcast_queue_empty), Modifier.padding(horizontal = 20.dp))
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "actions") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(pluralStringResource(R.plurals.episode_count, queue.size, queue.size), Modifier.weight(1f), style = Aw.mono, color = aw.muted)
                AwButton(stringResource(R.string.clear), info.commands::clearEpisodes)
            }
        }
        itemsIndexed(queue, key = { _, t -> t.uri }) { index, track ->
            QueuedEpisode(index, queue.lastIndex, track, info, Modifier.animateItem())
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun OfflinePage(episodes: List<Episode>, info: EpisodeInfo) {
    if (episodes.isEmpty() && info.downloads.isEmpty()) {
        EmptyNote(
            stringResource(R.string.podcast_no_downloads_title), stringResource(R.string.podcast_no_downloads_text), Modifier.padding(horizontal = 20.dp),
        )
        return
    }
    val running = info.downloads.count { it.value is DownloadState.Running }
    LazyColumn(Modifier.fillMaxSize()) {
        if (running > 0) item(key = "running") {
            Text(
                stringResource(R.string.episode_downloading) + ": " + pluralStringResource(R.plurals.episode_count, running, running),
                Modifier.padding(horizontal = 20.dp, vertical = 10.dp), style = Aw.mono, color = Aw.colors.amber,
            )
        }
        episodeItems(episodes, info, showNames = true)
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

// ── Rows ────────────────────────────────────────────────────────────────────

private fun <T> LazyListScope.loadedItems(result: Loaded<List<T>>, onRetry: (() -> Unit)? = null, content: LazyListScope.(List<T>) -> Unit) {
    when (result) {
        Loaded.Loading -> item(key = "loading") { Note(R.string.loading) }
        Loaded.Failed -> item(key = "failed") {
            Note(R.string.podcast_no_answer)
            if (onRetry != null) AwButton(stringResource(R.string.episode_retry), onRetry, Modifier.padding(horizontal = 20.dp))
        }
        is Loaded.Ready -> if (result.value.isEmpty()) item(key = "nothing") { Note(R.string.podcast_nothing_found) } else content(result.value)
    }
}

private fun LazyListScope.episodeItems(episodes: List<Episode>, info: EpisodeInfo, showNames: Boolean) {
    items(episodes, key = { "episode-" + it.id }) { EpisodeRow(it, info, showNames) }
}

@Composable
private fun Note(text: Int) {
    Text(stringResource(text), Modifier.padding(horizontal = 20.dp, vertical = 14.dp), style = Aw.body, color = Aw.colors.muted)
}

@Composable
private fun ShowRow(show: Show, isNew: Boolean, onClick: () -> Unit) {
    val aw = Aw.colors
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(null, 56.dp, Modifier.size(56.dp), seed = show.title, artUrl = show.artUrl)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(show.title, style = Aw.bodyStrong, color = aw.paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(show.author, style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (isNew) ToneChip(stringResource(R.string.podcast_new), aw.amber, Modifier.padding(start = 8.dp))
    }
}

/** "2026-12-24 · 30m 15s · 12m 03s left" */
@Composable
private fun episodeMeta(id: String, date: String, durationMs: Long, info: EpisodeInfo): String {
    val progress = info.progress[id]
    val state = when {
        id in info.heard -> stringResource(R.string.episode_heard)
        progress != null && progress.durationMs > 0 ->
            stringResource(R.string.episode_left, TimeFormat.span(progress.durationMs - progress.positionMs))
        else -> ""
    }
    // Once played, the real length is known; the directory's leaves out inserted adverts.
    val length = progress?.durationMs?.takeIf { it > 0 } ?: durationMs
    return listOf(date, TimeFormat.span(length), state).filter { it.isNotEmpty() }.joinToString("  ·  ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeRow(episode: Episode, info: EpisodeInfo, showName: Boolean) {
    val aw = Aw.colors
    val context = LocalContext.current
    var open by rememberSaveable(episode.id) { mutableStateOf(false) }
    val isCurrent = episode.id == info.currentId
    val heard = episode.id in info.heard
    val download = info.downloads[episode.id]
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp)
                .clickable(onClickLabel = stringResource(R.string.episode_details)) { open = !open }
                .padding(start = 20.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showName) {
                Cover(null, 48.dp, Modifier.size(48.dp), seed = episode.showTitle, artUrl = episode.artUrl)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    episode.title, style = if (isCurrent) Aw.bodyStrong else Aw.body,
                    color = if (isCurrent) aw.head else if (heard) aw.muted else aw.text,
                    maxLines = if (open) 6 else 2, overflow = TextOverflow.Ellipsis,
                )
                if (showName) Text(episode.showTitle, style = Aw.small, color = aw.violet, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    episodeMeta(episode.id, episode.date, episode.durationMs, info), style = Aw.small, color = aw.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (!heard) info.progress[episode.id]?.let { ProgressLine(it) }
                when {
                    episode.id in info.downloaded -> Text(stringResource(R.string.podcast_offline), style = Aw.small, color = aw.cyan)
                    download is DownloadState.Running -> Text(
                        stringResource(R.string.episode_downloading) + if (download.percent >= 0) " ${download.percent} %" else "…",
                        style = Aw.small, color = aw.amber,
                    )
                    download is DownloadState.Failed -> Text(
                        stringResource(R.string.episode_download_failed, download.reason), style = Aw.small, color = aw.amber,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val playing = isCurrent && info.isPlaying
            SquareIconButton(
                if (playing) PixelIcons.Pause else PixelIcons.Play,
                if (playing) stringResource(R.string.action_pause) else stringResource(R.string.episode_play, episode.title),
                { if (isCurrent) info.commands.togglePlayPause() else info.commands.playEpisode(episode.toTrack()) },
                tint = if (isCurrent) aw.cyan else aw.paper,
            )
        }
        if (open) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val added = stringResource(R.string.episode_queued)
                    val already = stringResource(R.string.episode_already_queued)
                    AwButton(stringResource(R.string.episode_queue), {
                        info.onMessage(if (info.commands.queueEpisode(episode.toTrack())) added else already)
                    })
                    when {
                        episode.id in info.downloaded ->
                            AwButton(stringResource(R.string.episode_delete_download), { EpisodeDownloads.delete(context, episode.id) })
                        download is DownloadState.Running -> AwButton(
                            stringResource(R.string.cancel), { EpisodeDownloads.cancel(context, episode.id) }, tone = aw.amber,
                            contentDescription = stringResource(R.string.episode_cancel_download, episode.title),
                        )
                        else -> AwButton(
                            stringResource(if (download is DownloadState.Failed) R.string.episode_retry else R.string.episode_download),
                            { EpisodeDownloads.start(context, episode) },
                        )
                    }
                    AwButton(
                        stringResource(if (heard) R.string.episode_mark_unheard else R.string.episode_mark_heard),
                        { info.store.setHeard(episode.id, !heard) },
                    )
                }
                if (episode.description.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(episode.description, style = Aw.small, color = aw.text, maxLines = 40, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ProgressLine(progress: Progress) {
    val aw = Aw.colors
    Box(Modifier.padding(top = 5.dp, bottom = 2.dp).fillMaxWidth().height(2.dp).background(aw.line)) {
        Box(Modifier.fillMaxWidth(progress.fraction).height(2.dp).background(aw.violet))
    }
}

@Composable
private fun QueuedEpisode(index: Int, last: Int, track: Track, info: EpisodeInfo, modifier: Modifier) {
    val aw = Aw.colors
    val id = EpisodeUri.id(track.uri).orEmpty()
    val isCurrent = id == info.currentId
    Row(
        modifier.fillMaxWidth().heightIn(min = 64.dp)
            .clickable(onClickLabel = stringResource(R.string.action_play)) {
                if (isCurrent) info.commands.togglePlayPause() else info.commands.playEpisode(track)
            }
            .padding(start = 20.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(null, 44.dp, Modifier.size(44.dp), seed = track.folder, artUrl = track.artUrl)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                track.title, style = if (isCurrent) Aw.bodyStrong else Aw.body,
                color = if (isCurrent) aw.cyan else if (id in info.heard) aw.muted else aw.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOf(track.folder, episodeMeta(id, "", track.durationMs, info)).filter { it.isNotEmpty() }.joinToString("  ·  "),
                style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        SquareIconButton(
            Icons.Outlined.KeyboardArrowUp, stringResource(R.string.move_up, track.title), { info.commands.moveEpisode(index, index - 1) },
            Modifier.width(40.dp), iconSize = 20.dp, tint = aw.muted, enabled = index > 0,
        )
        SquareIconButton(
            Icons.Outlined.KeyboardArrowDown, stringResource(R.string.move_down, track.title), { info.commands.moveEpisode(index, index + 1) },
            Modifier.width(40.dp), iconSize = 20.dp, tint = aw.muted, enabled = index < last,
        )
        SquareIconButton(
            Icons.Outlined.Close, stringResource(R.string.remove_track, track.title), { info.commands.removeEpisode(index) },
            Modifier.width(40.dp), iconSize = 16.dp, tint = aw.muted,
        )
    }
}

private const val SEARCH_DELAY_MS = 350L
