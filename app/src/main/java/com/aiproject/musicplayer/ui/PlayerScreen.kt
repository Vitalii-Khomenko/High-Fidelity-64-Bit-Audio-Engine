package com.aiproject.musicplayer.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.RepeatOne
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.db.MusicDatabase
import com.aiproject.musicplayer.db.PlaylistStore
import com.aiproject.musicplayer.playback.ContentMode
import com.aiproject.musicplayer.playback.FormatText
import com.aiproject.musicplayer.playback.SignalPath
import com.aiproject.musicplayer.playback.PlaybackPosition
import com.aiproject.musicplayer.playback.PlaybackService
import com.aiproject.musicplayer.playback.PlayerCommands
import com.aiproject.musicplayer.playback.PlayerState
import com.aiproject.musicplayer.playback.RepeatMode
import com.aiproject.musicplayer.playback.SortMode
import com.aiproject.musicplayer.playback.Source
import com.aiproject.musicplayer.playback.TimeFormat
import com.aiproject.musicplayer.playback.Track
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalInspectionMode
import com.aiproject.musicplayer.library.Lyrics
import com.aiproject.musicplayer.library.LyricsLoader
import com.aiproject.musicplayer.podcast.EpisodeUri
import com.aiproject.musicplayer.podcast.PodcastStore
import com.aiproject.musicplayer.ui.components.AwButton
import com.aiproject.musicplayer.ui.components.Cover
import com.aiproject.musicplayer.ui.components.EmptyNote
import com.aiproject.musicplayer.ui.components.Eyebrow
import com.aiproject.musicplayer.ui.components.PixelIcons
import com.aiproject.musicplayer.ui.components.PixelSlider
import com.aiproject.musicplayer.ui.components.PixelSpectrum
import com.aiproject.musicplayer.ui.components.SectionHeader
import com.aiproject.musicplayer.ui.components.SquareIconButton
import com.aiproject.musicplayer.ui.components.ToneChip
import com.aiproject.musicplayer.ui.components.pixelGlow
import com.aiproject.musicplayer.ui.theme.Aw
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun PlayerScreen(
    state: PlayerState,
    position: () -> PlaybackPosition,
    commands: PlayerCommands,
    onAdd: () -> Unit,
    onOpenSound: () -> Unit,
) {
    val aw = Aw.colors
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var askSave by remember { mutableStateOf(false) }
    var askClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val source = state.source
    val heard by remember { PodcastStore.get(context) }.heard.collectAsState()

    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        item(key = "now") { NowPlaying(state, position, commands, onOpenSound) }
        item(key = "queue-header") {
            SectionHeader(
                index = "01",
                title = stringResource(
                    when (source) {
                        Source.MUSIC -> R.string.queue
                        Source.RADIO -> R.string.stations
                        Source.PODCAST -> R.string.podcast_queue
                    },
                ),
                tone = aw.cyan,
                modifier = Modifier.padding(horizontal = 20.dp).padding(top = 24.dp),
            ) {
                if (state.tracks.isNotEmpty()) {
                    Text(
                        if (source == Source.RADIO) state.tracks.size.toString() else listOf(
                            context.resources.getQuantityString(
                                if (source == Source.PODCAST) R.plurals.episode_count else R.plurals.track_count, state.tracks.size, state.tracks.size,
                            ),
                            TimeFormat.span(state.totalDurationMs),
                        ).filter { it.isNotEmpty() }.joinToString("  ·  "),
                        style = Aw.mono, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (state.tracks.isEmpty()) {
            item(key = "empty") {
                EmptyNote(
                    stringResource(R.string.queue_empty_title),
                    stringResource(if (source == Source.PODCAST) R.string.podcast_queue_empty else R.string.queue_empty_text),
                    Modifier.padding(horizontal = 20.dp),
                ) {
                    AwButton(stringResource(if (source == Source.PODCAST) R.string.find_podcasts else R.string.open_library), onAdd, tone = aw.violet)
                }
            }
        } else {
            item(key = "queue-actions") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (source != Source.MUSIC) {
                        // The way back: the music queue is where it was.
                        AwButton(stringResource(R.string.back_to_music), { commands.switchSource(Source.MUSIC) }, Modifier.weight(1f), tone = aw.violet)
                        if (source == Source.PODCAST) {
                            AwButton(stringResource(R.string.add), onAdd, Modifier.weight(0.6f))
                            AwButton(stringResource(R.string.clear), { askClear = true }, Modifier.weight(0.6f))
                        }
                        return@Row
                    }
                    AwButton(stringResource(R.string.add), onAdd, Modifier.weight(1f))
                    AwButton(
                        stringResource(
                            when (state.settings.sortMode) {
                                SortMode.NAME -> R.string.sort_name
                                SortMode.NUMBER -> R.string.sort_number
                                SortMode.ALBUM -> R.string.sort_album
                            },
                        ),
                        { commands.sortQueue(state.settings.sortMode.next()) }, Modifier.weight(1f),
                    )
                    AwButton(stringResource(R.string.save), { askSave = true }, Modifier.weight(1f))
                    AwButton(stringResource(R.string.clear), { askClear = true }, Modifier.weight(1f))
                }
            }
            itemsIndexed(state.tracks, key = { _, t -> t.uri }) { index, track ->
                QueueRow(
                    index = index,
                    track = track,
                    isCurrent = index == state.currentIndex,
                    isPlaying = state.isPlaying,
                    played = when (source) {
                        Source.MUSIC -> state.settings.contentMode == ContentMode.BOOKS && track.uri in state.playedUris
                        Source.PODCAST -> EpisodeUri.id(track.uri) in heard
                        Source.RADIO -> false
                    },
                    onClick = { commands.playIndex(index) },
                    onRemove = if (source == Source.RADIO) null else ({ commands.removeAt(index) }),
                    modifier = Modifier.animateItem(),
                )
            }
            item(key = "bottom-space") { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (askSave) {
        TextInputDialog(
            title = stringResource(R.string.save_playlist),
            label = stringResource(R.string.playlist_name),
            confirm = stringResource(R.string.save),
            onDismiss = { askSave = false },
            onConfirm = { name ->
                askSave = false
                scope.launch {
                    val message = try {
                        PlaylistStore(MusicDatabase.getDatabase(context)).save(name, state.tracks, state.shuffle)
                        resources.getString(R.string.playlist_saved, name)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        resources.getString(R.string.playlist_error)
                    }
                    android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
    if (askClear) {
        ConfirmDialog(
            title = stringResource(R.string.clear_queue_title),
            text = stringResource(R.string.clear_queue_text),
            confirm = stringResource(R.string.clear),
            onDismiss = { askClear = false },
            onConfirm = { askClear = false; commands.clearQueue() },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowPlaying(state: PlayerState, position: () -> PlaybackPosition, commands: PlayerCommands, onOpenSound: () -> Unit) {
    val aw = Aw.colors
    val track = state.current
    val output = rememberOutputInfo()
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Eyebrow(
                if (track != null) {
                    stringResource(R.string.now_playing) + "  ·  %02d / %02d".format(state.currentIndex + 1, state.tracks.size)
                } else {
                    stringResource(R.string.ready)
                },
                Modifier.weight(1f),
            )
            if (state.isLoading) Eyebrow(stringResource(if (state.source == Source.RADIO) R.string.connecting else R.string.loading), color = aw.amber)
            else if (state.isBuffering) Eyebrow(stringResource(R.string.buffering), color = aw.amber)
            else state.importing?.let { Eyebrow(stringResource(R.string.scanning, it), color = aw.violet) }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (track != null) {
                Cover(track.uri, 112.dp, Modifier.size(112.dp).pixelGlow(aw.cyan, aw.glow, 8.dp), seed = track.album.ifBlank { track.folder }, artUrl = track.artUrl)
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    state.streamTitle.ifBlank { track?.title ?: stringResource(R.string.nothing_playing) },
                    style = Aw.title, color = aw.head, maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
                val by = if (state.streamTitle.isNotBlank()) track?.title.orEmpty() else track?.artist.orEmpty()
                if (by.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(by, style = Aw.body, color = aw.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val where = when (state.source) {
                    Source.MUSIC -> track?.album?.ifBlank { null } ?: track?.folder
                    Source.RADIO -> track?.folder
                    Source.PODCAST -> null   // the show is already there as the artist
                }
                if (!where.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(where, style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        state.format?.let { format ->
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FormatText.chips(format).forEach { chip ->
                    ToneChip(chip, if (chip.startsWith("DSD")) aw.amber else aw.cyan)
                }
                FormatText.replayGain(format.replayGainDb).takeIf { it.isNotEmpty() }?.let { ToneChip(it, aw.violet) }
                val path = state.signalPath
                if (path != null) {
                    val tone = when (path.kind) {
                        SignalPath.Kind.BIT_PERFECT -> aw.cyan
                        SignalPath.Kind.DIRECT_PROCESSED -> aw.amber
                        SignalPath.Kind.MIXED -> aw.muted
                    }
                    ToneChip(FormatText.path(path), tone)
                } else {
                    FormatText.output(format).takeIf { it.isNotEmpty() }?.let { ToneChip(it, aw.muted) }
                }
            }
        }
        output.device?.let { device ->
            Spacer(Modifier.height(8.dp))
            Text(
                listOf(device.name, device.summary, output.bluetoothCodec).filter { it.isNotBlank() }.distinct().joinToString("  ·  "),
                style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(16.dp))
        SpectrumView(state.isPlaying, commands)
        Spacer(Modifier.height(12.dp))
        if (state.source == Source.RADIO) LiveClock(position) else SeekBar(track?.uri, position, commands)
        Spacer(Modifier.height(10.dp))
        Transport(state, commands)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val speed = "%.2f×".format(state.speed)
            AwButton(
                speed, onOpenSound, Modifier.weight(1f),
                tone = if (state.speed != 1f) aw.amber else null, enabled = state.source != Source.RADIO,
                contentDescription = stringResource(R.string.speed) + " " + speed,
            )
            val books = state.settings.contentMode == ContentMode.BOOKS
            if (state.source == Source.MUSIC) AwButton(
                stringResource(if (books) R.string.mode_books else R.string.mode_music),
                { commands.setContentMode(if (books) ContentMode.MUSIC else ContentMode.BOOKS) },
                Modifier.weight(1f),
                tone = if (books) aw.violet else null,
            )
            AwButton(
                stringResource(if (state.settings.eq.enabled) R.string.eq_on else R.string.eq_off),
                onOpenSound, Modifier.weight(1f), tone = if (state.settings.eq.enabled) aw.amber else null,
            )
            if (state.source == Source.MUSIC) AwButton(stringResource(R.string.lyrics), { showLyrics = !showLyrics }, Modifier.weight(1f), tone = if (showLyrics) aw.cyan else null)
        }
        if (showLyrics && state.source == Source.MUSIC) {
            Spacer(Modifier.height(12.dp))
            LyricsPanel(track, position)
        }
    }
}

@Composable
private fun LyricsPanel(track: Track?, position: () -> PlaybackPosition) {
    val aw = Aw.colors
    val context = LocalContext.current
    val preview = LocalInspectionMode.current
    // Loading until the loader answers: "No lyrics" only when there are none.
    var loading by remember(track?.uri) { mutableStateOf(!preview && track != null) }
    val lyrics by produceState<Lyrics?>(null, track?.uri) {
        value = if (preview || track == null) null else runCatching { LyricsLoader.load(context, track.uri) }.getOrNull()
        loading = false
    }
    Box(Modifier.fillMaxWidth().border(1.dp, aw.line).padding(horizontal = 14.dp, vertical = 10.dp)) {
        when (val l = lyrics) {
            null -> Text(stringResource(if (loading) R.string.loading else R.string.no_lyrics), style = Aw.small, color = aw.muted)
            is Lyrics.Plain -> Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                Text(l.text, style = Aw.body, color = aw.text)
            }
            is Lyrics.Synced -> {
                // Recomposes when the line changes, not on every position tick.
                val current by remember(l) { derivedStateOf { l.indexAt(position().positionMs) } }
                val list = rememberLazyListState()
                LaunchedEffect(current) { if (current >= 0) list.animateScrollToItem((current - 2).coerceAtLeast(0)) }
                LazyColumn(Modifier.fillMaxWidth().height(240.dp), state = list) {
                    itemsIndexed(l.lines) { i, line ->
                        Text(
                            line.text.ifEmpty { "♪" },
                            style = if (i == current) Aw.bodyStrong else Aw.body,
                            color = when {
                                i == current -> aw.cyan
                                i < current -> aw.muted
                                else -> aw.text
                            },
                            modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpectrumView(isPlaying: Boolean, commands: PlayerCommands) {
    // One buffer filled in place; the frame counter is read only while drawing,
    // so 30 frames a second redraw the canvas without recomposing anything.
    val bands = remember { FloatArray(BANDS).also(commands::readSpectrum) }
    var frame by remember { mutableIntStateOf(0) }
    var wasPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(isPlaying) {
        if (isPlaying) wasPlaying = true
        if (!wasPlaying) return@LaunchedEffect   // idle since launch: nothing to let fall
        // Keep polling briefly after a pause so the bars fall instead of freezing.
        var tail = 45
        while (isActive && (isPlaying || tail-- > 0)) {
            commands.readSpectrum(bands)
            frame++
            delay(33L)
        }
    }
    PixelSpectrum(bands, Modifier.fillMaxWidth().height(64.dp), frame = { frame })
}

@Composable
private fun SeekBar(trackUri: String?, position: () -> PlaybackPosition, commands: PlayerCommands) {
    val aw = Aw.colors
    val resources = LocalResources.current
    // Keyed to the track: a drag or seek started on one track never lands on the next.
    var dragging by remember(trackUri) { mutableStateOf<Float?>(null) }
    // After release, show the target until the player reports a position near it
    // (or a moment has passed), instead of snapping back for a frame or two.
    var pending by remember(trackUri) { mutableStateOf<Long?>(null) }
    val p = position()
    pending?.let { target ->
        if (kotlin.math.abs(p.positionMs - target) < SEEK_SETTLED_MS) SideEffect { pending = null }
    }
    LaunchedEffect(pending) {
        if (pending != null) { delay(SEEK_PENDING_MAX_MS); pending = null }
    }
    val duration = p.durationMs.coerceAtLeast(1L).toFloat()
    val shown = dragging ?: pending?.toFloat() ?: p.positionMs.toFloat()
    PixelSlider(
        value = shown,
        onValueChange = { dragging = it },
        valueRange = 0f..duration,
        onValueChangeFinished = {
            dragging?.let { target ->
                pending = target.toLong()
                commands.seekTo(target.toLong())
            }
            dragging = null
        },
        enabled = p.durationMs > 0L,
        stateDescription = resources.getString(R.string.seek_state, TimeFormat.clock(shown.toLong()), TimeFormat.clock(p.durationMs)),
    )
    Row(Modifier.fillMaxWidth()) {
        Text(TimeFormat.clock(shown.toLong()), style = Aw.mono, color = aw.text)
        Spacer(Modifier.weight(1f))
        Text(TimeFormat.clock(p.durationMs), style = Aw.mono, color = aw.muted)
    }
}

/** Radio has no length and no way back: only how long it has been playing. */
@Composable
private fun LiveClock(position: () -> PlaybackPosition) {
    val aw = Aw.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).pixelGlow(aw.cyan, aw.glow, 5.dp).background(aw.cyan))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.live).uppercase(), style = Aw.eyebrow, color = aw.cyan)
        Spacer(Modifier.weight(1f))
        Text(TimeFormat.clock(position().positionMs), style = Aw.mono, color = aw.text)
    }
}

@Composable
private fun Transport(state: PlayerState, commands: PlayerCommands) {
    val aw = Aw.colors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        val hasTracks = state.tracks.isNotEmpty()
        when (state.source) {
            Source.MUSIC -> Unit
            Source.RADIO -> Spacer(Modifier.size(48.dp))
            Source.PODCAST -> SkipButton(PixelIcons.Rewind, "15", stringResource(R.string.skip_back), hasTracks) {
                commands.skipBy(-PlaybackService.SKIP_BACK_MS)
            }
        }
        if (state.source == Source.MUSIC) SquareIconButton(
            Icons.Outlined.Shuffle, stringResource(R.string.shuffle), { commands.setShuffle(!state.shuffle) },
            tint = if (state.shuffle) aw.cyan else aw.muted,
            // Not by colour alone: an underline when on, and the state for TalkBack.
            modifier = if (state.shuffle) Modifier.activeMark(aw.cyan) else Modifier,
            stateDescription = stringResource(if (state.shuffle) R.string.on else R.string.off),
        )
        SquareIconButton(
            PixelIcons.Previous, stringResource(R.string.action_previous), commands::previous, size = 52.dp, iconSize = 26.dp,
            enabled = hasTracks,
        )
        SquareIconButton(
            if (state.isPlaying) PixelIcons.Pause else PixelIcons.Play,
            stringResource(if (state.isPlaying) R.string.action_pause else R.string.action_play),
            commands::togglePlayPause,
            size = 72.dp, iconSize = 32.dp, outlined = true, glow = aw.cyan,
            enabled = hasTracks,
        )
        SquareIconButton(
            PixelIcons.Next, stringResource(R.string.action_next), commands::next, size = 52.dp, iconSize = 26.dp,
            enabled = hasTracks,
        )
        when (state.source) {
            Source.MUSIC -> Unit
            Source.RADIO -> Spacer(Modifier.size(48.dp))
            Source.PODCAST -> SkipButton(PixelIcons.Forward, "30", stringResource(R.string.skip_forward), hasTracks) {
                commands.skipBy(PlaybackService.SKIP_FORWARD_MS)
            }
        }
        if (state.source == Source.MUSIC) SquareIconButton(
            if (state.settings.repeat == RepeatMode.ONE) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat,
            stringResource(
                when (state.settings.repeat) {
                    RepeatMode.OFF -> R.string.repeat_off
                    RepeatMode.ALL -> R.string.repeat_all
                    RepeatMode.ONE -> R.string.repeat_one
                },
            ),
            commands::cycleRepeat,
            tint = if (state.settings.repeat == RepeatMode.OFF) aw.muted else aw.cyan,
            modifier = if (state.settings.repeat != RepeatMode.OFF) Modifier.activeMark(aw.cyan) else Modifier,
        )
    }
}

@Composable
private fun SkipButton(icon: ImageVector, seconds: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    val aw = Aw.colors
    Column(
        Modifier.size(48.dp).clickable(enabled = enabled, role = Role.Button, onClickLabel = description, onClick = onClick)
            .clearAndSetSemantics { contentDescription = description; role = Role.Button; onClick { onClick(); true } },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        val tint = if (enabled) aw.paper else aw.muted.copy(alpha = 0.4f)
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(seconds, style = Aw.mono, color = tint)
    }
}

@Composable
private fun QueueRow(
    index: Int,
    track: Track,
    isCurrent: Boolean,
    isPlaying: Boolean,
    played: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val aw = Aw.colors
    val nowPlaying = stringResource(if (isPlaying) R.string.now_playing else R.string.paused)
    Box(
        modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick)
            .then(if (isCurrent) Modifier.semantics { stateDescription = nowPlaying } else Modifier),
    ) {
        if (isCurrent) {
            Box(Modifier.align(Alignment.CenterStart).width(2.dp).height(36.dp).pixelGlow(aw.cyan, aw.glow, 4.dp).background(aw.cyan))
        }
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.widthIn(min = 36.dp).padding(end = 8.dp)) {
                if (isCurrent) {
                    Icon(if (isPlaying) PixelIcons.Play else PixelIcons.Pause, null, tint = aw.cyan, modifier = Modifier.size(14.dp))
                } else {
                    Text("%02d".format(index + 1), style = Aw.mono, color = aw.muted, maxLines = 1, softWrap = false)
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    style = if (isCurrent) Aw.bodyStrong else Aw.body,
                    color = when {
                        isCurrent -> aw.head
                        played -> aw.muted
                        else -> aw.text
                    },
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val meta = listOf(track.artist.ifBlank { track.folder }, TimeFormat.span(track.durationMs).takeIf { track.durationMs > 0 }.orEmpty())
                    .filter { it.isNotBlank() }.joinToString("  ·  ")
                if (meta.isNotEmpty()) Text(meta, style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (played) {
                Icon(
                    Icons.Outlined.Check, stringResource(R.string.finished), tint = aw.muted,
                    modifier = Modifier.padding(horizontal = 8.dp).size(16.dp),
                )
            }
            if (onRemove != null) SquareIconButton(
                Icons.Outlined.Close, stringResource(R.string.remove_track, track.title), onRemove,
                size = 48.dp, iconSize = 16.dp, tint = aw.muted,
            )
        }
    }
}

/** A short tone underline under an active toggle, so "on" does not rely on colour alone. */
private fun Modifier.activeMark(tone: Color) = drawBehind {
    val w = 14.dp.toPx()
    drawRect(tone, Offset((size.width - w) / 2, size.height - 3.dp.toPx()), Size(w, 2.dp.toPx()))
}

private const val BANDS = 32
private const val SEEK_SETTLED_MS = 1_500L
private const val SEEK_PENDING_MAX_MS = 1_200L
