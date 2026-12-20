package com.tolinku.sdk

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Main entry point for the Tolinku Android SDK.
 *
 * Initialize the SDK early in your app lifecycle (e.g., in Application.onCreate):
 *
 * ```kotlin
 * Tolinku.configure(apiKey = "tolk_pub_...")
 * ```
 *
 * Then use the singleton to access SDK features:
 *
 * ```kotlin
 * Tolinku.track("custom.signup", mapOf("source" to "android"))
 * val ref = Tolinku.referrals.create(userId = "user_123")
 * ```
 */
object Tolinku {

    /** SDK version string, injected at build time from build.gradle.kts. */
    @JvmStatic
    val VERSION: String = BuildConfig.SDK_VERSION

    internal const val TAG = "TolinkuSDK"

    /**
     * When true, the SDK logs debug information to Logcat under the "TolinkuSDK" tag.
     */
    @JvmStatic
    var debug: Boolean = false

    /**
     * When true (the default), [configure] checks in once with Tolinku in the
     * background: a single request to `/v1/api/sdk/hello` that tells the
     * dashboard the SDK has started. It is never billed, never retried, and
     * never blocks or fails startup.
     *
     * A release build checks in once per app version (once per install and once
     * per update). A debuggable app checks in on every configure and logs one
     * line saying whether the key works, for example
     * `Tolinku ready: Appspace "Pantry" (publishable key)`. Nothing is logged in
     * a release build.
     *
     * It needs the context passed to [configure]. Set this to false before
     * calling [configure] to turn it off:
     *
     * ```kotlin
     * Tolinku.sendHello = false
     * Tolinku.configure(apiKey = "tolk_pub_...", context = this)
     * ```
     *
     * A property rather than a parameter on [configure], because a new default
     * argument there would change its compiled signature and break apps that
     * do not recompile.
     */
    @JvmStatic
    @Volatile
    var sendHello: Boolean = true

    /** The check-in in flight, cancelled by the next configure or by shutdown. */
    @Volatile
    private var helloJob: Job? = null

    @Volatile
    private var client: TolinkuClient? = null
    @Volatile
    internal var configuredApiKey: String? = null
        private set
    @Volatile
    internal var configuredBaseUrl: String? = null
        private set
    @Volatile
    private var _analytics: Analytics? = null
    @Volatile
    private var _ecommerce: Ecommerce? = null
    @Volatile
    private var _referrals: Referrals? = null
    @Volatile
    private var _deferred: DeferredDeepLink? = null
    private var _links: Links? = null
    @Volatile
    private var _messages: Messages? = null
    @Volatile
    private var _context: Context? = null
    @Volatile
    private var _userId: String? = null
    @Volatile
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    /** Registered only by enableAutoLinkTracking, and taken down by shutdown. */
    private var autoLinkCallbacks: Application.ActivityLifecycleCallbacks? = null

    private val scopeLock = Any()

    @Volatile
    private var _scope: CoroutineScope? = null

    /**
     * Coroutine scope owned by the SDK, used by async callback wrappers.
     * Cancelled and recreated on [shutdown] / [configure].
     *
     * Built on first use rather than when this class loads. Building it in the
     * property initializer meant the class initializer touched
     * `Dispatchers.Main`, which needs an Android main looper. Loading the class
     * anywhere without one, which is every plain JVM unit test, threw
     * ExceptionInInitializerError before a line of SDK code ran. On older
     * coroutines releases that access returned a dispatcher that only failed if
     * something actually dispatched to it, so the eager version appeared to
     * work; from 1.9 the access itself throws, which is what surfaced this.
     *
     * It matters beyond our own tests: a customer unit-testing their own code
     * had to call `Dispatchers.setMain` before touching anything on Tolinku,
     * for a scope their test never used.
     */
    internal val scope: CoroutineScope
        get() = _scope ?: synchronized(scopeLock) {
            _scope ?: newScope().also { _scope = it }
        }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Cancel the scope and drop it, so the next use builds a fresh one.
     *
     * Deliberately does not build the replacement here: doing so would put the
     * `Dispatchers.Main` access back into [configure] and [shutdown], and
     * shutdown in particular is something a test calls to clean up.
     */
    private fun resetScope() {
        synchronized(scopeLock) {
            _scope?.cancel()
            _scope = null
        }
    }

    private val lock = Any()

    /**
     * Access the analytics module for tracking events.
     * @throws TolinkuException if the SDK has not been configured.
     */
    @JvmStatic
    val analytics: Analytics
        get() = _analytics ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Access the ecommerce module for tracking purchases, carts, products, and revenue.
     * @throws TolinkuException if the SDK has not been configured.
     */
    @JvmStatic
    val ecommerce: Ecommerce
        get() = _ecommerce ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Access the referrals module for managing referral links.
     * @throws TolinkuException if the SDK has not been configured.
     */
    @JvmStatic
    val referrals: Referrals
        get() = _referrals ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Access the deferred deep link module for claiming deferred links.
     * @throws TolinkuException if the SDK has not been configured.
     */
    @JvmStatic
    val deferred: DeferredDeepLink
        get() = _deferred ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Turning a link the app was handed into the route and token it means.
     *
     * Needed for short links, which arrive as an opaque code that nothing on
     * the device can interpret. See [Links.resolve].
     */
    @JvmStatic
    val links: Links
        get() = _links ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Access the messages module for fetching in-app messages.
     * @throws TolinkuException if the SDK has not been configured.
     */
    @JvmStatic
    val messages: Messages
        get() = _messages ?: throw TolinkuException("Tolinku SDK not configured. Call Tolinku.configure() first.")

    /**
     * Return the application context passed during configuration, or null if
     * configure() was called without a context.
     */
    @JvmStatic
    val applicationContext: Context?
        get() = _context

    /**
     * The current user ID, used for segment targeting and analytics attribution.
     */
    @JvmStatic
    val userId: String?
        get() = _userId

    /**
     * Set the user ID for segment targeting and analytics attribution.
     * Pass null to clear the user ID.
     *
     * @param userId The unique identifier for the current user, or null to clear.
     */
    @JvmStatic
    fun setUserId(userId: String?) {
        _userId = userId
    }

    /**
     * Configure the Tolinku SDK. Must be called before any other SDK method.
     *
     * @param apiKey Your Tolinku publishable API key (starts with "tolk_pub_").
     * @param baseUrl The base URL of your Tolinku instance. Defaults to "https://api.tolinku.com".
     * @param context Optional Android context (the application context will be retained for
     *   device info and SharedPreferences). Recommended for deferred deep link signal matching.
     * @param debug When true, enables debug logging to Logcat.
     */
    @JvmStatic
    @JvmOverloads
    fun configure(
        apiKey: String,
        baseUrl: String = "https://api.tolinku.com",
        context: Context? = null,
        debug: Boolean = false
    ) {
        require(apiKey.isNotBlank()) { "API key must not be blank" }
        require(baseUrl.isNotBlank()) { "Base URL must not be blank" }

        // Enforce HTTPS, except for local development
        val isLocalDev = baseUrl.startsWith("http://localhost") ||
                baseUrl.startsWith("http://127.0.0.1") ||
                baseUrl.startsWith("http://10.") ||
                Regex("^http://172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(baseUrl) ||
                baseUrl.startsWith("http://192.168.")
        require(baseUrl.startsWith("https://") || isLocalDev) {
            "Base URL must use HTTPS to protect your API key. Use https:// instead of http://. " +
                    "Local development URLs (localhost, 127.0.0.1, 10.x, 172.16-31.x, 192.168.x) are exempt from this requirement."
        }

        this.debug = debug

        val newClient: TolinkuClient
        synchronized(lock) {
            // A check-in still running belongs to the client about to close.
            helloJob?.cancel()
            helloJob = null

            // Shut down old instances first (flushes and cancels their scopes)
            _analytics?.let { runBlocking { it.shutdown() } }
            _ecommerce?.let { runBlocking { it.shutdown() } }

            // Cancel the previous scope; the next use builds a fresh one
            resetScope()

            // Shut down any existing client
            client?.shutdown()

            configuredApiKey = apiKey
            configuredBaseUrl = baseUrl

            newClient = TolinkuClient(apiKey, baseUrl)
            client = newClient
            _analytics = Analytics(newClient)
            _ecommerce = Ecommerce(newClient) { _userId }
            _referrals = Referrals(newClient)
            _deferred = DeferredDeepLink(newClient)
            _links = Links(newClient)
            _messages = Messages(newClient)
            _context = context?.applicationContext

            // Register lifecycle callbacks to flush analytics when app goes to background
            lifecycleCallbacks?.let { cb ->
                (_context as? Application)?.unregisterActivityLifecycleCallbacks(cb)
            }
            if (_context is Application) {
                val callbacks = object : Application.ActivityLifecycleCallbacks {
                    private var activityCount = 0

                    override fun onActivityStarted(activity: Activity) { activityCount++ }
                    override fun onActivityStopped(activity: Activity) {
                        activityCount--
                        if (activityCount <= 0) {
                            // App went to background; flush analytics + ecommerce
                            scope.launch {
                                try {
                                    _analytics?.flush()
                                    _ecommerce?.flush()
                                } catch (e: Exception) {
                                    if (Tolinku.debug) {
                                        Log.w(TAG, "Lifecycle flush failed: ${e.message}")
                                    }
                                }
                            }
                        }
                    }

                    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                    override fun onActivityResumed(activity: Activity) {}
                    override fun onActivityPaused(activity: Activity) {}
                    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                    override fun onActivityDestroyed(activity: Activity) {}
                }
                (_context as Application).registerActivityLifecycleCallbacks(callbacks)
                lifecycleCallbacks = callbacks
            }
        }

        if (debug) {
            Log.d(TAG, "Tolinku SDK v$VERSION configured (baseUrl=$baseUrl)")
        }

        startHello(newClient, _context)
    }

    /**
     * Check in with Tolinku in the background, as described on [sendHello].
     * Nothing here may throw: it runs at the end of [configure].
     */
    private fun startHello(client: TolinkuClient, context: Context?) {
        if (!sendHello || context == null) return
        val appContext = context.applicationContext ?: context
        try {
            synchronized(lock) {
                // A shutdown or another configure got in first: this client is gone.
                if (this.client !== client) return
                // Its own background scope, not [scope]: that one runs on the main
                // thread and is built lazily so unit tests never touch it. The package
                // and preferences reads happen there too, off the caller's thread.
                helloJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    val hello = try {
                        SdkHello(
                            client = client,
                            isDebugBuild = SdkHello.isDebuggable(appContext),
                            appVersion = SdkHello.appVersion(appContext),
                            store = try { SdkHello.prefsStore(appContext) } catch (e: Throwable) { null },
                        )
                    } catch (e: Throwable) {
                        return@launch
                    }
                    hello.run()
                }
            }
        } catch (e: Throwable) {
            // Never worth failing configure over.
        }
    }

    /**
     * Convenience method to track a custom event.
     * Equivalent to calling `Tolinku.analytics.track(eventType, properties)`.
     *
     * @param eventType The event type identifier (e.g., "custom.signup").
     * @param properties Optional key-value properties to attach to the event.
     * @throws TolinkuException if the SDK has not been configured or the request fails.
     */
    @JvmStatic
    suspend fun track(eventType: String, properties: Map<String, Any>? = null) {
        val mergedProps = if (_userId != null) {
            val props = (properties ?: emptyMap()).toMutableMap()
            props["user_id"] = _userId!!
            props
        } else {
            properties
        }
        analytics.track(eventType, mergedProps)
    }

    /**
     * Report that a link opened the app, when it opened without the browser.
     *
     * An App Link hands the app the URL directly, so Tolinku is never contacted
     * and the tap goes unrecorded. Those taps come from people who already have
     * your app, so leaving them out makes a re-engagement campaign look like a
     * failure exactly when it worked.
     *
     * Call it wherever the app receives an incoming link, passing the URL
     * unchanged:
     *
     * Both ways a link arrives need it. onNewIntent runs only when the activity
     * is already there, so a link that launched the app cold arrives in onCreate:
     *
     * ```kotlin
     * override fun onCreate(savedInstanceState: Bundle?) {
     *     super.onCreate(savedInstanceState)
     *     intent?.data?.let { uri ->
     *         lifecycleScope.launch { Tolinku.trackLinkOpen(uri.toString()) }
     *     }
     * }
     *
     * override fun onNewIntent(intent: Intent) {
     *     super.onNewIntent(intent)
     *     intent.data?.let { uri ->
     *         lifecycleScope.launch { Tolinku.trackLinkOpen(uri.toString()) }
     *     }
     * }
     * ```
     *
     * Wiring both is safe: the same link arriving twice in quick succession,
     * which a configuration change can cause, is reported once.
     *
     * Only http and https links are reported. A custom scheme means Tolinku's
     * own hand-off page opened the app, and that tap is already counted.
     *
     * Never throws, including when the SDK has not been configured.
     */
    /**
     * Report links that launch the app, without wiring trackLinkOpen by hand.
     *
     * Call once after [configure]. Off unless called, because a reported open
     * is billed as a click and an upgrade must not raise somebody's bill for
     * them.
     *
     * A separate function rather than a parameter on [configure] for the same
     * reason [trackLinkOpen] is two functions instead of one with a default: a
     * Kotlin default argument compiles the old signature out of the ABI, so
     * adding one to configure would break every app that did not recompile.
     *
     * ## What it covers, and what it does not
     *
     * Only the cold start, where the link arrives as the launching Activity's
     * intent. A link tapped while the app is already running arrives at
     * onNewIntent, which ActivityLifecycleCallbacks never sees, and reaches
     * activity.intent only if the app calls setIntent. So keep the manual call
     * in onNewIntent:
     *
     * ```kotlin
     * override fun onNewIntent(intent: Intent) {
     *     super.onNewIntent(intent)
     *     intent.data?.let { lifecycleScope.launch { Tolinku.trackLinkOpen(it.toString()) } }
     * }
     * ```
     *
     * Reporting both is safe: the same link inside a few seconds is reported
     * once.
     *
     * The open after a deferred install is not covered either. Only your app
     * knows it just claimed a link, so that one stays explicit.
     */
    @JvmStatic
    fun enableAutoLinkTracking() {
        val app = _context as? Application
        if (app == null) {
            if (debug) Log.w(TAG, "enableAutoLinkTracking needs an Application context passed to configure()")
            return
        }
        autoLinkCallbacks?.let { app.unregisterActivityLifecycleCallbacks(it) }

        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Created, not resumed: resumed fires again on every return to
                // the app, and the intent that launched it is still attached,
                // so the same tap would be reported for as long as the Activity
                // lives.
                val data = try { activity.intent?.data?.toString() } catch (t: Throwable) { null }
                if (data.isNullOrBlank()) return
                scope.launch {
                    try { trackLinkOpen(data) } catch (t: Throwable) {
                        if (debug) Log.w(TAG, "Auto link report failed: ${t.message}")
                    }
                }
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        autoLinkCallbacks = callbacks
    }

    @JvmStatic
    suspend fun trackLinkOpen(url: String) {
        trackLinkOpen(url, false)
    }

    /**
     * As above, saying whether this open followed a deferred install.
     *
     * Only the app knows. An ordinary open is somebody who already had the app
     * and can never convert to an install; an open after a deferred claim is
     * the last stage of the install funnel. The server records them as
     * different events and must not pool them.
     *
     * Deliberately a second function rather than a default argument on the
     * first. A default would compile to trackLinkOpen(String, boolean,
     * Continuation) and REMOVE the one-argument signature from the class, so
     * every app already compiled against this library would hit a
     * NoSuchMethodError at runtime until it was rebuilt. Two functions keep the
     * old symbol exactly as it was.
     */
    @JvmStatic
    suspend fun trackLinkOpen(url: String, deferred: Boolean) {
        // Unlike track, a missing instance is not worth throwing over: this sits
        // on the path that routes the user somewhere.
        val a = runCatching { analytics }.getOrNull() ?: return
        a.trackLinkOpen(url, _userId, deferred)
    }

    /**
     * Check whether the SDK has been configured.
     */
    @JvmStatic
    val isConfigured: Boolean
        get() = client != null

    /**
     * Tear down the SDK and release resources.
     *
     * After calling this, you must call [configure] again before using the SDK.
     *
     * The name the other Tolinku SDKs use for this. [shutdown] does the same
     * thing and still works; it is what this SDK shipped and breaking it would
     * serve nobody. It is meant for deprecation later, once moving off it is a
     * one-line change rather than a surprise.
     */
    @JvmStatic
    fun destroy() = shutdown()

    /**
     * Shut down the SDK and release resources.
     * After calling this, you must call [configure] again before using the SDK.
     *
     * Prefer [destroy], which is the name every Tolinku SDK uses.
     */
    @JvmStatic
    fun shutdown() {
        synchronized(lock) {
            // Flush pending analytics + ecommerce events and cancel scopes BEFORE cancelling SDK scope
            _analytics?.let { analytics ->
                runBlocking {
                    analytics.shutdown()
                }
            }
            _ecommerce?.let { ecommerce ->
                runBlocking {
                    ecommerce.shutdown()
                }
            }

            // Cancel the SDK coroutine scope
            resetScope()

            helloJob?.cancel()
            helloJob = null

            client?.shutdown()
            client = null
            configuredApiKey = null
            configuredBaseUrl = null
            _analytics = null
            _ecommerce = null
            _referrals = null
            _deferred = null
            _messages = null
            lifecycleCallbacks?.let { cb ->
                (_context as? Application)?.unregisterActivityLifecycleCallbacks(cb)
            }
            lifecycleCallbacks = null
            autoLinkCallbacks?.let { cb ->
                (_context as? Application)?.unregisterActivityLifecycleCallbacks(cb)
            }
            autoLinkCallbacks = null
            _context = null
            _userId = null
        }

        if (debug) {
            Log.d(TAG, "Tolinku SDK shut down")
        }
    }
}
