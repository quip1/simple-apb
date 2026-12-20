// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.sync.SyncWorker

class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        App.instance.player // connect to the player service early
        setContent { Theme { AppNav() } }
    }

    override fun onStart() {
        super.onStart()
        val repo = App.instance.repo
        lifecycleScope.launch {
            repo.local.scan() // the phone folder works without an account
            if (repo.signedIn.value && !repo.offline.value && repo.refreshLibrary().isSuccess) repo.local.rematch()
        }
        if (repo.signedIn.value && !repo.offline.value) SyncWorker.runNow(this)
    }
}

// Fern, the project's accent, when the phone doesn't offer its own colours.
private val Fern = Color(0xFF3B7A57)

@Composable
fun Theme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme =
        when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            dark -> darkColorScheme(primary = Color(0xFF9CD4AE))
            else -> lightColorScheme(primary = Fern)
        }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun AppNav() {
    val repo = App.instance.repo
    val signedIn by repo.signedIn.collectAsState()
    val nav = rememberNavController()
    // Data stays on the phone after a sign-out, so the library stays usable
    // offline; only a phone that never signed in starts on the sign-in page.
    val start = if (signedIn || repo.prefs.dataOwner != null) "library" else "signin"
    NavHost(nav, startDestination = start) {
        composable("signin") {
            SignInScreen(onDone = {
                nav.navigate("library") { popUpTo(0) }
            })
        }
        composable("library") {
            LibraryScreen(
                openBook = { nav.navigate("book/$it") },
                openPlayer = { nav.navigate("player") },
                openSettings = { nav.navigate("settings") },
                signIn = { nav.navigate("signin") },
            )
        }
        composable("book/{id}") { entry ->
            BookScreen(
                id = entry.arguments?.getString("id") ?: "",
                back = { nav.popBackStack() },
                openPlayer = { nav.navigate("player") },
            )
        }
        composable("player") { PlayerScreen(back = { nav.popBackStack() }) }
        composable("settings") {
            SettingsScreen(
                back = { nav.popBackStack() },
                signIn = { nav.navigate("signin") },
            )
        }
    }
}
