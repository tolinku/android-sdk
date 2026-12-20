package com.tolinku.sdk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/**
 * The SDK's check-in: one POST to `/v1/api/sdk/hello` after [Tolinku.configure],
 * so the dashboard can show that the SDK started, and so a developer sees on
 * every debug launch whether the key works.
 *
 * Fire and forget. One attempt with [TIMEOUT_MS], no retry, nothing thrown,
 * and nothing logged in a release build. A release build sends once per app
 * version (so once per install and once per update); a debug build sends on
 * every configure, since the log line is the point there.
 *
 * Debug means the host app is debuggable (`ApplicationInfo.FLAG_DEBUGGABLE`),
 * not this library: a library is always built as release.
 */
internal class SdkHello(
    private val client: TolinkuClient,
    private val isDebugBuild: Boolean,
    private val appVersion: String?,
    private val store: Store?,
    private val log: (String) -> Unit = { Log.i(Tolinku.TAG, it) },
) {
    /** Where the last app version that was checked in is kept. */
    internal interface Store {
        fun lastSentVersion(): String?
        fun rememberSentVersion(version: String)
    }

    /**
     * Send the hello if it is due. Never throws, apart from the coroutine's own
     * cancellation, which only ends the coroutine.
     */
    suspend fun run() {
        try {
            if (!isDebugBuild) {
                // Without storage or a version there is no way to send only
                // once, and sending on every launch is what the rule forbids.
                if (store == null || appVersion.isNullOrBlank()) return
                if (store.lastSentVersion() == appVersion) return
            }

            val body = JSONObject()
                .put("sdk", SDK_NAME)
                .put("version", Tolinku.VERSION)

            val reply = try {
                client.postOnce(PATH, body, authenticated = true, timeoutMs = TIMEOUT_MS)
            } catch (e: IOException) {
                if (isDebugBuild) log(unreachableLine(client.baseUrl))
                return
            }

            // Only Tolinku's own success answer is remembered, so a captive portal or
            // proxy that answers 200 doesn't stop the next launch from checking in.
            if (reply.code in 200..299 && isAccepted(reply.body)) {
                if (!isDebugBuild && appVersion != null) {
                    try { store?.rememberSentVersion(appVersion) } catch (e: Throwable) { /* next launch tries again */ }
                }
            }
            if (isDebugBuild) statusLine(reply.code, reply.body)?.let(log)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // A check-in is never worth a crash.
        }
    }

    companion object {
        const val PATH = "/v1/api/sdk/hello"
        const val SDK_NAME = "android"
        /** The whole time allowed for the request. */
        const val TIMEOUT_MS = 10_000L

        private const val PREFS = "tolinku_sdk"
        private const val APP_VERSION_KEY = "tolinku_hello_app_version"

        /**
         * The line for a reply, or null when there is nothing useful to say
         * (a reply that is not JSON, such as a server that has no hello yet).
         */
        fun isAccepted(body: String): Boolean =
            try { JSONObject(body).optBoolean("ok", false) } catch (e: Exception) { false }

        fun statusLine(code: Int, body: String): String? {
            val json = try { JSONObject(body) } catch (e: Exception) { return null }
            if (code in 200..299 && json.optBoolean("ok", false)) {
                val name = json.optJSONObject("appspace")?.optString("name").orEmpty()
                val keyType = json.optString("key_type").ifEmpty { "publishable" }
                val warnings = json.optJSONArray("warnings")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).trim().ifEmpty { null } }
                }.orEmpty()
                return readyLine(name, keyType, warnings)
            }
            val error = json.optString("error").trim()
            return if (error.isEmpty()) null else errorLine(error)
        }

        fun readyLine(appspaceName: String, keyType: String, warnings: List<String>): String {
            val line = "Tolinku ready: Appspace \"$appspaceName\" ($keyType key)"
            return if (warnings.isEmpty()) line else "$line Warning: ${warnings.joinToString(" ")}"
        }

        fun errorLine(error: String): String = "Tolinku: $error"

        fun unreachableLine(baseUrl: String): String {
            val host = try { URI(baseUrl).host } catch (e: Exception) { null } ?: baseUrl
            return "Tolinku: couldn't reach $host. Check the baseUrl in configure."
        }

        /** Whether the host app is a debug build. */
        fun isDebuggable(context: Context): Boolean =
            try {
                (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            } catch (e: Throwable) {
                false
            }

        /**
         * The host app's version name and code together, so a new build that
         * kept the same name still counts as an update.
         */
        @Suppress("DEPRECATION")
        fun appVersion(context: Context): String? =
            try {
                val info: PackageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                }
                "${info.versionName ?: ""} ($code)"
            } catch (e: Throwable) {
                null
            }

        fun prefsStore(context: Context): Store = object : Store {
            private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            override fun lastSentVersion(): String? = prefs.getString(APP_VERSION_KEY, null)
            override fun rememberSentVersion(version: String) {
                prefs.edit().putString(APP_VERSION_KEY, version).apply()
            }
        }
    }
}
