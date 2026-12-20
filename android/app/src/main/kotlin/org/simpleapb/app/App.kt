// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app

import android.app.Application
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.simpleapb.app.data.ApiClient
import org.simpleapb.app.data.AppDb
import org.simpleapb.app.data.AuthInterceptor
import org.simpleapb.app.data.Prefs
import org.simpleapb.app.data.Repository
import org.simpleapb.app.sync.SyncWorker

/** Holds the app's few long-lived objects. No DI framework: there are only four. */
class App : Application(), SingletonImageLoader.Factory {
    lateinit var prefs: Prefs
        private set
    lateinit var http: OkHttpClient
        private set
    lateinit var repo: Repository
        private set

    /** The screens' handle on playback; made on first use, on the main thread. */
    val player by lazy { org.simpleapb.app.player.PlayerConnection(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        http =
            OkHttpClient.Builder()
                .addInterceptor(AuthInterceptor(prefs))
                // 5 s: a server that can't be reached in that time puts the app in offline mode (ADR-0071).
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
        repo = Repository(this, prefs, ApiClient(http, prefs), AppDb.open(this))
        SyncWorker.schedulePeriodic(this)
    }

    // Covers load through the same client, so they carry the token.
    override fun newImageLoader(context: android.content.Context): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { http })) }
            .build()

    companion object {
        lateinit var instance: App
            private set
    }
}
