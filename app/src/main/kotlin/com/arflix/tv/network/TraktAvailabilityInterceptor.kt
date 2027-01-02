package com.arflix.tv.network

import com.arflix.tv.BuildConfig
import com.arflix.tv.util.Constants
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink

/** Tags a request that OkHttp must not send again by itself when the connection drops. */
object SendOnce

/** In the body when the protection in front of Trakt refused the request: Trakt never saw it. */
internal const val TRAKT_BLOCKED = "trakt_upstream_blocked"

/** An edge HTML denial is not an OAuth rejection. Never let it invalidate a saved token. */
class TraktAvailabilityInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val request = if (original.url.host in TRAKT_HOSTS) original.newBuilder()
            .header("User-Agent", "ARVIO/${BuildConfig.VERSION_NAME} (+https://arvio.tv)")
            .apply {
                // Data calls set these themselves; sign-in calls only carry the client ID in the body.
                if (original.url.host == AUTH_HOST) {
                    header("trakt-api-version", "2")
                    Constants.TRAKT_CLIENT_ID.takeIf { it.isNotBlank() }?.let { header("trakt-api-key", it) }
                }
                if (original.tag(SendOnce::class.java) != null) original.body?.let { method(original.method, it.oneShot()) }
            }
            .build() else original
        val response = chain.proceed(request)
        if (response.request.url.host !in TRAKT_HOSTS || response.code !in setOf(401, 403)) return response
        val preview = response.peekBody(4096).string()
        val html = response.header("Content-Type").orEmpty().contains("text/html", ignoreCase = true) ||
            Regex("<!doctype\\s+html|<html(?:\\s|>)", RegexOption.IGNORE_CASE).containsMatchIn(preview)
        if (!html) return response
        val unavailable = response.newBuilder()
            .code(503)
            .message("Trakt temporarily unavailable")
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .header("Content-Type", "application/json")
            .header("Cache-Control", "no-store")
            .body("""{"error":"$TRAKT_BLOCKED"}""".toResponseBody("application/json".toMediaType()))
            .build()
        response.close()
        return unavailable
    }

    private fun RequestBody.oneShot(): RequestBody {
        val body = this
        return object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
    }

    private companion object {
        const val AUTH_HOST = "auth.trakt.tv"
        val TRAKT_HOSTS = setOf("api.trakt.tv", AUTH_HOST)
    }
}
