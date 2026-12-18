// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** The server answered with an error. [code] is the stable code from docs/API.md. */
class ApiException(val status: Int, val code: String, message: String) : IOException(message)

/**
 * The server's API. Network failures surface as plain [IOException]s, server
 * errors as [ApiException]s.
 */
class ApiClient(
    private val http: OkHttpClient,
    private val prefs: Prefs,
) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun base(): String = prefs.server ?: throw IOException("no server set")

    fun fileUrl(bookId: String, index: Int) = "${base()}/api/books/$bookId/files/$index"

    fun coverUrl(bookId: String) = "${base()}/api/books/$bookId/cover"

    private suspend inline fun <reified T> call(request: Request): T =
        withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { resp -> decode(resp) }
        }

    private inline fun <reified T> decode(resp: Response): T {
        val body = resp.body.string()
        if (!resp.isSuccessful) {
            val err = runCatching { json.decodeFromString<ApiErrorResponse>(body).error }.getOrNull()
            throw ApiException(resp.code, err?.code ?: "http_${resp.code}", err?.message ?: "HTTP ${resp.code}")
        }
        if (T::class == Unit::class) return Unit as T
        return json.decodeFromString(body)
    }

    private fun get(path: String) = Request.Builder().url(base() + path).build()

    private inline fun <reified B> post(url: String, body: B) =
        Request.Builder().url(url).post(json.encodeToString(body).toRequestBody(jsonType)).build()

    suspend fun health(server: String): Health = call(Request.Builder().url("$server/api/health").build())

    suspend fun login(server: String, username: String, password: String, device: String): LoginResponse =
        call(post("$server/api/login", LoginRequest(username, password, device)))

    suspend fun logout() {
        call<Unit>(Request.Builder().url(base() + "/api/logout").post(ByteArray(0).toRequestBody()).build())
    }

    suspend fun books(): List<ApiBook> = call<BooksResponse>(get("/api/books")).books

    suspend fun book(id: String): BookResponse = call(get("/api/books/$id"))

    suspend fun sync(req: SyncRequest): SyncResponse = call(post(base() + "/api/sync", req))

    companion object {
        /** Tidies what the user typed: adds http:// if there's no scheme, drops a trailing slash. */
        fun normalizeServer(input: String): String? {
            var s = input.trim()
            if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
            if (s.substringAfter("://").trim('/').isEmpty()) return null
            return s.toHttpUrlOrNull()?.toString()?.trimEnd('/')
        }
    }
}

/**
 * Adds the device token to every request to the signed-in server (API,
 * streams and covers alike) and to nothing else.
 */
class AuthInterceptor(private val prefs: Prefs) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val token = prefs.token
        val server = prefs.server?.toHttpUrlOrNull()
        if (token == null || server == null || req.url.host != server.host || req.url.port != server.port) {
            return chain.proceed(req)
        }
        return chain.proceed(req.newBuilder().header("Authorization", "Bearer $token").build())
    }
}
