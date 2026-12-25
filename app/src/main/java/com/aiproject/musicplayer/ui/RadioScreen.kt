package com.aiproject.musicplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.playback.PlayerCommands
import com.aiproject.musicplayer.playback.PlayerState
import com.aiproject.musicplayer.playback.Source
import com.aiproject.musicplayer.radio.RadioCategory
import com.aiproject.musicplayer.radio.RadioStation
import com.aiproject.musicplayer.radio.RadioStations
import com.aiproject.musicplayer.radio.RadioStore
import com.aiproject.musicplayer.ui.components.ChoiceRow
import com.aiproject.musicplayer.ui.components.Cover
import com.aiproject.musicplayer.ui.components.EmptyNote
import com.aiproject.musicplayer.ui.components.SquareIconButton
import com.aiproject.musicplayer.ui.components.pixelGlow
import com.aiproject.musicplayer.ui.theme.Aw

private enum class RadioFilter(val label: Int, val category: RadioCategory? = null) {
    ALL(R.string.radio_all), FAVOURITES(R.string.radio_favourites),
    CHILL(R.string.radio_chill, RadioCategory.CHILL), HOUSE(R.string.radio_house, RadioCategory.HOUSE),
    BASS(R.string.radio_bass, RadioCategory.BASS), ECLECTIC(R.string.radio_eclectic, RadioCategory.ECLECTIC),
    WORLD(R.string.radio_world, RadioCategory.WORLD),
}

/** What the mini player and the station list say about the running station; null for music and podcasts. */
@Composable
fun liveNote(state: PlayerState): String? = when {
    state.source != Source.RADIO -> null
    state.isLoading -> stringResource(R.string.connecting) + "…"
    !state.isPlaying -> state.current?.folder
    state.isBuffering -> stringResource(R.string.buffering) + "…"
    else -> state.streamTitle.ifBlank { stringResource(R.string.live) }
}

@Composable
fun RadioScreen(state: PlayerState, commands: PlayerCommands) {
    val aw = Aw.colors
    val context = LocalContext.current
    val store = remember { RadioStore.get(context) }
    val favourites by store.favourites.collectAsState()
    var filter by rememberSaveable { mutableStateOf(RadioFilter.ALL) }
    val stations = when (filter) {
        RadioFilter.ALL -> RadioStations.all
        RadioFilter.FAVOURITES -> RadioStations.all.filter { it.id in favourites }
        else -> RadioStations.all.filter { it.category == filter.category }
    }
    val currentId = if (state.source == Source.RADIO) state.current?.let { RadioStation.idOf(it.uri) } else null
    Column(Modifier.fillMaxSize()) {
        ChoiceRow(
            RadioFilter.entries, filter, label = { stringResource(it.label) }, onSelect = { filter = it },
            modifier = Modifier.padding(top = 10.dp, bottom = 6.dp), tone = aw.amber,
        )
        LazyColumn(Modifier.fillMaxSize()) {
            if (stations.isEmpty()) {
                item(key = "empty") {
                    EmptyNote(
                        stringResource(R.string.radio_no_favourites_title), stringResource(R.string.radio_no_favourites_text),
                        Modifier.padding(horizontal = 20.dp),
                    )
                }
            }
            itemsIndexed(stations, key = { _, s -> s.id }) { index, station ->
                val isCurrent = station.id == currentId
                StationRow(
                    station, isCurrent,
                    note = if (isCurrent) liveNote(state) ?: station.genre else station.genre,
                    isPlaying = isCurrent && state.isPlaying,
                    favourite = station.id in favourites,
                    onClick = { if (isCurrent && state.isPlaying) commands.togglePlayPause() else commands.playRadio(stations, index) },
                    onFavourite = { store.toggleFavourite(station.id) },
                )
            }
            item(key = "hint") {
                Text(
                    stringResource(R.string.radio_hint), Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    style = Aw.small, color = aw.muted,
                )
            }
        }
    }
}

@Composable
private fun StationRow(
    station: RadioStation,
    isCurrent: Boolean,
    note: String,
    isPlaying: Boolean,
    favourite: Boolean,
    onClick: () -> Unit,
    onFavourite: () -> Unit,
) {
    val aw = Aw.colors
    val status = stringResource(if (isPlaying) R.string.now_playing else R.string.paused)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onClick)
            .then(if (isCurrent) Modifier.semantics { stateDescription = status } else Modifier),
    ) {
        if (isCurrent) {
            Box(Modifier.align(Alignment.CenterStart).width(2.dp).height(44.dp).pixelGlow(aw.amber, aw.glow, 4.dp).background(aw.amber))
        }
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(null, 44.dp, Modifier.size(44.dp), seed = station.brand)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    station.name, style = if (isCurrent) Aw.bodyStrong else Aw.body, color = if (isCurrent) aw.head else aw.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(note, style = Aw.small, color = if (isPlaying) aw.amber else aw.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            SquareIconButton(
                if (favourite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                stringResource(if (favourite) R.string.favourite_remove else R.string.favourite_add, station.name),
                onFavourite, iconSize = 20.dp, tint = if (favourite) aw.amber else aw.muted,
            )
        }
    }
}
