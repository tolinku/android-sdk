package com.tolinku.sdk

import android.content.Context
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.TimeUnit

/**
 * The check-in [SdkHello] sends after configure: once per app version in a
 * release build, on every configure in a debug one, never a thrown error, and
 * one log line in debug saying whether the key works.
 */
class SdkHelloTest {

    private lateinit var server: MockWebServer
    private lateinit var client: TolinkuClient
    private val logged = mutableListOf<String>()

    private val ok = """{"ok":true,"appspace":{"id":"a1","name":"Pantry"},"key_type":"publishable","warnings":[]}"""

    /** In memory, as SharedPreferences would hold it. */
    private class FakeStore : SdkHello.Store {
        var value: String? = null
        override fun lastSentVersion(): String? = value
        override fun rememberSentVersion(version: String) { value = version }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = TolinkuClient(
            apiKey = "tolk_pub_test_key",
            baseUrl = server.url("/").toString().trimEnd('/')
        )
    }

    @After
    fun tearDown() {
        Tolinku.sendHello = true
        Tolinku.shutdown()
        client.shutdown()
        server.shutdown()
    }

    private fun hello(debug: Boolean, version: String?, store: SdkHello.Store?) =
        SdkHello(client, debug, version, store) { logged.add(it) }

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    // -----------------------------------------------------------------------
    // The request
    // -----------------------------------------------------------------------

    @Test
    fun `hello posts the sdk name and version with the API key`() = runTest {
        enqueue(200, ok)
        hello(debug = false, version = "1.0 (1)", store = FakeStore()).run()

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/api/sdk/hello", request.path)
        assertEquals("tolk_pub_test_key", request.getHeader("X-API-Key"))
        assertEquals("TolinkuAndroidSDK/${Tolinku.VERSION}", request.getHeader("User-Agent"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("android", body.getString("sdk"))
        assertEquals(Tolinku.VERSION, body.getString("version"))
    }

    // -----------------------------------------------------------------------
    // How often
    // -----------------------------------------------------------------------

    @Test
    fun `release sends once per app version`() = runTest {
        val store = FakeStore()
        enqueue(200, ok)
        hello(false, "1.0 (1)", store).run()
        hello(false, "1.0 (1)", store).run()
        assertEquals("the same version checks in once", 1, server.requestCount)
        assertEquals("1.0 (1)", store.value)

        enqueue(200, ok)
        hello(false, "1.1 (2)", store).run()
        assertEquals("an update checks in again", 2, server.requestCount)
        assertEquals("1.1 (2)", store.value)
    }

    @Test
    fun `release remembers the version only after a 2xx`() = runTest {
        val store = FakeStore()
        enqueue(401, """{"ok":false,"error":"That API key doesn't exist."}""")
        hello(false, "1.0 (1)", store).run()
        assertNull(store.value)

        enqueue(200, ok)
        hello(false, "1.0 (1)", store).run()
        assertEquals(2, server.requestCount)
        assertEquals("1.0 (1)", store.value)
    }

    @Test
    fun `release without storage or a version sends nothing`() = runTest {
        hello(false, "1.0 (1)", null).run()
        hello(false, null, FakeStore()).run()
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `debug sends on every configure`() = runTest {
        val store = FakeStore()
        enqueue(200, ok)
        enqueue(200, ok)
        hello(true, "1.0 (1)", store).run()
        hello(true, "1.0 (1)", store).run()
        assertEquals(2, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // Failures
    // -----------------------------------------------------------------------

    @Test
    fun `an unreachable server never throws`() = runTest {
        val url = server.url("/").toString().trimEnd('/')
        server.shutdown()
        val offline = TolinkuClient("tolk_pub_test_key", url)
        try {
            SdkHello(offline, true, "1.0 (1)", FakeStore()) { logged.add(it) }.run()
            SdkHello(offline, false, "1.0 (1)", FakeStore()) { logged.add(it) }.run()
        } finally {
            offline.shutdown()
        }
        assertEquals("only the debug run logs", 1, logged.size)
        assertTrue(logged[0], logged[0].startsWith("Tolinku: couldn't reach "))
    }

    @Test
    fun `a broken reply or a broken store never throws`() = runTest {
        enqueue(500, "<html>oops</html>")
        enqueue(200, "not json")
        val throwing = object : SdkHello.Store {
            override fun lastSentVersion(): String? = throw IllegalStateException("disk")
            override fun rememberSentVersion(version: String) = throw IllegalStateException("disk")
        }
        hello(true, "1.0 (1)", throwing).run()
        hello(true, "1.0 (1)", throwing).run()
        hello(false, "1.0 (1)", throwing).run()
        assertTrue("nothing useful to say about a reply that isn't JSON", logged.isEmpty())
    }

    // -----------------------------------------------------------------------
    // The log line
    // -----------------------------------------------------------------------

    @Test
    fun `debug logs the ready line`() = runTest {
        enqueue(200, ok)
        hello(true, "1.0 (1)", FakeStore()).run()
        assertEquals(listOf("Tolinku ready: Appspace \"Pantry\" (publishable key)"), logged)
    }

    @Test
    fun `release logs nothing`() = runTest {
        enqueue(401, """{"ok":false,"error":"That API key doesn't exist."}""")
        hello(false, "1.0 (1)", FakeStore()).run()
        assertTrue(logged.isEmpty())
    }

    @Test
    fun `the ready line appends warnings`() {
        val line = SdkHello.statusLine(
            200,
            """{"ok":true,"appspace":{"id":"a1","name":"Pantry"},"key_type":"secret","warnings":["Use a publishable key in apps.","Second."]}"""
        )
        assertEquals(
            "Tolinku ready: Appspace \"Pantry\" (secret key) Warning: Use a publishable key in apps. Second.",
            line
        )
    }

    @Test
    fun `an error reply logs its message`() {
        assertEquals(
            "Tolinku: That API key doesn't exist.",
            SdkHello.statusLine(401, """{"ok":false,"error":"That API key doesn't exist."}""")
        )
        assertEquals(
            "Tolinku: Couldn't check the key right now.",
            SdkHello.statusLine(503, """{"ok":false,"error":"Couldn't check the key right now."}""")
        )
    }

    @Test
    fun `the unreachable line names the host`() {
        assertEquals(
            "Tolinku: couldn't reach api.tolinku.com. Check the baseUrl in configure.",
            SdkHello.unreachableLine("https://api.tolinku.com")
        )
    }

    // -----------------------------------------------------------------------
    // configure and the opt-out
    // -----------------------------------------------------------------------

    /** A debuggable app's context: debug builds check in on every configure. */
    private fun debuggableContext(): Context {
        val info = Mockito.mock(ApplicationInfo::class.java)
        info.flags = ApplicationInfo.FLAG_DEBUGGABLE
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.applicationInfo).thenReturn(info)
        return context
    }

    private fun localBaseUrl() = "http://127.0.0.1:${server.port}"

    @Test
    fun `configure checks in by default`() {
        enqueue(200, ok)
        Tolinku.configure(apiKey = "tolk_pub_test_key", baseUrl = localBaseUrl(), context = debuggableContext())

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull("configure should send the hello", request)
        assertEquals("/v1/api/sdk/hello", request!!.path)
    }

    @Test
    fun `sendHello false turns the check-in off`() {
        Tolinku.sendHello = false
        Tolinku.configure(apiKey = "tolk_pub_test_key", baseUrl = localBaseUrl(), context = debuggableContext())

        assertNull("nothing should be sent", server.takeRequest(1, TimeUnit.SECONDS))
    }
}
