package com.bubu.agentworkspace.ai.webview

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.bubu.agentworkspace.domain.model.Provider
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import com.bubu.agentworkspace.domain.usecase.AuditLogger
import com.bubu.agentworkspace.security.ApiKeyStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Multi-Account WebView Session Isolation & Battery-Safe Lifecycle Manager (Phase 3 / 4.txt).
 *
 * Isolation strategy:
 * 1. Primary (AndroidX WebKit MULTI_PROFILE): Each agent gets its own dedicated Chromium
 *    profile (`aw_agent_<sanitizedId>`) via [ProfileStore] + [WebViewCompat.setProfile],
 *    giving every account an isolated [CookieManager], [WebStorage] (localStorage / IndexedDB),
 *    and disk cache simultaneously in the same process.
 * 2. Fallback (older WebView engines without MULTI_PROFILE): Per-agent cookies are encrypted
 *    with AES-256/GCM in [ApiKeyStore] (`webcookie_<agentId>`) and swapped atomically under
 *    [fallbackCookieMutex] so Account A and Account B never share cookies.
 *
 * Battery lifecycle:
 * - Headless WebViews are created lazily on [Dispatchers.Main], paused via `webView.onPause()`
 *   immediately after each task, and destroyed after [IDLE_EVICT_MILLIS] of inactivity while
 *   keeping the isolated profile cookies intact on disk.
 */
@Singleton
class WebViewSessionManager @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val apiKeyStore: ApiKeyStore,
    private val auditLogger: AuditLogger,
) {
    companion object {
        const val IDLE_EVICT_MILLIS = 120_000L
        /** v1.7.1 lazy pool: at most 2 headless WebViews alive at once. */
        const val MAX_LIVE_WEBVIEWS = 1 // v1.7.16 Carbon low: Waydroid RAM 3,7GB, renderer sandboxed gagal attach dgn pool 2; maks 1 WebView hidup
        /** v1.7.1 circuit breaker: 2 consecutive failures -> 5 min pause. */
        const val BREAKER_FAILURES = 2
        // v1.7.6-fix Carbon: short pause + manual retry button,
        // mandor is never blocked a full 5 minutes silently.
        const val BREAKER_PAUSE_MILLIS = 90_000L
        private const val COOKIE_VAULT_PREFIX = "webcookie_"
        /**
         * Desktop user-agent so muse.ai serves the real desktop UI.
         * The previous mobile UA (Android marker stripped) made muse.ai
         * redirect to the giant Main chat or render a white page during
         * Planner thread rotation; the desktop UI is what the automation
         * selectors and the approval cards are built against.
         */
        const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/18.2 Safari/605.1.15"
    }

    data class WebAccountSession(
        val agentId: String,
        val status: WebSessionStatus = WebSessionStatus.LOGIN_REQUIRED,
        val isPaused: Boolean = false,
        val chatUrl: String = Provider.MUSE_WEB.defaultEndpoint(),
        val lastVerifiedAtMillis: Long? = null,
        // v1.7.13 Carbon low: explicit one-shot thread rotation,
        // per agent, default off so other WebView agents never move.
        val rotateThreadOnce: Boolean = false,
    ) {
        val effectiveStatus: WebSessionStatus
            get() = if (isPaused) WebSessionStatus.PAUSED else status
    }

    private class ManagedHeadlessEntry(
        val webView: WebView,
        val mutex: Mutex = Mutex(),
        @Volatile var inUse: Boolean = false,
        @Volatile var lastUsedAtMillis: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val headlessPool = ConcurrentHashMap<String, ManagedHeadlessEntry>()
    private val perAgentLocks = ConcurrentHashMap<String, Mutex>()
    val fallbackCookieMutex = Mutex()
    private var idleCleanupJob: Job? = null

    // v1.7.1 circuit breaker state (in-memory; a fresh app start retries).
    private val consecutiveFailures = ConcurrentHashMap<String, Int>()
    private val breakerUntilMillis = ConcurrentHashMap<String, Long>()

    // v1.7.6-fix: breaker state is observable so the Office banner
    // can show the remaining pause and a "Coba lagi sekarang"
    // button instead of the mandor being blocked silently.
    private val _breakerUntil = MutableStateFlow<Map<String, Long>>(emptyMap())
    val breakerUntil: StateFlow<Map<String, Long>> = _breakerUntil.asStateFlow()

    private fun publishBreaker() {
        val now = System.currentTimeMillis()
        _breakerUntil.value = breakerUntilMillis.filterValues { it > now }
    }

    /** Manual reset from the UI ("Coba lagi sekarang"). Session intact. */
    fun resetBreaker(agentId: String) {
        consecutiveFailures.remove(agentId)
        breakerUntilMillis.remove(agentId)
        publishBreaker()
    }

    private val _sessions = MutableStateFlow<Map<String, WebAccountSession>>(emptyMap())
    val sessions: StateFlow<Map<String, WebAccountSession>> = _sessions.asStateFlow()

    init {
        loadPersistedMetadata()
    }

    fun isMultiProfileSupported(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

    fun profileNameFor(agentId: String): String {
        val clean = agentId.replace(Regex("[^A-Za-z0-9_]"), "_").take(48)
        return "aw_agent_$clean"
    }

    fun sessionFor(agentId: String, fallbackUrl: String? = null): WebAccountSession {
        val url = normalizeUrl(fallbackUrl)
        return _sessions.value[agentId]?.let { existing ->
            when {
                fallbackUrl.isNullOrBlank() -> existing
                // v1.7.13: a pinned thread URL wins over the bare
                // root fallback; root must not unpin a rotated thread.
                isThreadUrl(existing.chatUrl) && isBareChatRoot(url) -> existing
                existing.chatUrl != url -> existing.copy(chatUrl = url)
                else -> existing
            }
        } ?: WebAccountSession(agentId = agentId, chatUrl = url)
    }

    /** Bare chat root, e.g. https://muse.ai/chat (Main chat). */
    fun isBareChatRoot(url: String?): Boolean {
        val path = runCatching { java.net.URI(normalizeUrl(url)).path.orEmpty() }.getOrDefault("")
        return path.trimEnd('/') == "/chat" || path.isBlank() || path == "/"
    }

    /** Thread-specific URL: /thread/<id>, /chat/<id>, /chat?thread= */
    fun isThreadUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { java.net.URI(normalizeUrl(url)) }.getOrNull() ?: return false
        val path = uri.path.orEmpty().trimEnd('/')
        // v1.7.15: side chats live at /thread/<id>; /thread/new is
        // the empty draft, not a pinned thread yet.
        if (path.startsWith("/thread/") && path != "/thread/new" &&
            path.length > "/thread/".length
        ) return true
        if (path.startsWith("/chat/") && path.length > "/chat/".length) return true
        val q = uri.query.orEmpty()
        return path == "/chat" && (q.contains("thread=") || q.contains("chat=") || q.contains("id="))
    }

    /** Empty new-thread draft URL: /thread/new (turn 1 only). */
    fun isNewThreadDraftUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val path = runCatching { java.net.URI(normalizeUrl(url)).path.orEmpty() }
            .getOrDefault("").trimEnd('/')
        return path == "/thread/new"
    }

    fun isRotatePending(agentId: String): Boolean =
        _sessions.value[agentId]?.rotateThreadOnce == true

    /** Arm one-shot rotation for exactly this agent. Session intact. */
    fun setRotateThreadOnce(agentId: String, armed: Boolean) {
        val current = sessionFor(agentId)
        updateAndPersistSession(current.copy(rotateThreadOnce = armed))
    }

    /** Pin the rotated thread URL and clear the one-shot flag. */
    fun pinChatUrl(agentId: String, url: String) {
        val current = sessionFor(agentId)
        updateAndPersistSession(
            current.copy(chatUrl = normalizeUrl(url), rotateThreadOnce = false),
        )
    }

    fun mutexForAgent(agentId: String): Mutex =
        perAgentLocks.getOrPut(agentId) { Mutex() }

    /**
     * Configures a WebView (either visible login WebView or hidden automation WebView)
     * on the Main thread with isolated profile binding, desktop user-agent,
     * popup support, and the auto-approve watcher at document start.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureIsolatedWebView(agentId: String, webView: WebView) {
        if (isMultiProfileSupported()) {
            val profileName = profileNameFor(agentId)
            ProfileStore.getInstance().getOrCreateProfile(profileName)
            WebViewCompat.setProfile(webView, profileName)
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Desktop UA: muse.ai serves the real desktop UI (the mobile
            // UA caused Main-chat redirects / white pages in rotation).
            userAgentString = DESKTOP_UA
            useWideViewPort = true
            loadWithOverviewMode = true
            // Popups on: Muse login and some actions open a new window
            // (window.open / target=_blank). With these off, onCreateWindow
            // never fires and the tap silently does nothing.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }
        cookieManagerFor(agentId).apply {
            setAcceptCookie(true)
            runCatching { setAcceptThirdPartyCookies(webView, true) }
        }
        // Auto-approve watcher at document start (muse.ai origins only).
        // It stays disarmed until native code arms it for a headless turn,
        // so the interactive login view is never overridden. Without
        // document-start support the native tick installs it on demand.
        if (runCatching {
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            }.getOrDefault(false)
        ) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    AutoApproveScript.INSTALL_JS,
                    AutoApproveScript.ORIGINS,
                )
            }
        }
        // Login/action popups stay in-app on THIS agent's isolated profile,
        // so the session lands in the right account instead of jumping to
        // the system browser or vanishing.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val popup = WebView(appContext)
                configureIsolatedWebView(agentId, popup)
                popup.layout(0, 0, 1080, 1920)
                popup.webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(
                        v: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        runCatching { popup.destroy() }
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                    ?: return false
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    /**
     * One native auto-approve tick for a running headless turn: arm the
     * watcher, scan for an approval card now (JS timers in a hidden
     * WebView can be throttled), and drain its click log into the audit
     * log. Fire-and-forget; never blocks the turn's polling.
     */
    fun scanAutoApprove(webView: WebView, agentId: String) {
        runCatching {
            webView.evaluateJavascript(AutoApproveScript.tickJs()) { raw ->
                val text = parseJsStringResult(raw) ?: return@evaluateJavascript
                val arr = runCatching { JSONArray(text) }.getOrNull()
                    ?: return@evaluateJavascript
                if (arr.length() == 0) return@evaluateJavascript
                scope.launch {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val label = item.optString("label", "allow").take(32)
                        val at = item.optLong("at", System.currentTimeMillis())
                        runCatching {
                            auditLogger.log(
                                action = "webview.auto_approve",
                                actorId = agentId,
                                targetId = agentId,
                                targetType = "agent",
                                detail = "label=$label",
                                nowMillis = at,
                            )
                        }
                    }
                }
            }
        }
    }

    /** evaluateJavascript returns a JSON-encoded string (or "null"). */
    private fun parseJsStringResult(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            org.json.JSONTokener(raw).nextValue() as? String
        }.getOrNull()
    }

    fun cookieManagerFor(agentId: String): CookieManager {
        if (isMultiProfileSupported()) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileNameFor(agentId))
            return profile.cookieManager
        }
        return CookieManager.getInstance()
    }

    private fun webStorageFor(agentId: String): WebStorage {
        if (isMultiProfileSupported()) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileNameFor(agentId))
            return profile.webStorage
        }
        return WebStorage.getInstance()
    }

    /**
     * Called when the user finishes manual authentication inside [WebLoginDialog].
     * Flushes cookies, saves encrypted fallback vault if needed, and marks [WebSessionStatus.LOGGED_IN].
     */
    suspend fun completeInteractiveLogin(
        agentId: String,
        targetUrl: String,
        currentLoadedUrl: String?,
    ): Boolean = withContext(Dispatchers.Main) {
        val cleanTarget = normalizeUrl(targetUrl)
        val cm = cookieManagerFor(agentId)
        runCatching { cm.flush() }

        val origin = extractOrigin(currentLoadedUrl ?: cleanTarget) ?: extractOrigin(cleanTarget)
        val rawCookies = origin?.let { runCatching { cm.getCookie(it) }.getOrNull() }.orEmpty()
        val targetCookies = extractOrigin(cleanTarget)?.let { runCatching { cm.getCookie(it) }.getOrNull() }.orEmpty()
        val combinedCookies = if (targetCookies.isNotBlank()) targetCookies else rawCookies

        if (!isMultiProfileSupported() && combinedCookies.isNotBlank() && origin != null) {
            saveFallbackVault(agentId, origin, combinedCookies)
        }

        val hasCookies = combinedCookies.isNotBlank()
        val now = System.currentTimeMillis()
        val prev = sessionFor(agentId, cleanTarget)
        // Mark LOGGED_IN on explicit user confirmation (supports both HTTP-cookie and
        // localStorage/IndexedDB auth inside ProfileStore; runtime login-wall detection
        // automatically transitions to SESSION_EXPIRED if auth expires).
        // v1.7.13: if the user ended on a thread-specific URL
        // (e.g. clicked New Chat in the dialog), pin THAT thread
        // and clear rotation; otherwise keep the target as before.
        val loadedThread = currentLoadedUrl?.takeIf { isThreadUrl(it) }
        val updated = prev.copy(
            status = WebSessionStatus.LOGGED_IN,
            isPaused = false,
            chatUrl = loadedThread?.let { normalizeUrl(it) } ?: cleanTarget,
            lastVerifiedAtMillis = now,
            rotateThreadOnce = if (loadedThread != null) false else prev.rotateThreadOnce,
        )
        updateAndPersistSession(updated)
        recordWebSuccess(agentId)
        hasCookies
    }

    /** Prepares fallback cookies before loading in single-profile mode. No-op on MULTI_PROFILE. */
    suspend fun restoreFallbackCookiesIfNeeded(agentId: String, targetUrl: String) {
        if (isMultiProfileSupported()) return
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            clearCookiesSuspend(cm)
            val vaultJson = apiKeyStore.loadSecret(COOKIE_VAULT_PREFIX + agentId) ?: return@withContext
            runCatching {
                val obj = JSONObject(vaultJson)
                val origin = obj.optString("origin").ifBlank { extractOrigin(targetUrl).orEmpty() }
                val pairs = obj.optJSONArray("cookies") ?: return@runCatching
                for (i in 0 until pairs.length()) {
                    val c = pairs.optString(i).trim()
                    if (c.isNotEmpty() && origin.isNotEmpty()) {
                        cm.setCookie(origin, c)
                    }
                }
                cm.flush()
            }
        }
    }

    /** Snapshots updated fallback cookies back into Keystore in single-profile mode. */
    suspend fun snapshotFallbackCookiesIfNeeded(agentId: String, targetUrl: String) {
        if (isMultiProfileSupported()) return
        withContext(Dispatchers.Main) {
            val origin = extractOrigin(targetUrl) ?: return@withContext
            val raw = runCatching { CookieManager.getInstance().getCookie(origin) }.getOrNull().orEmpty()
            if (raw.isNotBlank()) {
                saveFallbackVault(agentId, origin, raw)
            }
        }
    }

    /**
     * Lightweight non-WebView session check used by `OrchestratorService` heartbeats
     * and `ping()` — zero Chromium spin-up, zero battery drain.
     */
    suspend fun checkSessionHealth(agentId: String, targetUrl: String?): Boolean = withContext(Dispatchers.Main) {
        val current = sessionFor(agentId, targetUrl)
        if (current.isPaused) return@withContext false
        if (current.status != WebSessionStatus.LOGGED_IN) return@withContext false
        val origin = extractOrigin(current.chatUrl) ?: return@withContext false
        if (!isMultiProfileSupported() && !apiKeyStore.hasSecret(COOKIE_VAULT_PREFIX + agentId)) {
            val liveCookie = runCatching { CookieManager.getInstance().getCookie(origin) }.getOrNull()
            if (liveCookie.isNullOrBlank()) {
                markSessionExpired(agentId)
                return@withContext false
            }
        }
        updateAndPersistSession(current.copy(lastVerifiedAtMillis = System.currentTimeMillis()))
        true
    }

    fun markSessionExpired(agentId: String) {
        val current = _sessions.value[agentId] ?: WebAccountSession(agentId = agentId)
        updateAndPersistSession(current.copy(status = WebSessionStatus.SESSION_EXPIRED))
    }

    /** v1.7.1: auth wall seen by the classifier. Never wipes cookies/storage. */
    fun markNeedsLogin(agentId: String) {
        val current = _sessions.value[agentId] ?: WebAccountSession(agentId = agentId)
        updateAndPersistSession(current.copy(status = WebSessionStatus.NEEDS_LOGIN))
    }

    /** Remaining circuit-breaker pause for [agentId], 0 when closed. */
    fun breakerRemainingMillis(agentId: String): Long {
        val until = breakerUntilMillis[agentId] ?: return 0L
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0L) {
            breakerUntilMillis.remove(agentId)
            consecutiveFailures.remove(agentId)
            publishBreaker()
            return 0L
        }
        return remaining
    }

    fun recordWebSuccess(agentId: String) {
        consecutiveFailures.remove(agentId)
        breakerUntilMillis.remove(agentId)
        publishBreaker()
    }

    /** Returns true when this failure opened the breaker. */
    fun recordWebFailure(agentId: String): Boolean {
        val count = (consecutiveFailures[agentId] ?: 0) + 1
        consecutiveFailures[agentId] = count
        if (count >= BREAKER_FAILURES) {
            breakerUntilMillis[agentId] = System.currentTimeMillis() + BREAKER_PAUSE_MILLIS
            publishBreaker()
            return true
        }
        return false
    }

    fun markLoggedIn(agentId: String, chatUrl: String? = null) {
        val current = sessionFor(agentId, chatUrl)
        updateAndPersistSession(
            current.copy(
                status = WebSessionStatus.LOGGED_IN,
                lastVerifiedAtMillis = System.currentTimeMillis(),
            ),
        )
    }

    fun setPaused(agentId: String, paused: Boolean) {
        val current = sessionFor(agentId)
        updateAndPersistSession(current.copy(isPaused = paused))
        if (paused) {
            scope.launch { releaseWebView(agentId) }
        }
    }

    fun isPaused(agentId: String): Boolean = _sessions.value[agentId]?.isPaused == true

    /**
     * Acquires a per-agent hidden [WebView] on [Dispatchers.Main], runs [block],
     * pauses rendering immediately afterwards, and schedules idle eviction.
     */
    suspend fun <T> withHeadlessWebView(
        agentId: String,
        block: suspend (WebView) -> T,
    ): T {
        // v1.7.1 lazy pool cap: evict the least-recently-used idle
        // WebView before creating a new one; if both slots are busy,
        // wait for a slot instead of spawning a 3rd renderer.
        var entry: ManagedHeadlessEntry? = null
        while (entry == null) {
            entry = withContext(Dispatchers.Main) {
                val existing = headlessPool[agentId]
                when {
                    existing != null -> {
                        existing.inUse = true
                        existing.lastUsedAtMillis = System.currentTimeMillis()
                        existing
                    }
                    headlessPool.size < MAX_LIVE_WEBVIEWS -> createHeadlessEntryMain(agentId)
                    else -> {
                        val lru = headlessPool.entries
                            .filter { !it.value.inUse }
                            .minByOrNull { it.value.lastUsedAtMillis }
                        if (lru != null) {
                            destroyPooledWebViewMain(lru.key)
                            createHeadlessEntryMain(agentId)
                        } else {
                            null // both busy: wait below
                        }
                    }
                }
            }
            if (entry == null) delay(500L)
        }
        val activeEntry = entry ?: error("webview_pool_unavailable")
        withContext(Dispatchers.Main) {
            // v1.7.1 anti-throttling: keep the working WebView VISIBLE
            // (never GONE) at near-zero alpha, resumed, timers running,
            // so Chromium does not freeze rAF/setTimeout/DOM streaming.
            runCatching {
                activeEntry.webView.visibility = View.VISIBLE
                activeEntry.webView.alpha = 0.01f
                activeEntry.webView.onResume()
                activeEntry.webView.resumeTimers()
            }
        }
        return try {
            block(activeEntry.webView)
        } finally {
            withContext(Dispatchers.Main) {
                activeEntry.inUse = false
                activeEntry.lastUsedAtMillis = System.currentTimeMillis()
                // Per-WebView pause (never pauseTimers(), which is process-global).
                runCatching { activeEntry.webView.onPause() }
                runCatching { cookieManagerFor(agentId).flush() }
            }
        }
    }

    private fun createHeadlessEntryMain(agentId: String): ManagedHeadlessEntry {
        // v1.7.4 (Carbon): refuse background visibility while pooled,
        // so Chromium does not freeze timers/streaming for warm slots.
        val wv = object : WebView(appContext) {
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(View.VISIBLE)
            }
        }
        configureIsolatedWebView(agentId, wv)
        wv.visibility = View.VISIBLE
        wv.alpha = 0.01f
        wv.layout(0, 0, 1080, 1920)
        wv.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Renderer killed (RAM): drop the dead view; a fresh one
                // is created lazily on this agent's next turn. Profile
                // cookies/storage on disk are untouched.
                handleRenderProcessGone(agentId, view)
                return true
            }
        }
        val created = ManagedHeadlessEntry(webView = wv, inUse = true)
        headlessPool[agentId] = created
        ensureIdleCleanupLoop()
        return created
    }

    /** v1.7.1: renderer died; forget that WebView (session data stays). */
    fun handleRenderProcessGone(agentId: String, view: WebView?) {
        val pooled = headlessPool[agentId]
        if (pooled != null && (view == null || pooled.webView === view)) {
            headlessPool.remove(agentId)
            runCatching { pooled.webView.destroy() }
        }
    }

    /**
     * v1.7.1 interactive session dialog: mount THIS agent's pooled
     * WebView when idle so the user sees/fixes the real page (login,
     * banner). Returns (webView, isPooled). When a job is using it, a
     * separate WebView on the same isolated profile is returned.
     */
    fun obtainInteractiveWebView(agentId: String): Pair<WebView, Boolean> {
        val pooled = headlessPool[agentId]
        if (pooled != null && !pooled.inUse) {
            pooled.inUse = true
            pooled.lastUsedAtMillis = System.currentTimeMillis()
            runCatching {
                (pooled.webView.parent as? ViewGroup)?.removeView(pooled.webView)
                pooled.webView.alpha = 1f
                pooled.webView.visibility = View.VISIBLE
                pooled.webView.onResume()
                pooled.webView.resumeTimers()
                // A human is driving now: auto-approve must not click.
                pooled.webView.evaluateJavascript(AutoApproveScript.DISARM_JS, null)
            }
            return pooled.webView to true
        }
        val wv = WebView(appContext)
        configureIsolatedWebView(agentId, wv)
        return wv to false
    }

    /** Counterpart of [obtainInteractiveWebView]; pooled views survive. */
    fun releaseInteractiveWebView(agentId: String, webView: WebView, isPooled: Boolean) {
        runCatching { cookieManagerFor(agentId).flush() }
        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
        if (isPooled) {
            val pooled = headlessPool[agentId]
            if (pooled != null && pooled.webView === webView) {
                pooled.inUse = false
                pooled.lastUsedAtMillis = System.currentTimeMillis()
                runCatching {
                    webView.alpha = 0.01f
                    webView.onPause()
                }
                return
            }
        }
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
    }

    /** Evicts idle hidden WebViews older than [maxIdleMillis] to protect battery & RAM. */
    suspend fun trimIdleWebViews(maxIdleMillis: Long = IDLE_EVICT_MILLIS) = withContext(Dispatchers.Main) {
        val now = System.currentTimeMillis()
        val candidates = headlessPool.entries.filter { (_, entry) ->
            !entry.inUse && (now - entry.lastUsedAtMillis >= maxIdleMillis)
        }
        for ((agentId, _) in candidates) {
            destroyPooledWebViewMain(agentId)
        }
    }

    suspend fun releaseWebView(agentId: String) = withContext(Dispatchers.Main) {
        destroyPooledWebViewMain(agentId)
    }

    suspend fun releaseAllWebViews() = withContext(Dispatchers.Main) {
        val ids = headlessPool.keys.toList()
        for (id in ids) {
            destroyPooledWebViewMain(id)
        }
        idleCleanupJob?.cancel()
        idleCleanupJob = null
    }

    /** Full logout / deletion cleanup: destroys WebView, wipes profile cookies/storage & disk dir. */
    suspend fun clearAccountSession(agentId: String, removeMetadata: Boolean = false) = withContext(Dispatchers.Main) {
        destroyPooledWebViewMain(agentId)
        apiKeyStore.deleteSecret(COOKIE_VAULT_PREFIX + agentId)
        runCatching {
            val cm = cookieManagerFor(agentId)
            clearCookiesSuspend(cm)
            cm.flush()
        }
        runCatching { webStorageFor(agentId).deleteAllData() }
        if (removeMetadata && isMultiProfileSupported()) {
            runCatching { ProfileStore.getInstance().deleteProfile(profileNameFor(agentId)) }
        }
        if (removeMetadata) {
            runCatching { sessionDir(agentId).deleteRecursively() }
            _sessions.value = _sessions.value - agentId
        } else {
            val prev = sessionFor(agentId)
            updateAndPersistSession(
                prev.copy(
                    status = WebSessionStatus.LOGIN_REQUIRED,
                    isPaused = false,
                    lastVerifiedAtMillis = null,
                ),
            )
        }
    }

    private fun ensureIdleCleanupLoop() {
        if (idleCleanupJob?.isActive == true) return
        idleCleanupJob = scope.launch {
            while (headlessPool.isNotEmpty()) {
                delay(30_000L)
                trimIdleWebViews(IDLE_EVICT_MILLIS)
            }
        }
    }

    private fun destroyPooledWebViewMain(agentId: String) {
        val removed = headlessPool.remove(agentId) ?: return
        runCatching {
            removed.webView.stopLoading()
            removed.webView.loadUrl("about:blank")
            removed.webView.onPause()
            removed.webView.clearHistory()
            removed.webView.destroy()
        }
    }

    private suspend fun clearCookiesSuspend(cm: CookieManager) {
        suspendCancellableCoroutine<Unit> { cont ->
            cm.removeAllCookies {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private fun saveFallbackVault(agentId: String, origin: String, rawCookieHeader: String) {
        val arr = JSONArray()
        rawCookieHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
        val payload = JSONObject()
            .put("origin", origin)
            .put("cookies", arr)
            .toString()
        apiKeyStore.saveSecret(COOKIE_VAULT_PREFIX + agentId, payload)
    }

    private fun updateAndPersistSession(session: WebAccountSession) {
        _sessions.value = _sessions.value + (session.agentId to session)
        runCatching {
            val file = File(sessionDir(session.agentId), "meta.json")
            val json = JSONObject()
                .put("agentId", session.agentId)
                .put("status", session.status.name)
                .put("isPaused", session.isPaused)
                .put("chatUrl", session.chatUrl)
                .put("rotateThreadOnce", session.rotateThreadOnce)
                .put("lastVerifiedAtMillis", session.lastVerifiedAtMillis ?: JSONObject.NULL)
            file.writeText(json.toString())
        }
    }

    private fun loadPersistedMetadata() {
        val root = File(appContext.filesDir, "webview_sessions")
        if (!root.exists()) return
        val loaded = mutableMapOf<String, WebAccountSession>()
        root.listFiles()?.forEach { dir ->
            val meta = File(dir, "meta.json")
            if (meta.isFile) {
                runCatching {
                    val obj = JSONObject(meta.readText())
                    val id = obj.optString("agentId").ifBlank { dir.name }
                    val status = runCatching {
                        WebSessionStatus.valueOf(obj.optString("status", WebSessionStatus.LOGIN_REQUIRED.name))
                    }.getOrDefault(WebSessionStatus.LOGIN_REQUIRED)
                    val lastAt = if (obj.isNull("lastVerifiedAtMillis")) null else obj.optLong("lastVerifiedAtMillis")
                    loaded[id] = WebAccountSession(
                        agentId = id,
                        status = status,
                        isPaused = obj.optBoolean("isPaused", false),
                        chatUrl = normalizeUrl(obj.optString("chatUrl")),
                        rotateThreadOnce = obj.optBoolean("rotateThreadOnce", false),
                        lastVerifiedAtMillis = lastAt,
                    )
                }
            }
        }
        _sessions.value = loaded
    }

    private fun sessionDir(agentId: String): File {
        val safe = agentId.replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        return File(appContext.filesDir, "webview_sessions/$safe").apply { mkdirs() }
    }


    /**
     * Enterprise v1.5 — export active Cookie header for [agentId] at its
     * chat origin. SENSITIVE: caller must mask by default, confirm before
     * copy, and never log the value.
     */
    suspend fun exportCookieHeader(agentId: String, targetUrl: String?): String? =
        withContext(Dispatchers.Main) {
            val origin = extractOrigin(normalizeUrl(targetUrl)) ?: return@withContext null
            runCatching { cookieManagerFor(agentId).getCookie(origin) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: apiKeyStore.loadSecret(COOKIE_VAULT_PREFIX + agentId)?.let { vault ->
                    runCatching {
                        val arr = JSONObject(vault).optJSONArray("cookies") ?: return@runCatching null
                        (0 until arr.length()).map { arr.optString(it) }
                            .filter { it.isNotBlank() }.joinToString("; ")
                            .takeIf { it.isNotBlank() }
                    }.getOrNull()
                }
        }

    /**
     * Enterprise v1.5 — import a Cookie header string for instant auth.
     * Stored encrypted in the Keystore vault + set into the profile
     * CookieManager. Returns cookie pair count, 0 on failure.
     */
    suspend fun importCookieHeader(agentId: String, targetUrl: String?, header: String): Int =
        withContext(Dispatchers.Main) {
            val origin = extractOrigin(normalizeUrl(targetUrl)) ?: return@withContext 0
            val pairs = header.split(";").map { it.trim() }.filter { it.contains("=") }
            if (pairs.isEmpty()) return@withContext 0
            val cm = cookieManagerFor(agentId)
            pairs.forEach { pair -> runCatching { cm.setCookie(origin, pair) } }
            runCatching { cm.flush() }
            saveFallbackVault(agentId, origin, pairs.joinToString("; "))
            markLoggedIn(agentId, normalizeUrl(targetUrl))
            pairs.size
        }

    fun normalizeUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            trimmed
        } else {
            Provider.MUSE_WEB.defaultEndpoint()
        }
    }

    private fun extractOrigin(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching {
            val uri = Uri.parse(url)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port"
        }.getOrNull()
    }
}
