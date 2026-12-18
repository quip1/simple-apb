// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The server's JSON, as described in docs/API.md.

val json =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

@Serializable
data class ApiFile(
    val index: Int,
    @SerialName("duration_ms") val durationMs: Long,
    @SerialName("size_bytes") val sizeBytes: Long = 0,
)

@Serializable
data class ApiChapter(
    val title: String,
    @SerialName("start_ms") val startMs: Long,
    @SerialName("end_ms") val endMs: Long,
)

@Serializable
data class ApiProgress(
    @SerialName("book_id") val bookId: String,
    @SerialName("position_ms") val positionMs: Long,
    val finished: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long,
    val device: String = "",
)

@Serializable
data class ApiBookmark(
    val id: String,
    @SerialName("book_id") val bookId: String,
    @SerialName("position_ms") val positionMs: Long,
    val note: String = "",
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class ApiBook(
    val id: String,
    val title: String,
    val author: String = "",
    val narrator: String = "",
    val series: String = "",
    @SerialName("series_index") val seriesIndex: Double? = null,
    val year: Int? = null,
    val description: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0,
    @SerialName("added_at") val addedAt: Long = 0,
    @SerialName("author_sort") val authorSort: String = "",
    @SerialName("title_sort") val titleSort: String = "",
    @SerialName("has_cover") val hasCover: Boolean = false,
    val files: List<ApiFile> = emptyList(),
    val chapters: List<ApiChapter> = emptyList(),
    val progress: ApiProgress? = null,
)

@Serializable
data class ApiUser(
    val id: Long,
    val username: String,
    @SerialName("is_admin") val isAdmin: Boolean = false,
)

@Serializable data class BooksResponse(val books: List<ApiBook>)

@Serializable data class BookResponse(val book: ApiBook, val missing: Boolean = false)

@Serializable data class LoginRequest(val username: String, val password: String, val device: String)

@Serializable data class LoginResponse(val token: String, val user: ApiUser)

@Serializable data class Health(val ok: Boolean = false, val version: String = "")

@Serializable
data class SyncRequest(
    val device: String,
    val progress: List<ApiProgress>,
    val bookmarks: List<ApiBookmark>,
)

@Serializable
data class SyncResponse(
    val progress: List<ApiProgress> = emptyList(),
    val bookmarks: List<ApiBookmark> = emptyList(),
    @SerialName("server_time") val serverTime: Long = 0,
)

@Serializable data class ApiErrorBody(val code: String = "", val message: String = "")

@Serializable data class ApiErrorResponse(val error: ApiErrorBody = ApiErrorBody())
