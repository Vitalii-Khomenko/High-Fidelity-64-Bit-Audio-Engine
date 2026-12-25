package com.aiproject.musicplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.playback.PlaybackPosition
import com.aiproject.musicplayer.playback.PlaybackService
import com.aiproject.musicplayer.playback.PlayerCommands
import com.aiproject.musicplayer.playback.PlayerState
import com.aiproject.musicplayer.playback.Source
import com.aiproject.musicplayer.playback.TimeFormat
import com.aiproject.musicplayer.ui.components.Cover
import com.aiproject.musicplayer.ui.components.LogoMark
import com.aiproject.musicplayer.ui.components.PixelIcons
import com.aiproject.musicplayer.ui.components.SquareIconButton
import com.aiproject.musicplayer.ui.components.inkBackground
import com.aiproject.musicplayer.ui.components.pixelGlow
import com.aiproject.musicplayer.ui.theme.Aw
import com.aiproject.musicplayer.ui.theme.HiFiTheme
import com.aiproject.musicplayer.ui.theme.ThemeMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class Tab(val label: Int) {
    PLAYER(R.string.tab_player), LIBRARY(R.string.tab_library), RADIO(R.string.tab_radio), PODCASTS(R.string.tab_podcasts),
    SOUND(R.string.tab_sound),
    /** Opened from the gear in the header, not from the bottom bar. */
    SETTINGS(R.string.tab_settings),
}

@Composable
fun HiFiApp(
    service: PlaybackService?,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    playerRequests: Int = 0,
    keepScreenOn: Boolean = false,
    onKeepScreenOnChange: (Boolean) -> Unit = {},
    onShareErrorLog: () -> Unit = {},
) {
    HiFiTheme(themeMode) {
        val aw = Aw.colors
        if (service == null) {
            Box(Modifier.fillMaxSize().inkBackground(aw)) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    LogoMark(size = 40.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.starting_engine).uppercase(), style = Aw.eyebrow, color = aw.muted)
                }
            }
            return@HiFiTheme
        }
        val state by service.state.collectAsState()
        // Read through a lambda: a position tick then recomposes only what shows it
        // (seek bar, lyrics, mini player), not the whole screen.
        val positionState = service.position.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(service) {
            service.messages.collect { snackbar.showSnackbar(it) }
        }
        AppContent(
            state, { positionState.value }, service, snackbar, themeMode, onThemeModeChange,
            playerRequests = playerRequests, keepScreenOn = keepScreenOn, onKeepScreenOnChange = onKeepScreenOnChange,
            onShareErrorLog = onShareErrorLog,
        )
    }
}

/** The whole UI for a given state; separate from the service for previews and screenshots. */
@Composable
fun AppContent(
    state: PlayerState,
    position: () -> PlaybackPosition,
    commands: PlayerCommands,
    snackbar: SnackbarHostState,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    initialTab: Tab = Tab.PLAYER,
    /** Raised when files were opened from another app: show the player. */
    playerRequests: Int = 0,
    keepScreenOn: Boolean = false,
    onKeepScreenOnChange: (Boolean) -> Unit = {},
    onShareErrorLog: () -> Unit = {},
) {
    val aw = Aw.colors
    val scope = rememberCoroutineScope()
    val tabStates = rememberSaveableStateHolder()
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    LaunchedEffect(playerRequests) { if (playerRequests > 0) tab = Tab.PLAYER }
    BackHandler(enabled = tab != Tab.PLAYER) { tab = Tab.PLAYER }
    Box(Modifier.fillMaxSize().inkBackground(aw)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Header(
                state = state,
                onThemeToggle = { onThemeModeChange(themeMode.next()) },
                onSleepTimerClick = { tab = Tab.SETTINGS },
                settingsOpen = tab == Tab.SETTINGS,
                onSettingsClick = { tab = if (tab == Tab.SETTINGS) Tab.PLAYER else Tab.SETTINGS },
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // A tab is found as it was left (search, open show, scroll position);
                // only the player always opens at the top.
                if (tab != Tab.PLAYER) tabStates.SaveableStateProvider(tab) {
                    when (tab) {
                        Tab.LIBRARY -> LibraryScreen(state, commands, onPlayed = { tab = Tab.PLAYER })
                        Tab.RADIO -> RadioScreen(state, commands)
                        Tab.PODCASTS -> PodcastScreen(state, commands, onMessage = { scope.launch { snackbar.showSnackbar(it) } })
                        Tab.SOUND -> SoundScreen(state, commands)
                        else -> SettingsScreen(state, commands, themeMode, onThemeModeChange, keepScreenOn, onKeepScreenOnChange, onShareErrorLog)
                    }
                } else {
                    PlayerScreen(
                        state, position, commands,
                        onAdd = { tab = if (state.source == Source.PODCAST) Tab.PODCASTS else Tab.LIBRARY },
                        onOpenSound = { tab = Tab.SOUND },
                    )
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
            if (tab != Tab.PLAYER && state.current != null) {
                MiniPlayer(state, position, onClick = { tab = Tab.PLAYER }, onToggle = commands::togglePlayPause)
            }
            BottomTabs(tab) { tab = it }
        }
    }
}

@Composable
private fun Header(
    state: PlayerState,
    onThemeToggle: () -> Unit,
    onSleepTimerClick: () -> Unit,
    settingsOpen: Boolean,
    onSettingsClick: () -> Unit,
) {
    val aw = Aw.colors
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LogoMark(size = 24.dp)
        Spacer(Modifier.width(10.dp))
        Text("HiFi Player", style = Aw.wordmark, color = aw.paper, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.width(1.dp).height(14.dp).background(aw.line))
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.header_tag).uppercase(), Modifier.weight(1f), style = Aw.eyebrow, color = aw.muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (state.sleepTimerEndsAt > 0L) {
            SleepChip(state.sleepTimerEndsAt, onSleepTimerClick)
            Spacer(Modifier.width(6.dp))
        }
        SquareIconButton(PixelIcons.Theme, stringResource(R.string.toggle_theme), onThemeToggle, size = 40.dp, iconSize = 14.dp, outlined = true)
        Spacer(Modifier.width(6.dp))
        SquareIconButton(
            Icons.Outlined.Settings, stringResource(R.string.tab_settings), onSettingsClick, size = 40.dp, iconSize = 18.dp,
            outlined = true, glow = if (settingsOpen) aw.cyan else null,
        )
    }
}

@Composable
private fun SleepChip(endsAt: Long, onClick: () -> Unit) {
    val aw = Aw.colors
    var left by remember { mutableLongStateOf(0L) }
    LaunchedEffect(endsAt) {
        while (true) {
            left = (endsAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    Box(
        Modifier.border(1.dp, aw.amber.copy(alpha = 0.6f)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text("ZZ ${TimeFormat.clock(left)}", style = Aw.navLabel, color = aw.amber)
    }
}

@Composable
private fun MiniClock(position: () -> PlaybackPosition) {
    val p = position()
    val length = if (p.durationMs > 0L) " / ${TimeFormat.clock(p.durationMs)}" else ""
    Text(TimeFormat.clock(p.positionMs) + length, style = Aw.mono, color = Aw.colors.muted)
}

@Composable
private fun MiniPlayer(state: PlayerState, position: () -> PlaybackPosition, onClick: () -> Unit, onToggle: () -> Unit) {
    val aw = Aw.colors
    Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(aw.line))
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.current?.let { Cover(it.uri, 40.dp, Modifier.size(40.dp), seed = it.album.ifBlank { it.folder }, artUrl = it.artUrl) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(state.current?.title.orEmpty(), style = Aw.bodyStrong, color = aw.paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val note = liveNote(state)
                if (note != null) Text(note, style = Aw.small, color = aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                else MiniClock(position)
            }
            SquareIconButton(
                if (state.isPlaying) PixelIcons.Pause else PixelIcons.Play,
                stringResource(if (state.isPlaying) R.string.action_pause else R.string.action_play),
                onToggle,
            )
        }
    }
}

@Composable
private fun BottomTabs(selected: Tab, onSelect: (Tab) -> Unit) {
    val aw = Aw.colors
    val tones = mapOf(Tab.PLAYER to aw.cyan, Tab.LIBRARY to aw.violet, Tab.RADIO to aw.amber, Tab.PODCASTS to aw.violet, Tab.SOUND to aw.cyan)
    Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(aw.line))
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            tones.keys.forEach { tab ->
                val isSelected = tab == selected
                val tone = tones.getValue(tab)
                Column(
                    Modifier
                        .weight(1f)
                        .selectable(selected = isSelected, role = Role.Tab) { onSelect(tab) }
                        .padding(vertical = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .then(if (isSelected) Modifier.pixelGlow(tone, aw.glow, 5.dp) else Modifier)
                            .background(if (isSelected) tone else Color.Transparent)
                            .border(1.dp, if (isSelected) tone else aw.muted.copy(alpha = 0.5f)),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(tab.label).uppercase(),
                        // Five labels share the width: tighter than other labels, not smaller.
                        style = Aw.navLabel.copy(letterSpacing = 0.02.em),
                        color = if (isSelected) aw.paper else aw.muted,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
