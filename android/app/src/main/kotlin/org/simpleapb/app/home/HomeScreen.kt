// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.app.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.simpleapb.api.endpoints.LibraryApi.ShelfListLibrary
import org.simpleapb.api.endpoints.LibraryApi.SortListLibrary
import org.simpleapb.api.model.BookSummary
import org.simpleapb.api.model.Recommendation
import org.simpleapb.app.data.MeSession
import org.simpleapb.app.library.OfflineFilter
import org.simpleapb.app.library.downloadedBooks
import org.simpleapb.app.local.LocalShelf
import org.simpleapb.app.ui.LocalConnection
import org.simpleapb.app.ui.Notice
import org.simpleapb.app.ui.OfflineNotice
import org.simpleapb.app.ui.ScreenHeader
import org.simpleapb.app.ui.Shelf
import org.simpleapb.app.ui.TouchTarget
import org.simpleapb.app.ui.errorText
import org.simpleapb.app.update.UpdateBanner
import org.simpleapb.core.data.account.Account
import org.simpleapb.core.data.auth.Outcome
import org.simpleapb.core.data.auth.call
import org.simpleapb.core.data.download.Downloads
import org.simpleapb.core.data.net.Api
import org.simpleapb.core.data.net.ApiFailure
import org.simpleapb.core.data.net.Reachability
import org.simpleapb.core.data.sync.LocalLibrary
import org.simpleapb.core.data.sync.SyncEngine
import org.simpleapb.core.ui.R as UiR

data class HomeState(
    val loaded: Boolean = false,
    val error: ApiFailure? = null,
    val continuing: List<BookSummary> = emptyList(),
    /** Books in [continuing] whose place is saved here but not sent yet. */
    val unsent: Set<String> = emptySet(),
    val recommended: List<Recommendation> = emptyList(),
    val nextUp: List<BookSummary> = emptyList(),
    val recent: List<BookSummary> = emptyList(),
    /** Offline: books downloaded to this device. */
    val downloaded: List<BookSummary> = emptyList(),
    val offline: Boolean = false
) {
    val empty get() =
        loaded && error == null && continuing.isEmpty() && recommended.isEmpty() && nextUp.isEmpty() && recent.isEmpty() && downloaded.isEmpty()
}

/** Home (brief §7.4 screen 2): continue listening, recommended, next in series, recently added. */
@HiltViewModel
class HomeViewModel
@Inject
constructor(
    private val session: MeSession,
    private val local: LocalLibrary,
    private val downloads: Downloads,
    private val reach: Reachability,
    engine: SyncEngine
) : ViewModel() {
    private val _state = MutableStateFlow(HomeState())
    val state: StateFlow<HomeState> = _state.asStateFlow()

    init {
        viewModelScope.launch { engine.changes.collect { if (_state.value.loaded) load() } }
    }

    fun load() = viewModelScope.launch {
        val api = session.api() ?: return@launch
        // Offline (ADR-0059): straight to what this device can play, without waiting on the network.
        if (session.active()?.let { reach.offline(it.id) } == true) {
            offline()
            return@launch
        }
        val lib = api.library
        val r =
            coroutineScope {
                val c = async { call { lib.listLibrary(shelf = ShelfListLibrary.IN_PROGRESS, sort = SortListLibrary.RECENT_PLAYED, limit = ROW) } }
                val n = async { call { lib.listLibrary(shelf = ShelfListLibrary.ALL, sort = SortListLibrary.RECENT_ADDED, limit = ROW) } }
                val f = async { call { lib.listLibrary(shelf = ShelfListLibrary.FINISHED, sort = SortListLibrary.RECENT_PLAYED, limit = 20) } }
                val rec = async { call { api.social.listMyRecommendations() } }
                listOf(c, n, f, rec).awaitAll()
            }
        val failure = r.filterIsInstance<Outcome.Failed>().firstOrNull()?.failure
        if (failure == ApiFailure.Offline) {
            offline()
            return@launch
        }

        @Suppress("UNCHECKED_CAST")
        fun <T> ok(i: Int): T? = (r[i] as? Outcome.Ok<*>)?.value as T?
        val account = session.active() ?: return@launch
        // The place the player will start from: this device's, while it waits to be sent (ADR-0056).
        val (continuing, unsent) = withUnsent(ok<org.simpleapb.api.model.LibraryPage>(0)?.items.orEmpty(), local.unsentPlaces(account.id))
        val recent = ok<org.simpleapb.api.model.LibraryPage>(1)?.items.orEmpty()
        val finished = ok<org.simpleapb.api.model.LibraryPage>(2)?.items.orEmpty()
        // One card per book, newest recommendation first.
        val recs = ok<List<Recommendation>>(3).orEmpty().distinctBy { it.book.id }
        _state.value =
            HomeState(
                loaded = true,
                error = failure,
                continuing = continuing,
                unsent = unsent,
                recommended = recs,
                nextUp = nextInSeries(api, finished),
                recent = recent
            )
    }

    /**
     * Offline: the slim library (ADR-0059). Only books that play now are
     * shown: the downloads, the ones being listened to first, each at this
     * device's newest place. Books in folders have their own shelf.
     */
    private suspend fun offline() {
        val account = session.active() ?: return
        val playable = downloadedBooks(account.id, downloads, local)
        val continuing = OfflineFilter.apply(playable, ShelfListLibrary.IN_PROGRESS, SortListLibrary.RECENT_PLAYED, "", null).take(ROW)
        val (shown, unsent) = withUnsent(continuing, local.unsentPlaces(account.id))
        _state.value =
            HomeState(
                loaded = true,
                offline = true,
                continuing = shown,
                unsent = unsent,
                downloaded = playable.filter { b -> continuing.none { it.id == b.id } }
            )
    }

    /** The next unstarted book in each series the user has finished a book of. */
    private suspend fun nextInSeries(api: Api, finished: List<BookSummary>): List<BookSummary> = coroutineScope {
        finished
            .mapNotNull { it.series }
            .distinctBy { it.id }
            .take(6)
            .map { s -> async { call { api.library.getSeries(s.id) } } }
            .awaitAll()
            .mapNotNull { r ->
                val books = (r as? Outcome.Ok)?.value?.books ?: return@mapNotNull null
                val lastFinished = books.indexOfLast { it.progress?.finishedAt != null }
                books.drop(lastFinished + 1).firstOrNull { it.progress?.finishedAt == null && (it.progress?.positionMs ?: 0) == 0L }
            }
    }

    fun dismiss(bookId: UUID) = viewModelScope.launch {
        val api = session.api() ?: return@launch
        val all = (call { api.social.listMyRecommendations() } as? Outcome.Ok)?.value.orEmpty()
        all.filter { it.book.id == bookId }.forEach { call { api.social.dismissRecommendation(it.id) } }
        _state.update { s -> s.copy(recommended = s.recommended.filter { it.book.id != bookId }) }
    }

    private companion object {
        const val ROW = 12
    }
}

@Composable
fun HomeScreen(
    account: Account,
    onBook: (String) -> Unit,
    onLibrary: (String?) -> Unit,
    onLocalBook: (String) -> Unit,
    onSwitch: () -> Unit,
    onOpenPlayer: () -> Unit,
    onPlaces: () -> Unit
) {
    val vm: HomeViewModel = hiltViewModel()
    val s by vm.state.collectAsStateWithLifecycle()
    val player: org.simpleapb.app.player.PlayerViewModel = hiltViewModel()
    val playing by player.book.collectAsStateWithLifecycle()
    val connection = LocalConnection.current
    LaunchedEffect(account.id, connection.offline) { vm.load() }
    val open = { b: BookSummary -> onBook(b.id.toString()) }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        ScreenHeader(stringResource(UiR.string.home_welcome, account.displayName)) {
            IconButton(onClick = { vm.load() }, modifier = Modifier.heightIn(min = TouchTarget)) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(UiR.string.app_common_refresh))
            }
        }
        // Which server this is, and the way to another (brief §7.4: several servers, one switcher).
        TextButton(onClick = onSwitch, modifier = Modifier.heightIn(min = TouchTarget)) {
            Icon(Icons.Filled.SwapHoriz, contentDescription = null)
            Text(stringResource(UiR.string.app_account_on, account.serverName), modifier = Modifier.padding(start = 8.dp))
        }
        UpdateBanner()
        s.error?.let { Notice(errorText(it)) }
        // The offline bar says it when the app knows; this covers the moment before.
        OfflineNotice(s.offline)
        when {
            !s.loaded -> Text(stringResource(UiR.string.common_loading))
            s.empty && s.offline -> {
                Text(stringResource(UiR.string.app_offline_none))
                LocalShelf(onLocalBook)
            }
            s.empty -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(UiR.string.home_empty_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(UiR.string.home_empty_body))
                }
                LocalShelf(onLocalBook)
            }
            else -> {
                // The book you're on, front and centre (ADR-0051); below it the other
                // books you're listening to, each at its own place (ADR-0056).
                NowListening(s.continuing.firstOrNull(), account.serverUrl, onOpenPlayer)
                val current = playing?.id ?: s.continuing.firstOrNull()?.id?.toString()
                val others = s.continuing.filter { it.id.toString() != current }
                if (others.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(UiR.string.home_your_books),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onPlaces, modifier = Modifier.heightIn(min = TouchTarget)) {
                                Text(stringResource(UiR.string.home_all_places))
                            }
                        }
                        BookPlaces(others.take(4), s.unsent, account.serverUrl, details = false, onOpen = open, onPlay = { b ->
                            player.play(b.id.toString())
                            onOpenPlayer()
                        })
                    }
                }
                if (s.recommended.isNotEmpty()) {
                    val byBook = s.recommended.associateBy { it.book.id }
                    Shelf(stringResource(UiR.string.home_recommended), s.recommended.map { it.book }, account.serverUrl, open) { b ->
                        byBook[b.id]?.let { r ->
                            Text(stringResource(UiR.string.home_recommended_by, r.from.displayName), style = MaterialTheme.typography.bodySmall)
                            r.note?.let { Text("“$it”", style = MaterialTheme.typography.bodySmall, fontStyle = FontStyle.Italic, maxLines = 3) }
                            TextButton(onClick = { vm.dismiss(b.id) }, modifier = Modifier.heightIn(min = TouchTarget)) {
                                Text(stringResource(UiR.string.home_dismiss))
                            }
                        }
                    }
                }
                LocalShelf(onLocalBook)
                if (s.downloaded.isNotEmpty()) Shelf(stringResource(UiR.string.app_library_view_downloaded), s.downloaded, account.serverUrl, open)
                if (s.nextUp.isNotEmpty()) Shelf(stringResource(UiR.string.home_next_in_series), s.nextUp, account.serverUrl, open)
                if (s.recent.isNotEmpty()) {
                    Shelf(stringResource(UiR.string.home_recently_added), s.recent, account.serverUrl, open, onSeeAll = { onLibrary(null) })
                }
                OutlinedButton(onClick = { onLibrary(null) }, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
                    Text(stringResource(UiR.string.home_browse_library))
                }
            }
        }
    }
}
