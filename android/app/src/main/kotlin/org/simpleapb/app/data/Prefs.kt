// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import java.util.UUID

/**
 * Small settings kept in the app's private storage. The token is stored as
 * is: it's private to the app, and a token that can always be read back is
 * one less way for the app to sign itself out.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("simpleapb", Context.MODE_PRIVATE)

    var server: String?
        get() = sp.getString("server", null)
        set(v) = sp.edit { putString("server", v) }

    var token: String?
        get() = sp.getString("token", null)
        set(v) = sp.edit(commit = true) { putString("token", v) }

    var username: String?
        get() = sp.getString("username", null)
        set(v) = sp.edit { putString("username", v) }

    /** Which account the local places and bookmarks belong to: "server|username". */
    var dataOwner: String?
        get() = sp.getString("data_owner", null)
        set(v) = sp.edit(commit = true) { putString("data_owner", v) }

    var wifiOnlyDownloads: Boolean
        get() = sp.getBoolean("wifi_only", true)
        set(v) = sp.edit { putBoolean("wifi_only", v) }

    var lastSync: Long
        get() = sp.getLong("last_sync", 0)
        set(v) = sp.edit { putLong("last_sync", v) }

    var librarySort: String
        get() = sp.getString("library_sort", Sorting.AUTHOR) ?: Sorting.AUTHOR
        set(v) = sp.edit { putString("library_sort", v) }

    /** Server clock minus this phone's clock, from the last sync. */
    var clockOffset: Long
        get() = sp.getLong("clock_offset", 0)
        set(v) = sp.edit { putLong("clock_offset", v) }

    /** Offline mode: the app doesn't contact the server until the user resyncs. */
    var offline: Boolean
        get() = sp.getBoolean("offline", false)
        set(v) = sp.edit(commit = true) { putBoolean("offline", v) }

    /** Offline mode began because the server didn't answer, not because the user chose it. */
    var offlineAuto: Boolean
        get() = sp.getBoolean("offline_auto", false)
        set(v) = sp.edit { putBoolean("offline_auto", v) }

    /** The audiobook folder on this phone (a content:// tree address), if one was chosen. */
    var localFolder: String?
        get() = sp.getString("local_folder", null)
        set(v) = sp.edit { putString("local_folder", v) }

    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) = sp.edit { putFloat("speed", v) }

    /** A readable name for this phone, shown on the server as where a place came from. */
    val deviceName: String
        get() {
            val id = sp.getString("device_id", null) ?: UUID.randomUUID().toString().take(6).also {
                sp.edit { putString("device_id", it) }
            }
            return "${Build.MANUFACTURER} ${Build.MODEL} ($id)".take(100)
        }
}
