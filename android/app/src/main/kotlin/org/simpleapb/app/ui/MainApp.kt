// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.app.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable
import org.simpleapb.app.Preset
import org.simpleapb.app.book.BookScreen
import org.simpleapb.app.book.EditBookScreen
import org.simpleapb.app.downloads.DownloadsScreen
import org.simpleapb.app.home.HomeScreen
import org.simpleapb.app.home.PlacesScreen
import org.simpleapb.app.library.LibraryScreen
import org.simpleapb.app.library.PersonKind
import org.simpleapb.app.library.PersonScreen
import org.simpleapb.app.local.DeviceHome
import org.simpleapb.app.local.DeviceLibrary
import org.simpleapb.app.local.DeviceSettings
import org.simpleapb.app.local.FoldersScreen
import org.simpleapb.app.local.LocalBookScreen
import org.simpleapb.app.player.CarDetector
import org.simpleapb.app.player.CarModeScreen
import org.simpleapb.app.player.ConflictDialog
import org.simpleapb.app.player.MiniPlayer
import org.simpleapb.app.player.PlayerScreen
import org.simpleapb.app.player.PlayerViewModel
import org.simpleapb.app.player.clock
import org.simpleapb.app.push.NotificationsScreen
import org.simpleapb.app.settings.AccountsScreen
import org.simpleapb.app.settings.EnrollRequiredScreen
import org.simpleapb.app.settings.PlaybackSettingsScreen
import org.simpleapb.app.settings.SecurityScreen
import org.simpleapb.app.settings.SettingsScreen
import org.simpleapb.app.stats.StatsScreen
import org.simpleapb.core.data.account.Account
import org.simpleapb.core.data.download.DownloadState
import org.simpleapb.core.data.net.ApiFailure
import org.simpleapb.core.player.PlayerEvent
import org.simpleapb.core.ui.LocalEink
import org.simpleapb.core.ui.R as UiR

@Serializable private object HomeRoute

@Serializable private data class LibraryRoute(val shelf: String? = null, val tag: String? = null, val tagName: String? = null)

@Serializable private object DownloadsRoute

@Serializable private object StatsRoute

@Serializable private object PlacesRoute

@Serializable private object SettingsRoute

@Serializable private data class BookRoute(val id: String)

@Serializable private data class EditBookRoute(val id: String)

@Serializable private data class PersonRoute(val kind: PersonKind, val id: String)

@Serializable private object PlayerRoute

@Serializable private object CarModeRoute

@Serializable private object PlaybackSettingsRoute

@Serializable private object SecurityRoute

@Serializable private object AccountsRoute

@Serializable private data class LocalBookRoute(val id: String)

@Serializable private object FoldersRoute

@Serializable private object NotificationsRoute

private enum class Tab(val route: Any, val icon: ImageVector, val label: Int) {
    HOME(HomeRoute, Icons.Filled.Home, UiR.string.nav_home),
    LIBRARY(LibraryRoute(), Icons.AutoMirrored.Filled.LibraryBooks, UiR.string.nav_library),
    DOWNLOADS(DownloadsRoute, Icons.Filled.Download, UiR.string.app_nav_downloads),
    STATS(StatsRoute, Icons.Filled.BarChart, UiR.string.nav_stats),
    SETTINGS(SettingsRoute, Icons.Filled.Settings, UiR.string.nav_settings);

    fun matches(d: NavDestination?): Boolean = when (this) {
        HOME -> d?.hasRoute<HomeRoute>() == true
        LIBRARY -> d?.hasRoute<LibraryRoute>() == true
        DOWNLOADS -> d?.hasRoute<DownloadsRoute>() == true
        STATS -> d?.hasRoute<StatsRoute>() == true
        SETTINGS -> d?.hasRoute<SettingsRoute>() == true
    }
}

/** Tabs with no server signed in: what works with the books on this device alone (ADR-0059). */
private val DeviceTabs = listOf(Tab.HOME, Tab.LIBRARY, Tab.SETTINGS)

/**
 * The app: tabs, screens, the mini player, the conflict prompt and player
 * notices. With no [account] it is the same app with the books on this
 * device (ADR-0059); a server adds its library next to them.
 */
@Composable
fun MainApp(app: AppViewModel, account: Account?, accounts: List<Account>, snackbar: SnackbarHostState) {
    val me by app.me.collectAsStateWithLifecycle()
    val m = me
    if (account != null && m != null && m.totpRequired && !m.totpEnabled) {
        EnrollRequiredScreen(app, account)
        return
    }
    val connection = rememberConnection(account)
    val currentConnection by rememberUpdatedState(connection)
    val tabs = if (account == null) DeviceTabs else Tab.entries
    val nav = rememberNavController()
    val player: PlayerViewModel = hiltViewModel()
    val eink = LocalEink.current
    val entry by nav.currentBackStackEntryAsState()
    val destination = entry?.destination
    val onPlayer = destination?.hasRoute<PlayerRoute>() == true
    val onCar = destination?.hasRoute<CarModeRoute>() == true
    val openPlayer by app.openPlayer.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val res = LocalResources.current
    // The tab stays lit while the user is on a page opened from it.
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    val lit = tabs.firstOrNull { it.matches(destination) } ?: tab.takeIf { it in tabs } ?: Tab.HOME
    LaunchedEffect(lit) { tab = lit }

    var switching by rememberSaveable { mutableStateOf(false) }
    val openBookId by app.openBook.collectAsStateWithLifecycle()
    LaunchedEffect(openBookId) {
        openBookId?.let {
            nav.navigate(BookRoute(it))
            app.bookOpened()
        }
    }
    LaunchedEffect(openPlayer) {
        if (openPlayer) {
            if (!onPlayer) nav.navigate(PlayerRoute) { launchSingleTop = true }
            app.playerOpened()
        }
    }
    LaunchedEffect(Unit) {
        player.events.collect { e ->
            val text =
                when (e) {
                    is PlayerEvent.Bookmarked -> res.getString(UiR.string.app_player_bookmark_added, clock(e.positionMs))
                    PlayerEvent.SleepExtended -> res.getString(UiR.string.app_player_sleep_extended)
                    PlayerEvent.PlaybackFailed -> res.getString(UiR.string.player_error_playback)
                    is PlayerEvent.LoadFailed ->
                        // Offline (ADR-0059): a book that only streams needs the server.
                        if (e.failure == ApiFailure.Offline && currentConnection.offline) {
                            res.getString(
                                if (currentConnection ==
                                    Connection.OfflineMode
                                ) {
                                    UiR.string.app_offline_needs_server_manual
                                } else {
                                    UiR.string.app_offline_needs_server
                                }
                            )
                        } else {
                            errorMessage(context, e.failure)
                        }
                    is PlayerEvent.BookmarkFailed -> errorMessage(context, e.failure)
                }
            snackbar.showSnackbar(text)
        }
    }

    // Car mode opens by itself when a car's Bluetooth connects, if the user asked for it.
    val playerSettings by player.settings.collectAsStateWithLifecycle()
    if (playerSettings.carModeAuto) {
        DisposableEffect(Unit) {
            val detector = CarDetector(context) { nav.navigate(CarModeRoute) { launchSingleTop = true } }
            detector.start()
            onDispose { detector.stop() }
        }
    }

    val openBook = { id: String -> nav.navigate(BookRoute(id)) }
    val openPerson = { k: PersonKind, id: String -> nav.navigate(PersonRoute(k, id)) }
    val showPlayer = { nav.navigate(PlayerRoute) { launchSingleTop = true } }
    val back: () -> Unit = { nav.popBackStack() }

    val downloads by app.downloads.collectAsStateWithLifecycle()
    val downloaded =
        remember(downloads, account?.id) {
            downloads.filter { it.accountId == account?.id && it.state == DownloadState.DONE }.map { it.bookId }.toSet()
        }
    val openLocalBook = { id: String -> nav.navigate(LocalBookRoute(id)) }
    CompositionLocalProvider(LocalDownloaded provides downloaded, LocalConnection provides connection) {
        Column(Modifier.fillMaxSize()) {
            if (account != null && !onPlayer && !onCar) OfflineBar(account, connection)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                NavHost(
                    navController = nav,
                    startDestination = HomeRoute,
                    // E-ink: no animation at all (brief §11).
                    enterTransition = { if (eink) EnterTransition.None else fadeIn() },
                    exitTransition = { if (eink) ExitTransition.None else fadeOut() }
                ) {
                    composable<HomeRoute> {
                        if (account == null) {
                            DeviceHome(onBook = openLocalBook, onFolders = { nav.navigate(FoldersRoute) }, onConnect = app::startAdding)
                        } else {
                            HomeScreen(
                                account,
                                onBook = openBook,
                                onLibrary = { shelf -> nav.navigate(LibraryRoute(shelf = shelf)) },
                                onLocalBook = openLocalBook,
                                onSwitch = { switching = true },
                                onOpenPlayer = showPlayer,
                                onPlaces = { nav.navigate(PlacesRoute) }
                            )
                        }
                    }
                    composable<LibraryRoute> { e ->
                        val r = e.toRoute<LibraryRoute>()
                        if (account == null) {
                            DeviceLibrary(onBook = openLocalBook, onFolders = { nav.navigate(FoldersRoute) })
                        } else {
                            LibraryScreen(account, r.shelf, r.tag, r.tagName, onBook = openBook, onPerson = openPerson, onLocalBook = openLocalBook)
                        }
                    }
                    composable<DownloadsRoute> { account?.let { DownloadsScreen(it, onBook = openBook) } }
                    composable<PlacesRoute> {
                        account?.let {
                            PlacesScreen(it, onBook = openBook, onPlay = { id ->
                                player.play(id)
                                showPlayer()
                            })
                        }
                    }
                    composable<StatsRoute> {
                        account?.let { StatsScreen(it, onBook = openBook, onAuthor = { a -> openPerson(PersonKind.AUTHOR, a) }) }
                    }
                    composable<SettingsRoute> {
                        if (account == null) {
                            DeviceSettings(
                                app,
                                onFolders = { nav.navigate(FoldersRoute) },
                                onPlayback = { nav.navigate(PlaybackSettingsRoute) },
                                onConnect = app::startAdding
                            )
                        } else {
                            SettingsScreen(
                                account,
                                onPlayback = { nav.navigate(PlaybackSettingsRoute) },
                                onSecurity = { nav.navigate(SecurityRoute) },
                                onAccounts = { nav.navigate(AccountsRoute) },
                                onSignOut = { app.signOut(account) },
                                onFolders = { nav.navigate(FoldersRoute) },
                                onNotifications = { nav.navigate(NotificationsRoute) },
                                onPlaces = { nav.navigate(PlacesRoute) }
                            )
                        }
                    }
                    composable<BookRoute> { e ->
                        val id = e.toRoute<BookRoute>().id
                        if (account == null) return@composable
                        BookScreen(
                            account,
                            id,
                            onBack = back,
                            onPlayer = showPlayer,
                            onPerson = openPerson,
                            onGenre = { t -> nav.navigate(LibraryRoute(tag = t.id.toString(), tagName = t.name)) },
                            onEdit = { nav.navigate(EditBookRoute(id)) }
                        )
                    }
                    composable<EditBookRoute> { e -> EditBookScreen(e.toRoute<EditBookRoute>().id, onDone = back) }
                    composable<PersonRoute> { e ->
                        val r = e.toRoute<PersonRoute>()
                        account?.let { PersonScreen(it, r.kind, r.id, onBack = back, onBook = openBook) }
                    }
                    composable<PlayerRoute> {
                        PlayerScreen(player, onClose = back, onCarMode = { nav.navigate(CarModeRoute) { launchSingleTop = true } })
                    }
                    composable<CarModeRoute> { CarModeScreen(player, onClose = back) }
                    composable<PlaybackSettingsRoute> { PlaybackSettingsScreen(onBack = back) }
                    composable<SecurityRoute> { SecurityScreen(onBack = back) }
                    composable<LocalBookRoute> { e -> LocalBookScreen(e.toRoute<LocalBookRoute>().id, account, onBack = back, onPlayer = showPlayer) }
                    composable<FoldersRoute> { FoldersScreen(onBack = back) }
                    composable<NotificationsRoute> { NotificationsScreen(onBack = back) }
                    composable<AccountsRoute> { account?.let { AccountsScreen(app, it, accounts, onBack = back) } }
                }
            }
            if (!onPlayer && !onCar) {
                MiniPlayer(player, onOpen = showPlayer)
                TabBar(tabs, lit) { t ->
                    if (t == lit) {
                        // Tapping the tab you're in goes back to its first page.
                        if (!t.matches(destination)) nav.backToTabRoot(t)
                    } else {
                        // The tab stays lit on whatever page of it comes back (restored).
                        tab = t
                        nav.goToTab(t)
                    }
                }
            }
        }
    }
    ConflictDialog(player)
    if (switching && account != null) {
        AccountSwitcher(
            active = account,
            accounts = accounts,
            onSwitch = {
                switching = false
                app.switchTo(it)
            },
            onAdd = {
                switching = false
                app.startAdding()
            },
            onManage = {
                switching = false
                nav.navigate(AccountsRoute)
            },
            onDismiss = { switching = false }
        )
    }
}

private fun NavHostController.backToTabRoot(t: Tab) {
    val popped =
        when (t) {
            Tab.HOME -> popBackStack<HomeRoute>(inclusive = false)
            Tab.LIBRARY -> popBackStack<LibraryRoute>(inclusive = false)
            Tab.DOWNLOADS -> popBackStack<DownloadsRoute>(inclusive = false)
            Tab.STATS -> popBackStack<StatsRoute>(inclusive = false)
            Tab.SETTINGS -> popBackStack<SettingsRoute>(inclusive = false)
        }
    if (!popped) goToTab(t)
}

private fun NavHostController.goToTab(t: Tab) {
    navigate(t.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/** Bottom tabs. The selected tab is bold (and underlined on e-ink), never colour alone (brief §11). */
@Composable
private fun TabBar(tabs: List<Tab>, selected: Tab, onSelect: (Tab) -> Unit) {
    val eink = LocalEink.current
    // Five labels don't fit at large text sizes (200 %, brief §11): icons only then, still named for TalkBack.
    val iconsOnly = LocalDensity.current.fontScale >= ICONS_ONLY_SCALE
    if (eink) HorizontalDivider(thickness = 2.dp)
    NavigationBar(tonalElevation = if (eink) 0.dp else 3.dp) {
        tabs.forEach { t ->
            val on = t == selected
            val name = stringResource(t.label)
            NavigationBarItem(
                selected = on,
                onClick = { onSelect(t) },
                icon = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(t.icon, contentDescription = if (iconsOnly) name else null)
                        // E-ink without labels: a bar under the selected icon (never colour alone).
                        if (iconsOnly &&
                            eink &&
                            on
                        ) {
                            Box(Modifier.padding(top = 2.dp).width(24.dp).height(3.dp).background(MaterialTheme.colorScheme.onSurface))
                        }
                    }
                },
                label =
                if (iconsOnly) {
                    null
                } else {
                    {
                        Text(
                            name,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                            textDecoration = if (on && eink) TextDecoration.Underline else null,
                            maxLines = 1
                        )
                    }
                },
                colors = if (eink) NavigationBarItemDefaults.colors(indicatorColor = Color.Transparent) else NavigationBarItemDefaults.colors()
            )
        }
    }
}

private const val ICONS_ONLY_SCALE = 1.5f

/** Switch between the signed-in accounts, or add another server. */
@Composable
private fun AccountSwitcher(
    active: Account,
    accounts: List<Account>,
    onSwitch: (Account) -> Unit,
    onAdd: () -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(UiR.string.app_account_title)) },
        text = {
            Column {
                RadioGroup(active, accounts, { a -> "${a.displayName} · ${a.serverName}" }) { if (it.id != active.id) onSwitch(it) }
                if (Preset.server == null) {
                    TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = TouchTarget)) { Text(stringResource(UiR.string.app_account_add)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = TouchTarget)) { Text(stringResource(UiR.string.common_close)) }
        },
        dismissButton = {
            TextButton(onClick = onManage, modifier = Modifier.heightIn(min = TouchTarget)) { Text(stringResource(UiR.string.app_account_manage)) }
        }
    )
}
