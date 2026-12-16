package com.bubu.agentworkspace.ai.adapter

import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Headless WebView Automation Adapter for web-only AI accounts
 * (e.g. Muse via WebView) without official REST APIs.
 *
 * v1.7.1 (Gemini Carbon consultation):
 * - The AW-XXXXXXXX marker is ONLY a DOM anchor in the user bubble
 *   ("[Ref: AW-...]"); the assistant is never forced to repeat it.
 *   The reply is the first assistant node AFTER that anchor in DOM
 *   order. Fail-closed: an unverified reply is rejected, never an
 *   old message dressed up as a new one.
 * - composer_not_found runs a JS classifier first (url, readyState,
 *   hasComposer, isAuthWall, hasBlockingModal) and never wipes
 *   cookies/storage. Auth wall -> NEEDS_LOGIN + "Buka Sesi Agen",
 *   0 retry. Modal / stray URL -> max 1 soft navigation.
 * - Two-phase polling: ack max 20s (user bubble + streaming/new
 *   assistant bubble), then streaming poll 800ms, hard cap 120s,
 *   done when text stable 2.5s and generating indicator gone.
 * - Timeout: max 1 retry, and only after checking the AW bubble is
 *   NOT already in the DOM (never send the prompt twice). Two
 *   consecutive failures open a 5-minute circuit breaker in
 *   [WebViewSessionManager]; @all then skips instantly with a warning.
 */
class WebViewAgentAdapter(
    override val agentId: String,
    private val chatUrl: String,
    private val systemPrompt: String? = null,
    private val sessionManager: WebViewSessionManager,
    private val usageRecorder: UsageRecorder,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : AgentAdapter {

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 260_000L // v1.7.10 Carbon low: outer watchdog, internal budget < outer
        private const val PAGE_LOAD_TIMEOUT_MILLIS = 25_000L
        private const val POLL_INTERVAL_MILLIS = 800L
        private const val ACK_TIMEOUT_MILLIS = 18_000L // v1.7.10
        private const val STREAM_HARD_CAP_MILLIS = 160_000L // v1.7.10 Carbon low: stream total incl reload
        private const val FIRST_TOKEN_MILLIS = 45_000L
        private const val STALL_MILLIS = 30_000L
        private const val STABLE_MILLIS = 2_500L
        // v1.7.2 telemetry + adaptive timeout per agent, from the last
        // successful turn latency / ack latency of THAT agent.
        private val lastSuccessMillis = java.util.concurrent.ConcurrentHashMap<String, Long>()
        // v1.7.6 freshness: hashes of replies already accepted for
        // this agent in this app session; an identical text can
        // never be accepted again as a fresh reply.
        private val acceptedReplyHashes =
            java.util.concurrent.ConcurrentHashMap<String, MutableSet<Int>>()
        // v1.7.6-fix: 80 (was 160) — a short mandor ticket list is
        // substantive; the 44-char junk class is still rejected.
        private const val MIN_FRESH_REPLY_CHARS = 80
        private const val MIN_ACK_REPLY_CHARS = 20
        private val lastAckMillis = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }

    private fun adaptiveAckMillis(): Long =
        lastAckMillis[agentId]?.let { (it * 2).coerceIn(ACK_TIMEOUT_MILLIS, 18_000L) }
            ?: ACK_TIMEOUT_MILLIS

    private fun adaptiveStreamCapMillis(): Long =
        // v1.7.5: hard cap 210s; stall/first-token timers cut dead
        // streams early, active long replies (Riset/QA) may finish.
        lastSuccessMillis[agentId]?.let { (it * 3 / 2).coerceIn(120_000L, STREAM_HARD_CAP_MILLIS) }
            ?: STREAM_HARD_CAP_MILLIS

    val isPaused: Boolean
        get() = sessionManager.isPaused(agentId)

    fun pause() {
        sessionManager.setPaused(agentId, true)
    }

    fun resume() {
        sessionManager.setPaused(agentId, false)
    }

    @Volatile private var lastPingError: String? = null
    override suspend fun pingErrorDetail(): String? = lastPingError

    /**
     * v1.7.6 ping: real read-only pre-flight on the isolated
     * WebView (composer/auth/streaming), never sends a chat,
     * never wipes session. If the agent mutex is busy, report
     * "sibuk" immediately instead of queueing silently.
     */
    override suspend fun ping(): Boolean {
        if (!sessionManager.checkSessionHealth(agentId, chatUrl)) {
            lastPingError = "sesi web belum login / berakhir / dijeda"
            return false
        }
        val mutex = sessionManager.mutexForAgent(agentId)
        if (!mutex.tryLock()) {
            lastPingError = "sibuk: agen sedang bekerja, ping tidak antre"
            return false
        }
        return try {
            val pingTarget = sessionManager.sessionFor(agentId, chatUrl).chatUrl
            val ok = withTimeoutOrNull(25_000L) {
                sessionManager.withHeadlessWebView(agentId) { webView ->
                    ensureChatPageLoaded(webView, pingTarget)
                    var state = evalJson(webView, buildInspectJs("PING"))
                    var waited = 0L
                    while (!state.optBoolean("hasComposer", false) &&
                        !state.optBoolean("isAuthWall", false) && waited < 8_000L
                    ) {
                        delay(700L); waited += 700L
                        state = evalJson(webView, buildInspectJs("PING"))
                    }
                    when {
                        state.optBoolean("isAuthWall", false) -> {
                            sessionManager.markNeedsLogin(agentId)
                            lastPingError = "needs_login: dinding login terdeteksi — tekan Buka Sesi Agen"
                            false
                        }
                        state.optBoolean("hasComposer", false) -> {
                            lastPingError = null
                            true
                        }
                        else -> {
                            lastPingError = "composer tidak ditemukan (url=${state.optString("url", "?")}) — Buka Sesi Agen untuk cek manual"
                            false
                        }
                    }
                }
            }
            if (ok == null) {
                lastPingError = "WebView tidak merespons dalam 25 detik"
                false
            } else ok
        } catch (e: Exception) {
            lastPingError = "ping gagal: ${e.javaClass.simpleName}"
            false
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (sessionManager.isPaused(agentId)) {
            return AdapterResult(ok = false, error = "adapter_paused")
        }
        val session = sessionManager.sessionFor(agentId, chatUrl)
        if (session.status == WebSessionStatus.LOGIN_REQUIRED) {
            return AdapterResult(ok = false, error = "web_login_required")
        }
        if (session.status == WebSessionStatus.NEEDS_LOGIN) {
            return AdapterResult(
                ok = false,
                error = "needs_login: sesi perlu login — tekan Buka Sesi Agen untuk agen ini",
            )
        }
        if (session.status == WebSessionStatus.SESSION_EXPIRED) {
            return AdapterResult(ok = false, error = "session_expired")
        }
        val breakerMs = sessionManager.breakerRemainingMillis(agentId)
        if (breakerMs > 0L) {
            return AdapterResult(
                ok = false,
                error = "circuit_breaker_open: agen dijeda sisa ${breakerMs / 1000L} detik " +
                    "setelah 2 kegagalan beruntun — tekan tombol Coba lagi sekarang " +
                    "di banner Office, tunggu jeda habis, atau Buka Sesi Agen",
            )
        }

        val marker = "AW-" + java.util.UUID.randomUUID().toString().take(8).uppercase()
        // v1.7.6 freshness contract (Carbon): marker is the DOM
        // anchor AND the model must start its reply with the ACK
        // token, proving the reply belongs to THIS request.
        val fullPrompt = buildEffectivePrompt(text) +
            "\n\n[REQ:$marker] Wajib awali baris pertama jawaban persis dengan: [ACK:$marker]" +
            " dan wajib akhiri baris terakhir jawaban persis dengan: [END:$marker]"
        if (fullPrompt.isBlank()) {
            return AdapterResult(ok = false, error = "empty_prompt")
        }

        return sessionManager.mutexForAgent(agentId).withLock {
            if (!sessionManager.isMultiProfileSupported()) {
                sessionManager.fallbackCookieMutex.withLock {
                    executeWebTurn(fullPrompt, session.chatUrl, started, useFallbackSwap = true, marker = marker)
                }
            } else {
                executeWebTurn(fullPrompt, session.chatUrl, started, useFallbackSwap = false, marker = marker)
            }
        }
    }

    private fun fail(startedMillis: Long, error: String): AdapterResult =
        AdapterResult(ok = false, responseMillis = System.currentTimeMillis() - startedMillis, error = error)

    private suspend fun executeWebTurn(
        prompt: String,
        targetUrl: String,
        startedMillis: Long,
        useFallbackSwap: Boolean,
        marker: String,
    ): AdapterResult {
        return try {
            if (useFallbackSwap) {
                sessionManager.restoreFallbackCookiesIfNeeded(agentId, targetUrl)
            }
            // v1.7.10 Carbon low: telemetri terakhir di luar
            // withTimeoutOrNull agar outer timeout tidak menghapus bukti.
            val lastTelemetry = java.util.concurrent.atomic.AtomicReference("phase=START")
            // v1.7.14 Carbon low: recycle ONLY this agent's pooled
            // WebView before rotation (profile/cookies on disk stay),
            // so a wedged giant-thread renderer cannot block JS.
            if (sessionManager.isRotatePending(agentId)) {
                // v1.7.16 Carbon low: destroy ALL pooled WebViews
                // (sessions/cookies on disk stay for every agent)
                // and cool down 3s so Waydroid reaps the old
                // sandboxed renderer before a fresh one attaches.
                sessionManager.releaseAllWebViews()
                delay(3_000L)
            }
            val timedResult = withTimeoutOrNull(timeoutMillis) {
                sessionManager.withHeadlessWebView(agentId) { webView ->
                    // v1.7.13 Carbon low: explicit one-shot rotation
                    // for this agent only. Fail fast instead of
                    // sending into the giant old thread.
                    var effectiveTarget = targetUrl
                    if (sessionManager.isRotatePending(agentId)) {
                        lastTelemetry.set("phase=ROTATE:NEW_THREAD elapsedMs=${System.currentTimeMillis() - startedMillis}")
                        val rotated = rotateToNewThread(webView, targetUrl)
                        if (rotated == null) {
                            return@withHeadlessWebView fail(
                                startedMillis,
                                "rotation_new_thread_failed [telemetri ${lastTelemetry.get()} $lastRotationTelemetry]",
                            )
                        }
                        effectiveTarget = rotated
                        sessionManager.pinChatUrl(agentId, rotated)
                    }
                    ensureChatPageLoaded(webView, effectiveTarget)

                    // 1. Classify the page; wait briefly for SPA hydration
                    //    while the baseline (message count/last text) settles.
                    lastTelemetry.set("phase=HYDRATE:INSPECT_BASE elapsedMs=${System.currentTimeMillis() - startedMillis}")
                    var state = evalJson(webView, buildInspectJs(marker))
                    if (state.optBoolean("evalTimeout", false)) {
                        // v1.7.12 Carbon low: pre-submit aman reload
                        // sekali (cookie/sesi utuh), inspect ulang,
                        // baru fail cepat bila tetap hang.
                        lastTelemetry.set("phase=HYDRATE:RELOAD_ONCE elapsedMs=${System.currentTimeMillis() - startedMillis}")
                        loadAndWait(webView, targetUrl)
                        state = evalJson(webView, buildInspectJs(marker))
                        if (state.optBoolean("evalTimeout", false)) {
                            return@withHeadlessWebView fail(startedMillis, "webview_js_eval_timeout_pre_submit [telemetri ${lastTelemetry.get()}]")
                        }
                    }
                    var stableBaseline = 0
                    var baselineKey = ""
                    var waitedMs = 0L
                    while (waitedMs < 12_000L) {
                        if (state.optBoolean("isAuthWall", false)) break
                        val key = state.optInt("messageCount", 0).toString() + "|" +
                            state.optString("lastText", "").hashCode().toString()
                        if (state.optBoolean("hasComposer", false) && key == baselineKey) {
                            stableBaseline++
                            if (stableBaseline >= 2) break
                        } else {
                            baselineKey = key
                            stableBaseline = 0
                        }
                        delay(700L); waitedMs += 700L
                        state = evalJson(webView, buildInspectJs(marker))
                    }

                    // 2. Auth wall: NEEDS_LOGIN, 0 retry, session untouched.
                    if (state.optBoolean("isAuthWall", false)) {
                        sessionManager.markNeedsLogin(agentId)
                        return@withHeadlessWebView fail(
                            startedMillis,
                            "needs_login: halaman login terdeteksi (${state.optString("url", "")}) — tekan Buka Sesi Agen",
                        )
                    }

                    // 3. No composer: classifier decides. Modal or stray
                    //    URL -> ONE soft navigation + page-finished +
                    //    hydration, then re-classify. Cookies stay.
                    if (!state.optBoolean("hasComposer", false)) {
                        softNavigate(webView, targetUrl)
                        state = evalJson(webView, buildInspectJs(marker))
                        if (state.optBoolean("isAuthWall", false)) {
                            sessionManager.markNeedsLogin(agentId)
                            return@withHeadlessWebView fail(
                                startedMillis,
                                "needs_login: halaman login terdeteksi (${state.optString("url", "")}) — tekan Buka Sesi Agen",
                            )
                        }
                        if (!state.optBoolean("hasComposer", false)) {
                            return@withHeadlessWebView fail(
                                startedMillis,
                                "composer_not_found (url=${state.optString("url", "?")}, " +
                                    "ready=${state.optString("readyState", "?")}, " +
                                    "modal=${state.optBoolean("hasBlockingModal", false)}) — Buka Sesi Agen untuk cek manual",
                            )
                        }
                    }

                    // 4. Submit once, then ack/stream phases. One retry
                    //    total, only if the AW bubble never reached DOM.
                    // v1.7.5 baseline for lastText/body fallback.
                    val baselineLastText = state.optString("lastText", "")
                    val baselineHashes = mutableSetOf<Int>()
                    state.optJSONArray("nodeHashes")?.let { arr ->
                        for (i in 0 until arr.length()) baselineHashes.add(arr.optInt(i))
                    }
                    val acceptedHashes = acceptedReplyHashes.getOrPut(agentId) {
                        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
                    }
                    val baselineBodyLen = state.optInt("bodyTextLen", 0)
                    val baselineMessageCount = state.optInt("messageCount", 0)
                    // Pre-flight auth (read-only): login CTA / captcha
                    // with no composer = needs_login, fail fast, no wipe.
                    if ((state.optBoolean("hasLoginCta", false) ||
                            state.optBoolean("hasCaptcha", false)) &&
                        !state.optBoolean("hasComposer", false)
                    ) {
                        sessionManager.markNeedsLogin(agentId)
                        return@withHeadlessWebView fail(startedMillis, "needs_login: dinding login/verifikasi terdeteksi — tekan Buka Sesi Agen")
                    }
                    var submitted = false
                    var attempt = 0
                    while (true) {
                        attempt++
                        if (!submitted) {
                            lastTelemetry.set("phase=SUBMIT:DISPATCH elapsedMs=${System.currentTimeMillis() - startedMillis}")
                            val injected = evalJson(webView, buildSubmitPromptJs(prompt))
                            if (injected.optBoolean("evalTimeout", false)) {
                                return@withHeadlessWebView fail(startedMillis, "webview_eval_timeout_post_submit_uncertain [telemetri ${lastTelemetry.get()}]")
                            }
                            if (!injected.optBoolean("ok", false)) {
                                val err = injected.optString("error", "composer_not_found")
                                if (err == "session_expired") sessionManager.markNeedsLogin(agentId)
                                return@withHeadlessWebView fail(startedMillis, err)
                            }
                            submitted = true
                        }
                        // Phase 1: ack (user bubble + streaming/new reply).
                        val ackStarted = System.currentTimeMillis()
                        val ackDeadline = ackStarted + adaptiveAckMillis()
                        var ackPolls = 0
                        var ackMaxReplyLen = 0
                        var acked = false
                        var anchorSeen = false
                        var anchorSeenSince = 0L
                        var anchorInComposer = false
                        var sendRetries = 0
                        // v1.7.25 Carbon low: snapshot poll ACK terakhir
                        // untuk verifikasi terkirim vs baseline.
                        var ackMsgCount = baselineMessageCount
                        var ackBodyLen = baselineBodyLen
                        var ackComposerLen = 0
                        var ackStreaming = false
                        while (System.currentTimeMillis() < ackDeadline) {
                            delay(POLL_INTERVAL_MILLIS)
                            ackPolls++
                            // Auto-approve tick: an approval card here
                            // would otherwise stall the agent (bengong).
                            sessionManager.scanAutoApprove(webView, agentId)
                            val poll = evalJson(webView, buildInspectJs(marker))
                            lastTelemetry.set("phase=ACK_$attempt elapsedMs=${System.currentTimeMillis() - startedMillis} anchorCount=${poll.optInt("anchorCount", 0)} composerLen=${poll.optInt("composerLen", 0)} composerMarker=${poll.optBoolean("composerHasMarker", false)} sendDisabled=${poll.optBoolean("sendDisabled", true)} msgCount=${poll.optInt("messageCount", 0)} bodyLen=${poll.optInt("bodyTextLen", 0)} url=${poll.optString("url", "").take(90)}")
                            if (poll.optBoolean("isAuthWall", false)) {
                                sessionManager.markNeedsLogin(agentId)
                                return@withHeadlessWebView fail(startedMillis, "needs_login: sesi berakhir — tekan Buka Sesi Agen")
                            }
                            anchorSeen = poll.optBoolean("anchorFound", false)
                            anchorInComposer = poll.optBoolean("anchorInComposer", false)
                            ackMsgCount = poll.optInt("messageCount", baselineMessageCount)
                            ackBodyLen = poll.optInt("bodyTextLen", baselineBodyLen)
                            ackComposerLen = poll.optInt("composerLen", 0)
                            ackStreaming = poll.optBoolean("streaming", false)
                            // v1.7.4 fase verify (konsep broadcast
                            // detect-insert-send-verify): marker masih
                            // di composer = prompt BELUM terkirim
                            // (innerText lama tak memicu React / tombol
                            // send belum aktif). Klik send lagi, jangan
                            // insert ulang, maks 2x.
                            if (anchorInComposer && !anchorSeen &&
                                !poll.optBoolean("streaming", false) &&
                                poll.optString("replyText", "").isBlank() &&
                                System.currentTimeMillis() - ackStarted > 4_000L &&
                                sendRetries < 2
                            ) {
                                sendRetries++
                                evalJson(webView, buildSendOnlyJs())
                            }
                            if (anchorSeen && anchorSeenSince == 0L) {
                                anchorSeenSince = System.currentTimeMillis()
                            }
                            // v1.7.6-fix: prompt bubble is in DOM but the
                            // streaming indicator/reply is slow to render.
                            // Do not burn the whole ack budget: move to
                            // the stream re-poll phase (no prompt resend).
                            if (anchorSeen && anchorSeenSince > 0L &&
                                System.currentTimeMillis() - anchorSeenSince > 8_000L
                            ) {
                                acked = true
                                break
                            }
                            ackMaxReplyLen = maxOf(ackMaxReplyLen, poll.optString("replyText", "").length)
                            if (anchorSeen &&
                                (poll.optBoolean("streaming", false) ||
                                    poll.optString("replyText", "").isNotBlank())
                            ) {
                                acked = true
                                lastAckMillis[agentId] = System.currentTimeMillis() - ackStarted
                                break
                            }
                        }
                        // v1.7.25 Carbon low (kasus DevOps 16 Des):
                        // composer kosong BUKAN bukti terkirim. Thread
                        // terbukti utuh (msg/body tidak berubah, tidak
                        // streaming) = insert/submit gagal diam-diam,
                        // aman re-insert sekali, lalu fail cepat —
                        // jangan bakar 100 detik stream-empty.
                        val ackBodyDelta = ackBodyLen - baselineBodyLen
                        // replyText terisi = thread berubah walau
                        // msgCount/bodyLen inspect 0 (Planner 16 Des).
                        val threadUntouched = !anchorSeen && !ackStreaming &&
                            ackMaxReplyLen == 0 &&
                            ackMsgCount <= baselineMessageCount && ackBodyDelta < 8
                        if (!acked && threadUntouched && attempt < 2) {
                            submitted = false
                            continue
                        }
                        if (!acked && threadUntouched) {
                            val code = if (anchorInComposer || ackComposerLen > 0) {
                                "webview_submit_stuck"
                            } else {
                                "webview_ack_unverified"
                            }
                            return@withHeadlessWebView fail(startedMillis, "$code [telemetri ackMs=${System.currentTimeMillis() - ackStarted} polls=$ackPolls attempts=$attempt maxReplyLen=$ackMaxReplyLen anchor=$anchorSeen anchorInComposer=$anchorInComposer sendRetries=$sendRetries msgBase=$baselineMessageCount msgNow=$ackMsgCount bodyBase=$baselineBodyLen bodyNow=$ackBodyLen bodyDelta=$ackBodyDelta compLen=$ackComposerLen streaming=$ackStreaming ${lastTelemetry.get()}]")
                        }
                        // Ada bukti thread berubah (anchor/streaming/
                        // msg/body naik) -> prompt terkirim, fase stream.
                        // Phase 2: streaming, 800ms poll, 120s hard cap,
                        // done = stable 2.5s + generating indicator gone.
                        val streamStarted = System.currentTimeMillis()
                        val streamCap = adaptiveStreamCapMillis()
                        var streamDeadline = streamStarted + streamCap
                        var streamEmptyRetried = false
                        var reloadedOnce = false
                        var lastProgressAt = System.currentTimeMillis()
                        var lastProgressLen = 0
                        var streamPolls = 0
                        var streamMaxReplyLen = 0
                        var lastStreaming = false
                        var lastReplySource = "none"
                        var lastHasAck = false
                        var lastStaleReason = "-"
                        var lastBodyDelta = 0
                        var lastAnchorCount = 0
                        var lastTextLenSeen = 0
                        var lastMsgCount = 0
                        var lastComposerLen = 0
                        var lastUrlSeen = ""
                        var lastComposerMarker = false
                        var lastSendDisabled = true
                        var lastText = ""
                        var stableSince = 0L
                        while (System.currentTimeMillis() < streamDeadline) {
                            delay(POLL_INTERVAL_MILLIS)
                            streamPolls++
                            // Auto-approve tick: tool-approval cards
                            // mid-stream must not stall the relay.
                            sessionManager.scanAutoApprove(webView, agentId)
                            val poll = evalJson(webView, buildInspectJs(marker, scroll = streamPolls % 4 == 0))
                            lastTelemetry.set("phase=STREAM elapsedMs=${System.currentTimeMillis() - startedMillis} streamMs=${System.currentTimeMillis() - streamStarted} polls=$streamPolls anchorCount=${poll.optInt("anchorCount", 0)} composerLen=${poll.optInt("composerLen", 0)} composerMarker=${poll.optBoolean("composerHasMarker", false)} sendDisabled=${poll.optBoolean("sendDisabled", true)} msgCount=${poll.optInt("messageCount", 0)} bodyDelta=${poll.optInt("bodyTextLen", 0) - baselineBodyLen} rawBodyLen=${poll.optInt("rawBodyLen", 0)} iframeCount=${poll.optInt("iframeCount", 0)} shadowCount=${poll.optInt("shadowCount", 0)} ackInRoots=${poll.optBoolean("ackInRoots", false)} extractMode=${poll.optString("extractMode", "")} boxLen=${poll.optInt("boxLen", 0)} stopReason=${poll.optString("stopReason", "")} wvHash=${System.identityHashCode(webView)} url=${poll.optString("url", "").take(90)}")
                            if (poll.optBoolean("isAuthWall", false)) {
                                sessionManager.markNeedsLogin(agentId)
                                return@withHeadlessWebView fail(startedMillis, "needs_login: sesi berakhir — tekan Buka Sesi Agen")
                            }
                            val rawReply = poll.optString("replyText", "")
                            val replySource = poll.optString("replySource", "none")
                            val hasAck = rawReply.contains("[ACK:$marker]")
                            var reply = cleanReply(rawReply, marker)
                            // v1.7.6: lastText fallback is ONLY trusted
                            // with this request's ACK token; a changed
                            // lastText alone can be a virtualized-DOM
                            // remount of an old bubble (QA-Tester bug).
                            if (reply.isBlank()) {
                                val lt = poll.optString("lastText", "").trim()
                                if (lt.contains("[ACK:$marker]")) {
                                    reply = cleanReply(lt, marker)
                                } else if (
                                    // v1.7.6-fix2 Carbon structural rule:
                                    // anchor bubble exists, a NEW assistant
                                    // node appeared after baseline, hash is
                                    // new and text substantive -> fresh
                                    // even without ACK (grey muse.ai
                                    // bubble may not match reply selectors).
                                    lt.length >= MIN_FRESH_REPLY_CHARS &&
                                    poll.optBoolean("anchorFound", false) &&
                                    poll.optInt("messageCount", 0) > baselineMessageCount &&
                                    lt.lowercase().replace(Regex("\\s+"), " ").trim()
                                        .hashCode() !in baselineHashes &&
                                    lt.lowercase().replace(Regex("\\s+"), " ").trim()
                                        .hashCode() !in acceptedHashes &&
                                    !lt.contains("[REQ:$marker]")
                                ) {
                                    reply = cleanReply(lt, marker)
                                }
                            }
                            // Freshness guard: identical to baseline /
                            // previously accepted, or too short without
                            // ACK, is stale — keep polling, never accept.
                            val replyHash = if (poll.has("replyHash")) poll.optInt("replyHash")
                                else reply.lowercase()
                                    .replace(Regex("\\s+"), " ").trim().hashCode()
                            // Carbon v1.7.6-fix: a reply structurally
                            // AFTER the newest user anchor (anchor/
                            // sibling/container source), hash-new and
                            // stable, is fresh even when short and
                            // ACK-less. Length guard stays strict
                            // only for non-structural candidates.
                            val structurallyFresh = replySource in
                                setOf("anchor", "sibling", "container", "container-ack", "body-ack")
                            val staleCandidate = reply.isNotBlank() && !hasAck && (
                                reply == baselineLastText.trim() ||
                                    replyHash in baselineHashes ||
                                    replyHash in acceptedHashes ||
                                    reply.length < 40 ||
                                    (!structurallyFresh &&
                                        reply.length < MIN_FRESH_REPLY_CHARS)
                                )
                            // Sibling/container text after the newest
                            // user anchor is structurally fresh; it is
                            // accepted without ACK only when its hash
                            // is new (not baseline/accepted) and it is
                            // substantive. Rejecting it outright made
                            // every reply stale when the model skipped
                            // the ACK token (observed 0/4).
                            lastReplySource = replySource
                            lastHasAck = hasAck
                            lastStaleReason = when {
                                reply.isBlank() -> "kosong"
                                hasAck -> "-"
                                reply == baselineLastText.trim() -> "identik-baseline"
                                replyHash in baselineHashes -> "hash-baseline"
                                replyHash in acceptedHashes -> "hash-sudah-diterima"
                                reply.length < MIN_FRESH_REPLY_CHARS -> "terlalu-pendek-tanpa-ack-sumber=$replySource"
                                else -> "-"
                            }
                            if (staleCandidate) reply = ""
                            if (hasAck && reply.length < MIN_ACK_REPLY_CHARS) reply = ""
                            val streaming = poll.optBoolean("streaming", false)
                            val bodyDelta = poll.optInt("bodyTextLen", 0) - baselineBodyLen
                            lastBodyDelta = bodyDelta
                            lastAnchorCount = poll.optInt("anchorCount", 0)
                            lastTextLenSeen = poll.optInt("lastTextLen", 0)
                            lastMsgCount = poll.optInt("messageCount", 0)
                            lastComposerLen = poll.optInt("composerLen", 0)
                            lastUrlSeen = poll.optString("url", "").take(90)
                            lastComposerMarker = poll.optBoolean("composerHasMarker", false)
                            lastSendDisabled = poll.optBoolean("sendDisabled", true)
                            val progressLen = maxOf(reply.length, bodyDelta)
                            if (progressLen > lastProgressLen) {
                                lastProgressLen = progressLen
                                lastProgressAt = System.currentTimeMillis()
                            }
                            val streamElapsed = System.currentTimeMillis() - streamStarted
                            // First-token 45s (Carbon): nothing rendered
                            // at all -> reload ONCE to catch a reply saved
                            // server-side, then fail honestly by 100s
                            // instead of burning 135s.
                            // v1.7.8: anchor bubble hilang dari DOM
                            // (anchorCount=0) + balasan kosong >60 dtk
                            // = halaman remount/virtualisasi; reload
                            // URL thread sekali walau bodyDelta besar
                            // (bodyDelta raksasa dari history yang baru
                            // termuat dulu memblokir reload ini, lalu
                            // menunggu cap penuh = stale_reply Planner).
                            if (reply.isBlank() && !reloadedOnce &&
                                poll.optInt("anchorCount", 0) == 0 &&
                                streamElapsed > 60_000L
                            ) {
                                reloadedOnce = true
                                streamEmptyRetried = true
                                loadAndWait(webView, currentUrl(webView) ?: targetUrl)
                                continue
                            }
                            if (reply.isBlank() && bodyDelta < 30 &&
                                streamElapsed > FIRST_TOKEN_MILLIS
                            ) {
                                if (!reloadedOnce) {
                                    reloadedOnce = true
                                    streamEmptyRetried = true
                                    // v1.7.6-fix2: reload the CURRENT
                                    // thread URL, never the root —
                                    // root shows Main chat and loses
                                    // the reply thread (Planner bug).
                                    loadAndWait(webView, currentUrl(webView) ?: targetUrl)
                                    continue
                                } else if (streamElapsed > 100_000L) {
                                    return@withHeadlessWebView fail(startedMillis, "webview_reply_not_verified_timeout (stream-empty) [telemetri streamMs=$streamElapsed polls=$streamPolls maxReplyLen=$streamMaxReplyLen streaming=$streaming bodyDelta=$bodyDelta anchorCount=${poll.optInt("anchorCount", 0)} lastTextLen=${poll.optInt("lastTextLen", 0)} reloadSekali=1]")
                                }
                            }
                            // Stall 30s while streaming: SSE zombie.
                            // Reload once; partial reply >=200 chars is
                            // accepted below via stability, else fail.
                            if (streaming &&
                                System.currentTimeMillis() - lastProgressAt > STALL_MILLIS &&
                                streamElapsed > FIRST_TOKEN_MILLIS
                            ) {
                                if (!reloadedOnce) {
                                    reloadedOnce = true
                                    loadAndWait(webView, currentUrl(webView) ?: targetUrl)
                                    lastProgressAt = System.currentTimeMillis()
                                    continue
                                } else if (reply.length < 200) {
                                    return@withHeadlessWebView fail(startedMillis, "webview_reply_not_verified_timeout (stream-stalled) [telemetri streamMs=$streamElapsed polls=$streamPolls maxReplyLen=$streamMaxReplyLen streaming=$streaming bodyDelta=$bodyDelta anchorCount=${poll.optInt("anchorCount", 0)} reloadSekali=1]")
                                }
                            }
                            lastStreaming = streaming
                            streamMaxReplyLen = maxOf(streamMaxReplyLen, reply.length)
                            if (reply.isNotBlank() && reply == lastText) {
                                if (stableSince == 0L) stableSince = System.currentTimeMillis()
                                val stableFor = System.currentTimeMillis() - stableSince
                                // Done: stable 2.5s + indicator gone, or
                                // stable 10s even if a stale streaming
                                // indicator never clears (observed on
                                // some sessions: false stream timeouts).
                                if ((!streaming && stableFor >= STABLE_MILLIS) || stableFor >= 10_000L) {
                                    // v1.7.13: pin the live thread URL
                                    // so the next turn stays here.
                                    currentUrl(webView)?.takeIf { sessionManager.isThreadUrl(it) }
                                        ?.let { sessionManager.pinChatUrl(agentId, it) }
                                    val elapsed = System.currentTimeMillis() - startedMillis
                                    lastSuccessMillis[agentId] = elapsed
                                    acceptedHashes.add(
                                        reply.lowercase().replace(Regex("\\s+"), " ").trim().hashCode()
                                    )
                                    return@withHeadlessWebView AdapterResult(
                                        ok = true,
                                        replyText = reply,
                                        text = reply,
                                        tokensIn = (prompt.length / 4L).coerceAtLeast(1L),
                                        tokensOut = (reply.length / 4L).coerceAtLeast(1L),
                                        responseMillis = elapsed,
                                    )
                                }
                            } else {
                                lastText = reply
                                stableSince = 0L
                            }
                        }
                        // Stream cap hit. Prompt is already in DOM, so a
                        // resend would duplicate it: fail closed instead.
                        return@withHeadlessWebView fail(startedMillis, "stale_reply: balasan segar tidak terbukti (ACK/hash/panjang gagal) [telemetri streamMs=${System.currentTimeMillis() - streamStarted} capMs=$streamCap polls=$streamPolls maxReplyLen=$streamMaxReplyLen streaming=$lastStreaming sumber=$lastReplySource ack=$lastHasAck alasan=$lastStaleReason kode=${if (lastReplySource == "none") "TIMEOUT_NO_BUBBLE_AFTER_ANCHOR" else "TIMEOUT_GUARD_UNVERIFIED"} bodyDelta=$lastBodyDelta anchorCount=$lastAnchorCount lastTextLen=$lastTextLenSeen msgCount=$lastMsgCount composerLen=$lastComposerLen composerMarker=$lastComposerMarker sendDisabled=$lastSendDisabled url=$lastUrlSeen promptDobel=0]")
                    }
                    @Suppress("UNREACHABLE_CODE")
                    fail(startedMillis, "timeout")
                }
            }

            if (useFallbackSwap) {
                sessionManager.snapshotFallbackCookiesIfNeeded(agentId, targetUrl)
            }

            val elapsed = System.currentTimeMillis() - startedMillis
            val result = timedResult
                ?: AdapterResult(ok = false, responseMillis = elapsed, error = "webview_reply_not_verified_timeout [telemetri ${lastTelemetry.get()}]")
            if (result.ok) {
                sessionManager.recordWebSuccess(agentId)
                usageRecorder.record(
                    agentId,
                    AgentUsageDelta(
                        messagesSent = 1,
                        messagesReceived = 1,
                        tokensIn = result.tokensIn,
                        tokensOut = result.tokensOut,
                        apiCalls = 1,
                        responseMillis = result.responseMillis,
                    ),
                )
            } else {
                // needs_login is a user-action state, not a breaker fault.
                if (!result.error.orEmpty().startsWith("needs_login")) {
                    sessionManager.recordWebFailure(agentId)
                }
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            }
            result
        } catch (_: Exception) {
            val elapsed = System.currentTimeMillis() - startedMillis
            sessionManager.recordWebFailure(agentId)
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "webview_error")
        }
    }

    private fun cleanReply(raw: String, marker: String): String {
        // v1.7.22: potong tepat di [END:marker] bila ada, teks UI
        // sesudah akhir balasan tidak ikut ke mandor.
        val endIdx = raw.indexOf("[END:$marker]")
        val cut = if (endIdx >= 0) raw.substring(0, endIdx) else raw
        return cut.replace("[ACK:$marker]", "").replace("[REQ:$marker]", "")
            .replace("[END:$marker]", "")
            .replace("[Ref: $marker]", "").replace(marker, "").trim()
    }

    private fun pageClient(onFinished: (() -> Unit)? = null): WebViewClient =
        object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onFinished?.invoke()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) onFinished?.invoke()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                sessionManager.handleRenderProcessGone(agentId, view)
                onFinished?.invoke()
                return true
            }
        }


    @Volatile private var lastRotationTelemetry: String = "rotate=none"

    /**
     * v1.7.15 Carbon low: recycle already done by caller; cut the
     * giant Main-chat DOM with about:blank, then go straight to
     * the new side-thread draft /thread/new (root redirects to the
     * giant Main chat, never open it). Verify heartbeat, URL and
     * empty composer before returning. Old thread/session kept.
     */
    private suspend fun rotateToNewThread(webView: WebView, targetUrl: String): String? {
        val oldUrl = currentUrl(webView).orEmpty()
        val origin = runCatching {
            val u = java.net.URI(targetUrl); "${u.scheme}://${u.host}"
        }.getOrDefault("https://muse.ai")
        withContext(Dispatchers.Main) { runCatching { webView.stopLoading() } }
        // v1.7.16 Carbon low: local static render test first
        // (no network). JS silence here = renderer attach failure
        // in Waydroid, not a muse.ai problem.
        withContext(Dispatchers.Main) {
            runCatching {
                webView.loadDataWithBaseURL(
                    origin, "<html><body><h1>OK</h1></body></html>",
                    "text/html", "UTF-8", null,
                )
            }
        }
        delay(1_500L)
        val localHb = evalJson(webView, "JSON.stringify({ok:true})", 5_000L)
        if (localHb.optBoolean("evalTimeout", false)) {
            lastRotationTelemetry = "rotate=renderer_attach_failed localHbTimeout=1 oldUrl=$oldUrl"
            return null
        }
        loadAndWait(webView, "$origin/thread/new")
        // Heartbeat with SPA warmup window (probe every 1s, 10s max).
        var hbMs = -1L
        var hbOk = false
        val hbStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - hbStart < 10_000L) {
            val t0 = System.currentTimeMillis()
            val hb = evalJson(webView, "JSON.stringify({ok:true})", 1_500L)
            hbMs = System.currentTimeMillis() - t0
            if (!hb.optBoolean("evalTimeout", false)) { hbOk = true; break }
            delay(1_000L)
        }
        val now = currentUrl(webView).orEmpty()
        if (!hbOk) {
            lastRotationTelemetry =
                "rotate=hb_timeout_on_thread_new hbMs=$hbMs url=$now oldUrl=$oldUrl"
            return null
        }
        if (sessionManager.isBareChatRoot(now)) {
            // v1.7.16 Carbon low: SPA may redirect /thread/new to
            // /chat; accept it once render is healthy and click
            // New Chat via DOM, then require an empty composer.
            var clicked = false
            var label = ""
            repeat(8) {
                if (!clicked) {
                    val probe = evalJson(webView, buildNewChatClickJs(), 2_500L)
                    clicked = probe.optBoolean("clicked", false)
                    label = probe.optString("label", "")
                    if (!clicked) delay(800L)
                }
            }
            if (!clicked) {
                lastRotationTelemetry =
                    "rotate=redirected_to_bare_chat_no_newchat hbMs=$hbMs url=$now oldUrl=$oldUrl"
                return null
            }
            val rotated = waitRotatedThread(webView, oldUrl)
            if (rotated == null) {
                lastRotationTelemetry =
                    "rotate=newchat_clicked_not_empty hbMs=$hbMs label=$label url=${currentUrl(webView).orEmpty()}"
                return null
            }
            lastRotationTelemetry =
                "rotate=ok_via_newchat_click hbMs=$hbMs label=$label newUrl=$rotated"
            return rotated
        }
        if (!sessionManager.isNewThreadDraftUrl(now) && !sessionManager.isThreadUrl(now)) {
            lastRotationTelemetry = "rotate=url_not_thread hbMs=$hbMs url=$now oldUrl=$oldUrl"
            return null
        }
        val state = evalJson(webView, buildInspectJs("ROTATE"), 2_500L)
        val msgCount = state.optInt("messageCount", -1)
        val hasComposer = state.optBoolean("hasComposer", false)
        if (state.optBoolean("evalTimeout", false) || !hasComposer || msgCount != 0) {
            lastRotationTelemetry =
                "rotate=composer_missing hbMs=$hbMs url=$now msgCount=$msgCount " +
                "composer=$hasComposer inspectTimeout=${state.optBoolean("evalTimeout", false)}"
            return null
        }
        lastRotationTelemetry = "rotate=ok_thread_new hbMs=$hbMs newUrl=$now msgCount=0"
        return now
    }

    private suspend fun waitRotatedThread(webView: WebView, oldUrl: String): String? {
        var waited = 0L
        while (waited < 15_000L) {
            delay(700L); waited += 700L
            val now = currentUrl(webView).orEmpty()
            if (sessionManager.isThreadUrl(now) && now != oldUrl) return now
        }
        val state = evalJson(webView, buildInspectJs("ROTATE"), 2_500L)
        val now = currentUrl(webView).orEmpty()
        if (!state.optBoolean("evalTimeout", false) &&
            state.optBoolean("hasComposer", false) &&
            state.optInt("messageCount", -1) == 0
        ) return now.ifBlank { null }
        return null
    }

    /** Nav/header/aside-scoped New Chat probe; textContent only. */
    private fun buildNewChatClickJs(): String = """
        (() => {
          const roots = document.querySelectorAll('nav, header, aside, [role="navigation"]');
          const scopes = roots.length ? Array.from(roots) : [document.body];
          const strong = /(new chat|chat baru|new thread|thread baru|new conversation|percakapan baru|mulai chat|buat chat)/;
          const hrefNew = /(\/chat\/new|new[-_]?chat|new[-_]?thread)/;
          let candidates = [];
          for (const root of scopes) {
            const els = root.querySelectorAll('a[href], button, [role="button"]');
            for (let i = 0; i < Math.min(els.length, 160); i++) {
              const el = els[i];
              const text = (el.textContent || '').replace(/\s+/g, ' ').trim();
              const aria = el.getAttribute('aria-label') || '';
              const title = el.getAttribute('title') || '';
              const href = el.getAttribute('href') || '';
              const hay = (text + ' ' + aria + ' ' + title + ' ' + href).toLowerCase();
              if (/(new|chat|thread|baru)/.test(hay) && candidates.length < 12) {
                candidates.push((text || aria || title || href).slice(0, 40));
              }
              if (strong.test(hay) || hrefNew.test(href.toLowerCase())) {
                el.click();
                return JSON.stringify({ clicked: true,
                  label: (text || aria || title || href).slice(0, 60),
                  candidates: candidates.join('|'), url: location.href,
                  nodes: document.getElementsByTagName('*').length });
              }
            }
          }
          return JSON.stringify({ clicked: false, candidates: candidates.join('|'),
            url: location.href, ready: document.readyState,
            nodes: document.getElementsByTagName('*').length });
        })()
    """.trimIndent()

    private suspend fun currentUrl(webView: WebView): String? =
        withContext(Dispatchers.Main) {
            webView.url?.takeIf { it.startsWith("http") }
        }

    private suspend fun loadAndWait(webView: WebView, targetUrl: String) {
        val pageFinished = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            webView.webViewClient = pageClient {
                if (!pageFinished.isCompleted) pageFinished.complete(true)
            }
            webView.loadUrl(targetUrl)
        }
        withTimeoutOrNull(PAGE_LOAD_TIMEOUT_MILLIS) { pageFinished.await() }
        delay(2_000L) // SPA hydration
    }

    /** One soft navigation back to the chat URL; session/cookies intact. */
    private suspend fun softNavigate(webView: WebView, targetUrl: String) = loadAndWait(webView, targetUrl)

    private suspend fun ensureChatPageLoaded(webView: WebView, targetUrl: String) {
        val alreadyOnTarget = withContext(Dispatchers.Main) {
            val current = webView.url.orEmpty()
            // v1.7.13: bare root matches ONLY bare root (a thread
            // URL startsWith root but is the old giant thread);
            // a pinned thread target allows query/subpath suffix.
            if (sessionManager.isNewThreadDraftUrl(targetUrl) &&
                sessionManager.isThreadUrl(current)
            ) {
                // v1.7.15 two-phase pin: draft upgraded to /thread/<id>
                // after the first send; stay on that thread.
                true
            } else if (sessionManager.isBareChatRoot(targetUrl)) {
                sessionManager.isBareChatRoot(current) && current.isNotBlank()
            } else {
                current.startsWith(targetUrl.substringBefore('?')) && current.isNotBlank()
            }
        }
        if (alreadyOnTarget) {
            delay(250L)
            return
        }
        loadAndWait(webView, targetUrl)
    }

    private suspend fun evalJson(
        webView: WebView,
        script: String,
        timeoutMs: Long = 8_000L,
    ): JSONObject {
        // v1.7.11 Carbon low: evaluateJavascript tanpa timeout bisa
        // menggantung selamanya di DOM histori raksasa (phase=HYDRATE
        // 260s). Batasi 8s, callback telat diabaikan.
        val raw = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String> { cont ->
                    webView.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value ?: "{}")
                    }
                }
            }
        } ?: return JSONObject().put("evalTimeout", true)
        return parseEvaluateJavascriptJson(raw)
    }

    private fun parseEvaluateJavascriptJson(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return JSONObject()
        return runCatching {
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                val unwrapped = JSONObject("{\"v\":$trimmed}").optString("v", "{}")
                JSONObject(unwrapped)
            } else {
                JSONObject(trimmed)
            }
        }.getOrDefault(JSONObject())
    }

    private fun buildEffectivePrompt(userText: String): String {
        val sys = systemPrompt?.trim().orEmpty()
        return if (sys.isNotEmpty() && !userText.contains(sys)) {
            "[System Role: $sys]\n\n$userText"
        } else {
            userText
        }
    }

    /**
     * Classifier + anchor inspect in one pass.
     * Anchor: smallest element containing the marker text (the user
     * bubble). Reply: first assistant node after the anchor in DOM
     * order that does not contain the anchor/marker prompt itself.
     */
    private fun buildInspectJs(marker: String, scroll: Boolean = false): String {
        val markerJson = JSONObject.quote(marker)
        return """
        (function() {
          try {
            var marker = $markerJson;
            var doScroll = ${if (scroll) "true" else "false"};
            var href = (window.location && window.location.href || '');
            var lower = href.toLowerCase();
            var composer = document.querySelector(
              'textarea:not([disabled]), div[contenteditable="true"], [role="textbox"]'
            );
            var hasPassword = !!document.querySelector('input[type="password"]');
            var isAuthPath = /\/(login|signin|sign-in|auth|oauth|access|verification)(\b|\/|\?)/.test(lower);
            var isAuthWall = !composer && (hasPassword || isAuthPath ||
              /login|sign in|masuk/i.test((location.pathname || '') + ' ' + (document.title || '')));
            var hasBlockingModal = !!document.querySelector('[role="dialog"], .modal, [data-state="open"]');
            function isVisible(el) {
              if (!el) return false;
              var r = el.getBoundingClientRect();
              var st = window.getComputedStyle(el);
              return r.width > 0 && r.height > 0 &&
                st.display !== 'none' && st.visibility !== 'hidden' &&
                parseFloat(st.opacity || '1') > 0;
            }
            // v1.7.11 Carbon low: satu querySelectorAll gabungan
            // (document order, bebas duplikat), ambil 24 node ekor
            // saja. Hapus dedup O(N^2)+sort compareDocumentPosition
            // yang menggantung di thread histori raksasa.
            // v1.7.21 Carbon low: UI desktop muse.ai bisa membungkus
            // chat di iframe/Shadow DOM; query top-frame saja memberi
            // anchorCount=0 + bodyDelta=0 walau balasan ada. Telusuri
            // semua root (document, shadowRoot, iframe same-origin).
            var roots = [document];
            var iframeCount = 0;
            var shadowCount = 0;
            try {
              var frames = document.querySelectorAll('iframe');
              iframeCount = frames.length;
              for (var fi = 0; fi < frames.length; fi++) {
                try {
                  var fd = frames[fi].contentDocument;
                  if (fd && fd.body) roots.push(fd);
                } catch (e) {}
              }
              var allEls = document.querySelectorAll('*');
              var elCap = Math.min(allEls.length, 4000);
              for (var ei = 0; ei < elCap; ei++) {
                if (allEls[ei].shadowRoot) { shadowCount++; roots.push(allEls[ei].shadowRoot); }
              }
            } catch (e) {}
            var nodeSel =
              '[data-message-author-role="assistant"], [data-role="assistant"], ' +
              '[class*="assistant-message" i], [class*="agent-message" i], ' +
              '[class*="ai-message" i], [class*="bot-message" i], ' +
              'main article';
            var allNodes = [];
            for (var ri = 0; ri < roots.length; ri++) {
              try {
                var found = roots[ri].querySelectorAll(nodeSel);
                for (var fj = 0; fj < found.length; fj++) allNodes.push(found[fj]);
              } catch (e) {}
            }
            var totalMsgCount = allNodes.length;
            var nodes = [];
            for (var ti = Math.max(0, totalMsgCount - 24); ti < totalMsgCount; ti++) nodes.push(allNodes[ti]);
            var rawBodyLen = 0;
            var rootsText = '';
            for (var rj = 0; rj < roots.length; rj++) {
              try {
                var rt = roots[rj].body ? (roots[rj].body.innerText || '') :
                  (roots[rj].textContent || '');
                rawBodyLen += rt.length;
                if (rootsText.length < 120000) rootsText += '\n' + rt;
              } catch (e) {}
            }
            // v1.7.10 Carbon low: auto-scroll HANYA fase stream
            // tiap 4 poll, satu container chat saja, tanpa
            // scrollIntoView/scroll-semua (layout thrashing +
            // virtualizer unmount anchor di v1.7.9).
            try {
              if (doScroll && nodes.length > 0) {
                var scroller = null;
                var anc = nodes[nodes.length - 1];
                while (anc && anc !== document.body) {
                  var tag = (anc.tagName || '').toLowerCase();
                  if (tag !== 'form' && tag !== 'nav' && tag !== 'aside' &&
                      anc.scrollHeight > anc.clientHeight + 40 && anc.clientHeight > 80) {
                    var oy = window.getComputedStyle(anc).overflowY;
                    if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') { scroller = anc; break; }
                  }
                  anc = anc.parentElement;
                }
                if (!scroller) scroller = document.scrollingElement;
                if (scroller && (scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight) > 120) {
                  scroller.scrollTop = scroller.scrollHeight;
                }
              }
            } catch (e) {}
            function textHash(t) {
              var n = (t || '').toLowerCase().replace(/\s+/g, ' ').trim();
              var h = 0;
              for (var hi = 0; hi < n.length; hi++) {
                h = ((h << 5) - h + n.charCodeAt(hi)) | 0;
              }
              return h;
            }
            var nodeHashes = [];
            for (var nhi = 0; nhi < nodes.length; nhi++) {
              nodeHashes.push(textHash(nodes[nhi].textContent || nodes[nhi].textContent || ''));
            }
            var lastText = '';
            if (nodes.length > 0) {
              var lastNode = nodes[nodes.length - 1];
              lastText = (lastNode.textContent || lastNode.textContent || '').trim();
            }
            // Find anchor: marker text OUTSIDE the composer. A marker
            // still inside textarea/contenteditable means the prompt
            // was never sent (v1.7.3 stream-empty root cause class):
            // report anchorInComposer separately, never as ack.
            var anchor = null;
            var anchorCount = 0;
            var anchorInComposer = false;
            function inComposer(el) {
              var n = el;
              while (n) {
                var tag = (n.tagName || '').toLowerCase();
                if (tag === 'textarea' || tag === 'input' ||
                    n.isContentEditable ||
                    (n.getAttribute && n.getAttribute('role') === 'textbox')) return true;
                n = n.parentElement;
              }
              return false;
            }
            // v1.7.11: cari marker hanya di 24 node ekor + composer,
            // bukan TreeWalker seluruh document.body.
            for (var ai3 = nodes.length - 1; ai3 >= 0; ai3--) {
              var nt = nodes[ai3].textContent || '';
              if (nt.indexOf(marker) >= 0 && !inComposer(nodes[ai3])) {
                anchorCount++;
                if (!anchor) anchor = nodes[ai3];
              }
            }
            var comps = document.querySelectorAll(
              'textarea, [contenteditable="true"], [role="textbox"]');
            for (var ci = 0; ci < comps.length; ci++) {
              var cv = comps[ci].value || comps[ci].textContent || '';
              if (cv.indexOf(marker) >= 0) anchorInComposer = true;
            }
            var replyText = '';
            var replySource = 'none';
            if (anchor) {
              for (var j = 0; j < nodes.length; j++) {
                var node = nodes[j];
                if (node === anchor || anchor.contains(node)) continue;
                if (node.contains(anchor)) {
                  // v1.7.6-fix: lastIndexOf(marker) landed INSIDE the
                  // reply's [ACK:marker] token and cut the ACK off,
                  // so a real fresh reply looked unverified. Prefer
                  // the ACK token itself; fall back to text after
                  // the FIRST marker (the user bubble).
                  var ct = (node.textContent || node.textContent || '');
                  var ackTag = '[ACK:' + marker + ']';
                  var ai = ct.lastIndexOf(ackTag);
                  if (ai >= 0) {
                    var ackAfter = ct.substring(ai).trim();
                    if (ackAfter.length > 20 && ackAfter.length < 20000) { replyText = ackAfter; replySource = 'container-ack'; }
                  } else {
                    var mi = ct.indexOf(marker);
                    if (mi >= 0) {
                      var after = ct.substring(mi + marker.length)
                        .replace(/^[^A-Za-z0-9]+/, '').trim();
                      if (after.length > 20 && after.length < 20000 && !replyText) { replyText = after; replySource = 'container'; }
                    }
                  }
                  continue;
                }
                var pos = anchor.compareDocumentPosition(node);
                if (pos & Node.DOCUMENT_POSITION_FOLLOWING) {
                  var t = (node.textContent || node.textContent || '').trim();
                  // Skip a node that is just our own prompt echoed back.
                  // Keep the LAST assistant node after the anchor:
                  // streaming appends to / replaces it as it grows.
                  if (t && t.indexOf(marker) < 0) { replyText = t; replySource = 'anchor'; }
                  else if (t && t.length > marker.length + 20) { replyText = t; replySource = 'anchor'; }
                }
              }
            }
            if (anchor && !replyText) {
              // v1.7.5 sibling fallback (Carbon anchor turn-container):
              // climb from user bubble, take following siblings text.
              var climb = anchor;
              for (var lv = 0; lv < 6 && climb && !replyText; lv++) {
                var sib = climb.nextElementSibling;
                var sibText = '';
                while (sib) {
                  if (!inComposer(sib) && isVisible(sib)) {
                    sibText += '\n' + (sib.textContent || sib.textContent || '');
                  }
                  sib = sib.nextElementSibling;
                }
                sibText = sibText.trim();
                // v1.7.6-fix: a fresh reply carries [ACK:marker], so
                // rejecting any sibling containing the marker rejected
                // exactly the verified replies (Planner timeout).
                // Reject only our own prompt echo ([REQ:marker]).
                if (sibText.length > 20 && sibText.indexOf('[REQ:' + marker + ']') < 0 &&
                    sibText.length < 20000) { replyText = sibText; replySource = 'sibling'; }
                climb = climb.parentElement;
              }
            }
            // v1.7.8 body-ACK fallback (Astra anchor+nonce): the
            // anchor bubble can unmount (virtualized list / SPA
            // remount) while the reply exists elsewhere in the page.
            // The [ACK:marker] token only exists in THIS request's
            // reply, so extracting from it in body text is proof of
            // freshness even when anchorCount drops to 0.
            var extractMode = 'node';
            var boxLen = 0;
            var stopReason = '';
            if (!replyText || replyText.indexOf('[ACK:' + marker + ']') < 0) {
              // v1.7.22 Carbon low: ACK sebagai jangkar node DOM,
              // naik ke kontainer pesan terkecil (bounded climb),
              // jangan iris innerText gabungan seluruh root yang
              // menyeret sidebar/composer sesudah balasan.
              var ackTag2 = '[ACK:' + marker + ']';
              var endTag2 = '[END:' + marker + ']';
              var hitNodes = [];
              for (var rj2 = 0; rj2 < roots.length; rj2++) {
                try {
                  var walker = document.createTreeWalker(roots[rj2], NodeFilter.SHOW_TEXT);
                  var wn;
                  while ((wn = walker.nextNode())) {
                    if (wn.nodeValue && wn.nodeValue.indexOf(ackTag2) >= 0) hitNodes.push(wn);
                  }
                } catch (e) {}
              }
              // v1.7.23: token ACK juga ada di bubble prompt user
              // (instruksi format). Lewati hit yang kontainernya
              // memuat [REQ:marker] / teks instruksi, ambil hit
              // balasan asisten yang bersih, dari yang terakhir.
              for (var hi2 = hitNodes.length - 1; hi2 >= 0 && !replyText; hi2--) {
              var hitNode = hitNodes[hi2];
              if (hitNode && hitNode.parentElement) {
                var uiTags = { MAIN:1, ASIDE:1, NAV:1, HEADER:1, FOOTER:1, BODY:1, FORM:1 };
                var box = hitNode.parentElement;
                stopReason = 'root';
                while (box && box.parentElement) {
                  var par = box.parentElement;
                  if (uiTags[(par.tagName || '').toUpperCase()]) { stopReason = 'ui_tag'; break; }
                  var parHasUi = false;
                  try { parHasUi = !!par.querySelector('textarea, [contenteditable="true"], aside, nav, [role="navigation"]'); } catch (e) {}
                  if (parHasUi) { stopReason = 'has_composer_or_nav'; break; }
                  var bLen = (box.innerText || box.textContent || '').length;
                  var pLen = (par.innerText || par.textContent || '').length;
                  if (bLen > 40 && pLen > bLen * 3 && (pLen - bLen) > 400) { stopReason = 'text_jump'; break; }
                  box = par;
                }
                var boxText = box.innerText || box.textContent || '';
                if (boxText.indexOf('[REQ:' + marker + ']') >= 0 ||
                    boxText.indexOf('Wajib awali baris pertama') >= 0) {
                  stopReason = 'prompt_echo_skip';
                } else {
                  boxLen = boxText.length;
                  var aiB = boxText.lastIndexOf(ackTag2);
                  if (aiB >= 0) {
                    var tailB = boxText.substring(aiB, aiB + 6000);
                    var endB = tailB.indexOf(endTag2);
                    if (endB > 0) tailB = tailB.substring(0, endB + endTag2.length);
                    tailB = tailB.trim();
                    if (tailB.length > 20 &&
                        tailB.indexOf('wajib akhiri baris terakhir') < 0) {
                      replyText = tailB; replySource = 'ack-box'; extractMode = 'ack_bounded_box';
                    }
                  }
                }
              }
              }
              if (!replyText || replyText.indexOf(ackTag2) < 0) {
                // Cadangan terakhir v1.7.21, tetap potong di END.
                var bodyText = nodes.map(function(n){ return n.textContent || ''; }).join('\n') +
                  '\n' + rootsText;
                var ai2 = bodyText.lastIndexOf(ackTag2);
                if (ai2 >= 0) {
                  var tail = bodyText.substring(ai2, ai2 + 6000);
                  var endIdx2 = tail.indexOf(endTag2);
                  if (endIdx2 > 0) tail = tail.substring(0, endIdx2 + endTag2.length);
                  var nextReq = tail.indexOf('[REQ:', ackTag2.length);
                  if (nextReq > 0) tail = tail.substring(0, nextReq);
                  tail = tail.trim();
                  if (tail.length > 20 && tail.indexOf('wajib akhiri baris terakhir') < 0 &&
                      tail.indexOf('Wajib awali baris pertama') < 0) {
                    replyText = tail; replySource = 'body-ack'; extractMode = 'root_concat_legacy';
                  }
                }
              }
            }
            // Potong di END untuk semua sumber tangkapan.
            var endTagAll = '[END:' + marker + ']';
            var endAll = replyText.indexOf(endTagAll);
            if (endAll > 0) replyText = replyText.substring(0, endAll + endTagAll.length).trim();
            var replyCleanForHash = replyText
              .replace('[ACK:' + marker + ']', '')
              .replace('[REQ:' + marker + ']', '')
              .replace(marker, '');
            var replyHash = textHash(replyCleanForHash);
            var stopBtn = null;
            var stopCands = document.querySelectorAll(
              'button[aria-label*="Stop" i], button[aria-label*="Berhenti" i], button[data-testid*="stop" i]');
            for (var si = 0; si < stopCands.length; si++) {
              if (isVisible(stopCands[si])) { stopBtn = stopCands[si]; break; }
            }
            var unusedStop = document.querySelector(
              'button[aria-label*="Stop" i], button[aria-label*="Berhenti" i], button[data-testid*="stop" i], [data-testid*="stop" i], [class*="streaming" i], [class*="thinking" i], [aria-label*="generating" i]'
            );
            return JSON.stringify({
              url: href,
              readyState: document.readyState,
              hasComposer: !!composer,
              isAuthWall: !!isAuthWall,
              hasBlockingModal: hasBlockingModal,
              loginWall: !!isAuthWall,
              messageCount: totalMsgCount,
              lastText: lastText,
              anchorFound: !!anchor, anchorInComposer: anchorInComposer, anchorCount: anchorCount,
              bodyTextLen: nodes.reduce(function(a,n){ return a + (n.textContent || '').length; }, 0),
              rawBodyLen: rawBodyLen, iframeCount: iframeCount, shadowCount: shadowCount,
              ackInRoots: rootsText.indexOf('[ACK:' + marker + ']') >= 0,
              extractMode: extractMode, boxLen: boxLen, stopReason: stopReason,
              lastTextLen: lastText.length,
              composerLen: composer ? ((composer.value || composer.textContent || '').length) : 0,
              composerHasMarker: anchorInComposer,
              sendDisabled: (function() {
                var b = document.querySelector(
                  'button[data-testid*="send" i], button[aria-label*="Send" i], button[aria-label*="Kirim" i]');
                return b ? (!!b.disabled || b.getAttribute('aria-disabled') === 'true') : true;
              })(),
              hasLoginCta: !!document.querySelector('a[href*="/login" i], button[data-testid*="login" i]'),
              hasCaptcha: !!document.querySelector('iframe[src*="captcha" i], [class*="captcha" i], [class*="turnstile" i]'),
              visibility: document.visibilityState || '', innerWidth: window.innerWidth || 0,
              replyText: replyText, replySource: replySource, nodeHashes: nodeHashes, replyHash: replyHash,
              streaming: !!stopBtn
            });
          } catch (e) {
            return JSON.stringify({ url: '', readyState: '', hasComposer: false, isAuthWall: false,
              hasBlockingModal: false, loginWall: false, messageCount: 0, lastText: '',
              anchorFound: false, anchorInComposer: false, replyText: '', streaming: false });
          }
        })();
        """.trimIndent()
    }

    /**
     * v1.7.4 submit, own implementation of the detect-insert-send
     * concept (Musenatix broadcast phases, concept only):
     * 1. detect: prioritised, visible, bottom-most composer;
     * 2. insert: execCommand insertText for contenteditable (fires
     *    the beforeinput/input sequence React listens to, unlike
     *    innerText= which left the send button disabled and the
     *    marker stuck in the composer = stream-empty), native value
     *    setter + InputEvent for textarea;
     * 3. verify inserted text is really in the composer;
     * 4. send: enabled send button near the composer, else Enter.
     */
    private fun buildSubmitPromptJs(prompt: String): String {
        val escapedPrompt = JSONObject.quote(prompt)
        return """
            (function() {
              try {
                var text = $escapedPrompt;
                var hasPassword = !!document.querySelector('input[type="password"]');
                function visible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  var s = window.getComputedStyle(el);
                  return r.width > 40 && r.height > 10 &&
                    s.display !== 'none' && s.visibility !== 'hidden';
                }
                function findComposer() {
                  var sels = [
                    'textarea[data-testid*="composer" i]',
                    '[contenteditable="true"][data-testid*="composer" i]',
                    'textarea[placeholder*="pesan" i]',
                    'textarea[placeholder*="message" i]',
                    'textarea[placeholder*="tanya" i]',
                    'textarea[placeholder*="ask" i]',
                    '[contenteditable="true"][role="textbox"]',
                    '[contenteditable="true"][aria-label*="pesan" i]',
                    '[contenteditable="true"][aria-label*="message" i]',
                    'textarea:not([disabled])',
                    '[contenteditable="true"]',
                    '[role="textbox"]'
                  ];
                  for (var i = 0; i < sels.length; i++) {
                    var found = document.querySelectorAll(sels[i]);
                    var best = null, bestTop = -1;
                    for (var j = 0; j < found.length; j++) {
                      if (!visible(found[j])) continue;
                      var top = found[j].getBoundingClientRect().top;
                      if (top > bestTop) { bestTop = top; best = found[j]; }
                    }
                    if (best) return best;
                  }
                  return null;
                }
                var input = findComposer();
                if (!input) {
                  return JSON.stringify({ ok: false, error: hasPassword ? 'session_expired' : 'composer_not_found' });
                }
                input.focus();
                input.scrollIntoView({ block: 'center' });
                var isField = input.tagName === 'TEXTAREA' || input.tagName === 'INPUT';
                if (isField) {
                  var proto = input.tagName === 'TEXTAREA'
                    ? window.HTMLTextAreaElement.prototype
                    : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (setter && setter.set) setter.set.call(input, text);
                  else input.value = text;
                  input.dispatchEvent(new InputEvent('input', { bubbles: true, data: text, inputType: 'insertText' }));
                  input.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                  var sel = window.getSelection();
                  var range = document.createRange();
                  range.selectNodeContents(input);
                  sel.removeAllRanges();
                  sel.addRange(range);
                  var inserted = false;
                  try { inserted = document.execCommand('insertText', false, text); } catch (e) {}
                  if (!inserted) {
                    input.innerText = text;
                    input.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, data: text, inputType: 'insertText' }));
                    input.dispatchEvent(new InputEvent('input', { bubbles: true, data: text, inputType: 'insertText' }));
                  }
                }
                var nowText = isField ? (input.value || '') : (input.innerText || '');
                var verified = nowText.indexOf(text.substring(0, 24)) >= 0;
                var sendBtn = null;
                var sendSelectors = [
                  'button[data-testid*="send" i]:not([disabled])',
                  'button[aria-label*="Send" i]:not([disabled])',
                  'button[aria-label*="Kirim" i]:not([disabled])',
                  'form button[type="submit"]:not([disabled])',
                  'button[type="submit"]:not([disabled])'
                ];
                for (var k = 0; k < sendSelectors.length; k++) {
                  var cand = document.querySelectorAll(sendSelectors[k]);
                  for (var m = 0; m < cand.length; m++) {
                    if (visible(cand[m]) && cand[m].getAttribute('aria-disabled') !== 'true') {
                      sendBtn = cand[m]; break;
                    }
                  }
                  if (sendBtn) break;
                }
                if (sendBtn) {
                  sendBtn.click();
                  // Konsultasi Carbon low 15 Des bug2 turn2: React
                  // bisa belum mengaktifkan Send saat klik pertama.
                  // Klik ulang tertunda bila prompt masih di composer.
                  setTimeout(function() {
                    var still = isField ? (input.value || '') : (input.innerText || '');
                    if (still.indexOf(text.substring(0, 24)) >= 0) {
                      input.focus();
                      input.dispatchEvent(new InputEvent('input', { bubbles: true, data: text, inputType: 'insertText' }));
                      for (var k2 = 0; k2 < sendSelectors.length; k2++) {
                        var cand2 = document.querySelectorAll(sendSelectors[k2]);
                        for (var m2 = 0; m2 < cand2.length; m2++) {
                          if (visible(cand2[m2]) && cand2[m2].getAttribute('aria-disabled') !== 'true') {
                            cand2[m2].click(); return;
                          }
                        }
                      }
                    }
                  }, 500);
                } else {
                  ['keydown', 'keypress', 'keyup'].forEach(function(type) {
                    input.dispatchEvent(new KeyboardEvent(type, {
                      key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
                    }));
                  });
                }
                return JSON.stringify({
                  ok: true, verified: verified, sendClicked: !!sendBtn,
                  composerKind: isField ? 'field' : 'contenteditable'
                });
              } catch (e) {
                return JSON.stringify({ ok: false, error: 'js_inject_failed' });
              }
            })();
        """.trimIndent()
    }

    /** v1.7.4: click send / press Enter again without re-inserting. */
    private fun buildSendOnlyJs(): String = """
        (function() {
          try {
            var sels = [
              'button[data-testid*="send" i]:not([disabled])',
              'button[aria-label*="Send" i]:not([disabled])',
              'button[aria-label*="Kirim" i]:not([disabled])',
              'form button[type="submit"]:not([disabled])',
              'button[type="submit"]:not([disabled])'
            ];
            for (var i = 0; i < sels.length; i++) {
              var b = document.querySelector(sels[i]);
              if (b && b.getAttribute('aria-disabled') !== 'true') {
                b.click();
                return JSON.stringify({ ok: true, via: 'button' });
              }
            }
            var input = document.querySelector(
              'textarea:not([disabled]), [contenteditable="true"], [role="textbox"]');
            if (input) {
              input.focus();
              ['keydown', 'keypress', 'keyup'].forEach(function(type) {
                input.dispatchEvent(new KeyboardEvent(type, {
                  key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
                }));
              });
              return JSON.stringify({ ok: true, via: 'enter' });
            }
            return JSON.stringify({ ok: false });
          } catch (e) { return JSON.stringify({ ok: false }); }
        })();
    """.trimIndent()
}
