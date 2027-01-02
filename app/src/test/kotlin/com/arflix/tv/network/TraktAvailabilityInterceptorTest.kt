package com.arflix.tv.network

import io.mockk.every
import io.mockk.mockk
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class TraktAvailabilityInterceptorTest {
    private fun response(status: Int, body: String, type: String = "application/json", host: String = "api.trakt.tv"): Response {
        val request = Request.Builder().url("https://$host/oauth/token").build()
        val original = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message("fixture").header("Content-Type", type).header("Retry-After", "30")
            .body(body.toResponseBody(type.toMediaType())).build()
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns request
        every { chain.proceed(any()) } answers {
            val sent = firstArg<Request>()
            if (host.endsWith(".trakt.tv")) assertTrue(sent.header("User-Agent").orEmpty().startsWith("ARVIO/"))
            else assertNull(sent.header("User-Agent"))
            original.newBuilder().request(sent).build()
        }
        return TraktAvailabilityInterceptor().intercept(chain)
    }

    @Test fun edgeDenialCannotBeMistakenForRejectedCredentials() {
        for (status in listOf(401, 403)) {
            response(status, "<!DOCTYPE html><html>Blocked</html>", "text/html").use {
                assertEquals(503, it.code)
                assertEquals("30", it.header("Retry-After"))
                assertEquals("no-store", it.header("Cache-Control"))
                assertEquals("""{"error":"trakt_upstream_blocked"}""", it.body!!.string())
            }
        }
    }

    @Test fun signInAddressGetsTheSameProtection() {
        response(403, "<!DOCTYPE html><html>Blocked</html>", "text/html", "auth.trakt.tv").use { assertEquals(503, it.code) }
        response(400, """{"error":"invalid_grant"}""", host = "auth.trakt.tv").use {
            assertEquals(400, it.code)
            assertEquals("2", it.request.header("trakt-api-version"))
            assertEquals("""{"error":"invalid_grant"}""", it.body!!.string())
        }
    }

    @Test fun missingHtmlContentTypeStillClassifiesTheDenial() {
        response(403, "<HTML lang=\"en\">Blocked</HTML>").use { assertEquals(503, it.code) }
    }

    @Test fun realApiErrorsAndRateLimitsArePreserved() {
        for (status in listOf(400, 401, 403, 404, 409, 410, 418, 429)) {
            response(status, """{"error":"fixture"}""").use {
                assertEquals(status, it.code)
                assertEquals("""{"error":"fixture"}""", it.body!!.string())
            }
        }
    }

    @Test fun onlyATaggedRequestIsNotSentAgainWhenTheConnectionDrops() {
        assertEquals(2, requestsWhenTheConnectionDrops(SendOnce))
        assertEquals("Everything else is", 3, requestsWhenTheConnectionDrops(null))
    }

    private fun requestsWhenTheConnectionDrops(tag: SendOnce?): Int {
        val server = MockWebServer()
        // OkHttp only sends again on a connection that worked before.
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("{}"))
        server.start()
        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(true)
                .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
                .addInterceptor(TraktAvailabilityInterceptor()).build()
            val request = Request.Builder().url("http://api.trakt.tv:${server.port}/sync/history")
                .post("{}".toRequestBody("application/json".toMediaType())).tag(SendOnce::class.java, tag).build()
            client.newCall(request).execute().close()
            val error = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
            if (tag == null) assertNull(error) else assertTrue("$error", error is IOException)
            return server.requestCount
        } finally {
            server.shutdown()
        }
    }

    @Test fun anotherServiceAndSuccessfulResponsesAreUntouched() {
        response(403, "<html>Blocked</html>", "text/html", "example.com").use { assertEquals(403, it.code) }
        response(200, """{"user_code":"TEST"}""").use { assertEquals(200, it.code) }
    }
}
