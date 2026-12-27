package com.scrollcast.radio.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.scrollcast.radio.data.Station
import com.scrollcast.radio.playback.QueueMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
fun FeedScreen(
    vm: FeedViewModel,
    onOpenSettings: () -> Unit,
) {
    val state by vm.player.collectAsStateWithLifecycle()
    val loading by vm.feedLoading.collectAsStateWithLifecycle()
    val error by vm.feedError.collectAsStateWithLifecycle()
    val mood by vm.mood.collectAsStateWithLifecycle()
    var moodDialogOpen by rememberSaveable { mutableStateOf(false) }

    // The top bar sits above the pager, not over it, and comes first: screen readers that go by
    // tree order (Jieshuo) otherwise never reach it and scroll the pager instead.
    Column(Modifier.fillMaxSize().semantics { paneTitle = "Station feed" }) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding()
                .padding(start = 16.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { moodDialogOpen = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(
                        mood?.let { "Mood: $it" } ?: "Tell us your mood",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(56.dp)) {
                Icon(Icons.Filled.Settings, contentDescription = "Settings")
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                // Still switching back from the favorites feed.
                state.queue != QueueMode.Feed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
                state.stations.isEmpty() -> EmptyFeed(
                    loading = loading,
                    error = error,
                    onRetry = vm::retry,
                    onClearMood = if (mood != null) ({ vm.setMood(null) }) else null,
                )
                else -> StationPager(vm, state)
            }
        }
    }

    if (moodDialogOpen) {
        MoodDialog(
            current = mood,
            onPlay = { moodDialogOpen = false; vm.setMood(it) },
            onClear = { moodDialogOpen = false; vm.setMood(null) },
            onDismiss = { moodDialogOpen = false },
        )
    }
}

/**
 * Full-screen vertical pager over whatever the player is playing (the discovery feed or the
 * favorites feed). Swipes drive the player; the player (headset, auto-skip) drives the pager.
 */
@Composable
fun StationPager(vm: FeedViewModel, state: PlayerUiState) {
    val favoriteIds by vm.favoriteIds.collectAsStateWithLifecycle()
    val sources by vm.feedSources.collectAsStateWithLifecycle()
    val castState by vm.castState.collectAsStateWithLifecycle()
    val castDevice = castState.deviceName
    val context = LocalContext.current
    var castDialogOpen by rememberSaveable { mutableStateOf(false) }
    var shareTarget by remember { mutableStateOf<Station?>(null) }
    var identifyPrompt by remember { mutableStateOf<IdentifyPrompt?>(null) }
    val identify = { anyway: Boolean ->
        // While casting, the sound is in the room whatever the phone is plugged into.
        if (!anyway && castDevice == null && SongId.playsToHeadphones(context)) {
            identifyPrompt = IdentifyPrompt.Headphones
        } else {
            vm.ensurePlaying()
            if (!SongId.open(context)) identifyPrompt = IdentifyPrompt.NoApp
        }
    }
    val pagerState = rememberPagerState(initialPage = state.currentIndex) { state.stations.size }

    val playerIndex by rememberUpdatedState(state.currentIndex)
    LaunchedEffect(pagerState) {
        // Starts from the pager's page, so a player that has moved on since is caught up with.
        val sync = PagerSync(page = pagerState.settledPage, index = pagerState.settledPage)
        snapshotFlow { Triple(pagerState.isScrollInProgress, pagerState.settledPage, playerIndex) }
            .collect { (scrolling, page, index) ->
                if (scrolling) return@collect
                when (val move = sync.atRest(page, index)) {
                    is PagerSync.Move.Player -> vm.onPageSettled(move.page)
                    is PagerSync.Move.Pager -> try {
                        // Later moves wait until this one is done.
                        pagerState.animateScrollToPage(move.page)
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        // Otherwise a finger took over the pager; where it stops is a swipe.
                    }
                    null -> Unit
                }
            }
    }

    VerticalPager(
        state = pagerState,
        // Position + id: a narrow feed that loops can hold the same station more than once.
        key = { page -> "$page:${state.stations.getOrNull(page)?.uuid}" },
        beyondViewportPageCount = 1,
        modifier = Modifier.fillMaxSize().semantics {
            // Hide the pager's scroll range from screen readers. Otherwise Jieshuo, on swiping
            // past the last button of a page, scrolls to the next station instead of stopping.
            // Stations still change by two-finger swipe (plain touch), the Next/Previous custom
            // actions and headset keys. Outer modifier, so it overrides the pager's own value.
            verticalScrollAxisRange = ScrollAxisRange(value = { 0f }, maxValue = { 0f })
        },
    ) { page ->
        val station = state.stations[page]
        val isCurrent = page == state.currentIndex
        StationPage(
            station = station,
            source = vm.sourceName(station, sources),
            status = when {
                !isCurrent -> PlayStatus.Paused
                state.hasError -> PlayStatus.Failed
                state.isBuffering -> PlayStatus.Loading
                state.isPlaying -> PlayStatus.Playing
                else -> PlayStatus.Paused
            },
            castDevice = castDevice,
            isFavorite = station.uuid in favoriteIds,
            onTogglePlay = vm::togglePlay,
            onNext = vm::next,
            onPrevious = vm::previous,
            onToggleFavorite = { vm.toggleFavorite(station) },
            onShare = { shareTarget = station },
            onShareApp = { shareText(context, vm.appShareText(station)) },
            onShareDirect = { shareText(context, vm.directShareText(station)) },
            onIdentify = { identify(false) },
            onCast = { castDialogOpen = true },
        )
    }

    if (castDialogOpen) CastDialog(vm, onDismiss = { castDialogOpen = false })

    when (identifyPrompt) {
        IdentifyPrompt.Headphones -> AlertDialog(
            onDismissRequest = { identifyPrompt = null },
            title = { Text("Identify song") },
            text = {
                Text(
                    "Song recognition apps listen through the microphone, so they can't hear " +
                        "headphones. Play through the phone's speaker, then try again.",
                )
            },
            confirmButton = {
                TextButton(onClick = { identifyPrompt = null; identify(true) }) { Text("Try anyway") }
            },
            dismissButton = { TextButton(onClick = { identifyPrompt = null }) { Text("Cancel") } },
        )
        IdentifyPrompt.NoApp -> AlertDialog(
            onDismissRequest = { identifyPrompt = null },
            title = { Text("Identify song") },
            text = { Text("To find out what's playing, install Shazam. It's free.") },
            confirmButton = {
                TextButton(onClick = { identifyPrompt = null; SongId.getShazam(context) }) { Text("Get Shazam") }
            },
            dismissButton = { TextButton(onClick = { identifyPrompt = null }) { Text("Cancel") } },
        )
        null -> {}
    }

    shareTarget?.let { station ->
        ShareDialog(
            station = station,
            onDismiss = { shareTarget = null },
            onShareApp = { shareTarget = null; shareText(context, vm.appShareText(station)) },
            onShareDirect = { shareTarget = null; shareText(context, vm.directShareText(station)) },
        )
    }
}

private enum class IdentifyPrompt { Headphones, NoApp }

enum class PlayStatus(val spoken: String) {
    Playing("Playing"), Paused("Paused"), Loading("Loading"), Failed("Not responding")
}

@Composable
private fun StationPage(
    station: Station,
    /** The provider's name, shown when the feed mixes several; null otherwise. */
    source: String?,
    status: PlayStatus,
    /** The TV or speaker stations play on; null for the phone itself. */
    castDevice: String?,
    isFavorite: Boolean,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleFavorite: () -> Unit,
    onShare: () -> Unit,
    onShareApp: () -> Unit,
    onShareDirect: () -> Unit,
    onIdentify: () -> Unit,
    onCast: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        // The station itself: one TalkBack stop that reads the station, its state and offers
        // every action, so the feed is usable without hunting for buttons.
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clickable(
                    onClickLabel = if (status == PlayStatus.Playing) "Pause" else "Play",
                    role = Role.Button,
                    onClick = onTogglePlay,
                )
                .semantics(mergeDescendants = true) {
                    stateDescription = if (castDevice == null) status.spoken else "${status.spoken}, on $castDevice"
                    customActions = listOf(
                        CustomAccessibilityAction("Next station") { onNext(); true },
                        CustomAccessibilityAction("Previous station") { onPrevious(); true },
                        CustomAccessibilityAction(if (isFavorite) "Remove from favorites" else "Add to favorites") {
                            onToggleFavorite(); true
                        },
                        CustomAccessibilityAction("Share app link") { onShareApp(); true },
                        CustomAccessibilityAction("Share stream link") { onShareDirect(); true },
                        CustomAccessibilityAction("Identify song") { onIdentify(); true },
                        CustomAccessibilityAction("Cast to a device") { onCast(); true },
                    )
                },
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                station.displayName,
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = colors.onBackground,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (station.placeLine.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(station.placeLine, style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
            }
            if (station.genreLine.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    station.genreLine,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (source != null) {
                Spacer(Modifier.height(6.dp))
                Text("From $source", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (castDevice != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "On $castDevice",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primary,
                    // Screen readers already hear this as part of the station's state.
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            Spacer(Modifier.height(40.dp))
            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                when (status) {
                    PlayStatus.Loading -> CircularProgressIndicator(color = colors.primary)
                    PlayStatus.Playing -> Icon(PauseIcon, null, Modifier.size(64.dp), tint = colors.onBackground)
                    PlayStatus.Paused -> Icon(Icons.Filled.PlayArrow, null, Modifier.size(64.dp), tint = colors.onBackground)
                    PlayStatus.Failed -> Text("Not responding", color = colors.error, textAlign = TextAlign.Center)
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            IconButton(onClick = onToggleFavorite, modifier = Modifier.size(64.dp)) {
                Icon(
                    if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = if (isFavorite) "Remove from favorites" else "Add to favorites",
                    tint = if (isFavorite) colors.primary else colors.onBackground,
                    modifier = Modifier.size(32.dp),
                )
            }
            IconButton(onClick = onShare, modifier = Modifier.size(64.dp)) {
                Icon(Icons.Filled.Share, contentDescription = "Share", modifier = Modifier.size(32.dp))
            }
            IconButton(onClick = onIdentify, modifier = Modifier.size(64.dp)) {
                Icon(MusicNoteIcon, contentDescription = "Identify song", modifier = Modifier.size(32.dp))
            }
            IconButton(onClick = onCast, modifier = Modifier.size(64.dp)) {
                Icon(
                    CastIcon,
                    contentDescription = if (castDevice == null) "Cast to a device" else "Casting to $castDevice",
                    tint = if (castDevice == null) colors.onBackground else colors.primary,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
    }
}

/** Free-text mood: a language, a country, a genre or any mix, e.g. "romantic hindi". */
@Composable
private fun MoodDialog(
    current: String?,
    onPlay: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Always starts empty: a new mood, not an edit of the old one.
    var text by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val submit = { if (text.isNotBlank()) onPlay(text) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tell us your mood") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Mood") },
                    supportingText = {
                        Text(current?.let { "Now: $it. For example: hindi, romantic, hip hop" }
                            ?: "For example: hindi, romantic, hip hop")
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                if (current != null) {
                    OutlinedButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear mood")
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = submit, enabled = text.isNotBlank()) { Text("Play") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun EmptyFeed(loading: Boolean, error: String?, onRetry: () -> Unit, onClearMood: (() -> Unit)?) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (error != null && !loading) {
            Text(
                error,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = onRetry) { Text("Try again") }
            if (onClearMood != null) {
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onClearMood) { Text("Clear mood") }
            }
        } else {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(24.dp))
            Text(
                "Tuning in…",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun ShareDialog(
    station: Station,
    onDismiss: () -> Unit,
    onShareApp: () -> Unit,
    onShareDirect: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share ${station.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onShareApp, modifier = Modifier.fillMaxWidth()) {
                    Text("App link")
                }
                Text(
                    "Opens this station in Scroll Cast Radio, or plays it in the browser.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = onShareDirect, modifier = Modifier.fillMaxWidth()) {
                    Text("Stream link")
                }
                Text(
                    "The station's direct stream address, for any player.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Invisible live region: whenever the view model announces something (a new station, a
 * favorite toggled, a skipped dead stream) TalkBack speaks it without moving focus.
 */
@Composable
fun AnnouncementRegion(vm: FeedViewModel, modifier: Modifier = Modifier) {
    val announcement by vm.announcement.collectAsStateWithLifecycle()
    // Alternate a zero-width space so identical consecutive messages still count as a change.
    val text = announcement.text + if (announcement.id % 2 == 0L) "" else "​"
    Box(
        modifier
            .requiredSize(1.dp)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = text
            }
    )
}

fun shareText(context: Context, text: String, title: String = "Share station") {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, title))
}
