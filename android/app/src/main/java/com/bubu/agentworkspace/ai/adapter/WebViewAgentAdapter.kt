package com.bubu.agentworkspace.ai.adapter

import android.graphics.Bitmap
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
 * Headless WebView Automation Adapter (Phase 3 / 4.txt) for web-only AI accounts
 * (e.g. Muse via WebView) without official REST APIs.
 *
 * Capabilities:
 * - Isolated per-account cookies & storage via [WebViewSessionManager] (`ProfileStore` +
 *   encrypted cookie vault fallback).
 * - Pause / Resume controls (`pause()`, `resume()`, `isPaused`).
 * - JavaScript DOM injection: detects login walls/expired sessions, populates React/Vue
 *   `<textarea>` or `contenteditable` composers, clicks Send (or dispatches Enter),
 *   and polls DOM until the new assistant message finishes streaming and stabilizes.
 * - Graceful timeouts and counts-only telemetry via [UsageRecorder].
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
        const val DEFAULT_TIMEOUT_MILLIS = 90_000L
        private const val PAGE_LOAD_TIMEOUT_MILLIS = 25_000L
        private const val POLL_INTERVAL_MILLIS = 850L
        private const val STABLE_TICKS_REQUIRED = 3
    }

    val isPaused: Boolean
        get() = sessionManager.isPaused(agentId)

    fun pause() {
        sessionManager.setPaused(agentId, true)
    }

    fun resume() {
        sessionManager.setPaused(agentId, false)
    }

    override suspend fun ping(): Boolean =
        sessionManager.checkSessionHealth(agentId, chatUrl)

    override suspend fun sendMessage(text: String): AdapterResult {
        val started = System.currentTimeMillis()
        if (sessionManager.isPaused(agentId)) {
            return AdapterResult(ok = false, error = "adapter_paused")
        }
        val session = sessionManager.sessionFor(agentId, chatUrl)
        if (session.status == WebSessionStatus.LOGIN_REQUIRED) {
            return AdapterResult(ok = false, error = "web_login_required")
        }
        if (session.status == WebSessionStatus.SESSION_EXPIRED) {
            return AdapterResult(ok = false, error = "session_expired")
        }

        val marker = "AW-" + java.util.UUID.randomUUID().toString().take(8).uppercase()
        val fullPrompt = buildEffectivePrompt(text) +
            "\n\n[Penanda verifikasi $marker: akhiri jawabanmu dengan baris persis: $marker]" 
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
            val timedResult = withTimeoutOrNull(timeoutMillis) {
                sessionManager.withHeadlessWebView(agentId) { webView ->
                    ensureChatPageLoaded(webView, targetUrl)

                    // 1. Wait for SPA hydration: baseline must be stable and
                    // composer present, otherwise an old message appearing
                    // late looks like a new reply (the "nyasar" bug).
                    var stateJson = evalJson(webView, buildInspectPageJs())
                    var stableBaseline = 0
                    var baselineKey = ""
                    var waitedMs = 0L
                    while (waitedMs < 12_000L) {
                        if (stateJson.optBoolean("loginWall", false)) break
                        val key = stateJson.optInt("messageCount", 0).toString() + "|" +
                            stateJson.optString("lastText", "").hashCode().toString()
                        if (stateJson.optBoolean("hasComposer", false) && key == baselineKey) {
                            stableBaseline++
                            if (stableBaseline >= 2) break
                        } else {
                            baselineKey = key
                            stableBaseline = 0
                        }
                        delay(700L); waitedMs += 700L
                        stateJson = evalJson(webView, buildInspectPageJs())
                    }
                    if (stateJson.optBoolean("loginWall", false)) {
                        sessionManager.markSessionExpired(agentId)
                        return@withHeadlessWebView AdapterResult(
                            ok = false,
                            responseMillis = System.currentTimeMillis() - startedMillis,
                            error = "session_expired",
                        )
                    }
                    val baselineCount = stateJson.optInt("messageCount", 0)
                    val baselineLastText = stateJson.optString("lastText", "")

                    // 2. Inject prompt; composer_not_found -> reload + retry (max 3).
                    var injected = evalJson(webView, buildSubmitPromptJs(prompt))
                    var submitAttempts = 1
                    while (!injected.optBoolean("ok", false) &&
                        injected.optString("error", "") == "composer_not_found" &&
                        submitAttempts < 3
                    ) {
                        withContext(Dispatchers.Main) { webView.reload() }
                        delay(2_500L)
                        submitAttempts++
                        injected = evalJson(webView, buildSubmitPromptJs(prompt))
                    }
                    if (!injected.optBoolean("ok", false)) {
                        val errCode = injected.optString("error", "composer_not_found")
                        if (errCode == "session_expired") {
                            sessionManager.markSessionExpired(agentId)
                        }
                        return@withHeadlessWebView AdapterResult(
                            ok = false,
                            responseMillis = System.currentTimeMillis() - startedMillis,
                            error = errCode,
                        )
                    }

                    // 3. Poll DOM until new assistant response appears and stabilizes
                    var lastCandidate = ""
                    var stableTicks = 0
                    while (true) {
                        delay(POLL_INTERVAL_MILLIS)
                        val poll = evalJson(webView, buildInspectPageJs())
                        if (poll.optBoolean("loginWall", false)) {
                            sessionManager.markSessionExpired(agentId)
                            return@withHeadlessWebView AdapterResult(
                                ok = false,
                                responseMillis = System.currentTimeMillis() - startedMillis,
                                error = "session_expired",
                            )
                        }
                        val count = poll.optInt("messageCount", 0)
                        val latest = poll.optString("lastText", "").trim()
                        val streaming = poll.optBoolean("streaming", false)
                        val hasNewReply = latest.isNotEmpty() &&
                            latest.contains(marker) &&
                            (count > baselineCount || latest != baselineLastText)

                        if (hasNewReply) {
                            if (latest == lastCandidate && !streaming) {
                                stableTicks++
                                if (stableTicks >= STABLE_TICKS_REQUIRED) {
                                    val elapsed = System.currentTimeMillis() - startedMillis
                                    val estIn = (prompt.length / 4L).coerceAtLeast(1L)
                                    val cleanReply = latest.replace(marker, "").trim()
                                    val estOut = (cleanReply.length / 4L).coerceAtLeast(1L)
                                    return@withHeadlessWebView AdapterResult(
                                        ok = true,
                                        replyText = cleanReply,
                                        text = cleanReply,
                                        tokensIn = estIn,
                                        tokensOut = estOut,
                                        responseMillis = elapsed,
                                    )
                                }
                            } else {
                                lastCandidate = latest
                                stableTicks = 0
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    AdapterResult(ok = false, error = "timeout")
                }
            }

            if (useFallbackSwap) {
                sessionManager.snapshotFallbackCookiesIfNeeded(agentId, targetUrl)
            }

            val elapsed = System.currentTimeMillis() - startedMillis
            if (timedResult == null) {
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
                AdapterResult(ok = false, responseMillis = elapsed, error = "webview_reply_not_verified_timeout")
            } else if (timedResult.ok) {
                usageRecorder.record(
                    agentId,
                    AgentUsageDelta(
                        messagesSent = 1,
                        messagesReceived = 1,
                        tokensIn = timedResult.tokensIn,
                        tokensOut = timedResult.tokensOut,
                        apiCalls = 1,
                        responseMillis = timedResult.responseMillis,
                    ),
                )
                timedResult
            } else {
                usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
                timedResult
            }
        } catch (_: Exception) {
            val elapsed = System.currentTimeMillis() - startedMillis
            usageRecorder.record(agentId, AgentUsageDelta(apiCalls = 1, errors = 1, responseMillis = elapsed))
            AdapterResult(ok = false, responseMillis = elapsed, error = "webview_error")
        }
    }

    private suspend fun ensureChatPageLoaded(webView: WebView, targetUrl: String) {
        val alreadyOnTarget = withContext(Dispatchers.Main) {
            val current = webView.url.orEmpty()
            current.startsWith(targetUrl.substringBefore('?')) && current.isNotBlank()
        }
        if (alreadyOnTarget) {
            delay(250L)
            return
        }
        val pageFinished = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            webView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!pageFinished.isCompleted) pageFinished.complete(true)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true && !pageFinished.isCompleted) {
                        pageFinished.complete(false)
                    }
                }
            }
            webView.loadUrl(targetUrl)
        }
        withTimeoutOrNull(PAGE_LOAD_TIMEOUT_MILLIS) { pageFinished.await() }
        // Allow SPA hydration (React / Next.js / Vue chat UI)
        delay(1_200L)
    }

    private suspend fun evalJson(webView: WebView, script: String): JSONObject =
        withContext(Dispatchers.Main) {
            val raw = suspendCancellableCoroutine<String> { cont ->
                webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value ?: "{}")
                }
            }
            parseEvaluateJavascriptJson(raw)
        }

    private fun parseEvaluateJavascriptJson(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return JSONObject()
        return runCatching {
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                // evaluateJavascript double-encodes string returns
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

    private fun buildInspectPageJs(): String = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            var hasPassword = !!document.querySelector('input[type="password"]');
            var composer = document.querySelector(
              'textarea:not([disabled]), div[contenteditable="true"], [role="textbox"]'
            );
            var isAuthPath = /\/(login|signin|sign-in|auth|oauth)(\b|\/|\?)/.test(href);
            if ((hasPassword && !composer) || (isAuthPath && !composer)) {
              return JSON.stringify({ loginWall: true, messageCount: 0, lastText: '', streaming: false, hasComposer: false });
            }
            var selectors = [
              '[data-message-author-role="assistant"]',
              '[data-role="assistant"]',
              '[class*="assistant-message" i]',
              '[class*="agent-message" i]',
              '[class*="ai-message" i]',
              '[class*="bot-message" i]',
              '.prose',
              'main article',
              '[class*="message-content" i]'
            ];
            var nodes = [];
            for (var i = 0; i < selectors.length; i++) {
              var found = document.querySelectorAll(selectors[i]);
              if (found && found.length > 0) {
                nodes = Array.prototype.slice.call(found);
                break;
              }
            }
            var lastText = '';
            if (nodes.length > 0) {
              var lastNode = nodes[nodes.length - 1];
              lastText = (lastNode.innerText || lastNode.textContent || '').trim();
            }
            var stopBtn = document.querySelector(
              'button[aria-label*="Stop" i], button[data-testid*="stop" i], [class*="streaming" i]'
            );
            return JSON.stringify({
              loginWall: false,
              messageCount: nodes.length,
              lastText: lastText,
              streaming: !!stopBtn,
              hasComposer: !!composer
            });
          } catch (e) {
            return JSON.stringify({ loginWall: false, messageCount: 0, lastText: '', streaming: false, hasComposer: false });
          }
        })();
    """.trimIndent()

    private fun buildSubmitPromptJs(prompt: String): String {
        val escapedPrompt = JSONObject.quote(prompt)
        return """
            (function() {
              try {
                var text = $escapedPrompt;
                var hasPassword = !!document.querySelector('input[type="password"]');
                var input = document.querySelector('textarea:not([disabled])') ||
                            document.querySelector('div[contenteditable="true"]') ||
                            document.querySelector('[role="textbox"]') ||
                            document.querySelector('input[type="text"]:not([disabled])');
                if (!input) {
                  return JSON.stringify({ ok: false, error: hasPassword ? 'session_expired' : 'composer_not_found' });
                }
                input.focus();
                if (input.tagName === 'TEXTAREA' || input.tagName === 'INPUT') {
                  var proto = input.tagName === 'TEXTAREA'
                    ? window.HTMLTextAreaElement.prototype
                    : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                  if (setter && setter.set) {
                    setter.set.call(input, text);
                  } else {
                    input.value = text;
                  }
                  input.dispatchEvent(new Event('input', { bubbles: true }));
                  input.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                  input.innerText = text;
                  input.dispatchEvent(new InputEvent('input', { bubbles: true, data: text, inputType: 'insertText' }));
                }
                var sendSelectors = [
                  'button[data-testid*="send" i]:not([disabled])',
                  'button[aria-label*="Send" i]:not([disabled])',
                  'button[aria-label*="Kirim" i]:not([disabled])',
                  'form button[type="submit"]:not([disabled])',
                  'button[type="submit"]:not([disabled])'
                ];
                var sendBtn = null;
                for (var i = 0; i < sendSelectors.length; i++) {
                  sendBtn = document.querySelector(sendSelectors[i]);
                  if (sendBtn) break;
                }
                if (sendBtn) {
                  sendBtn.click();
                } else {
                  var enterDown = new KeyboardEvent('keydown', {
                    key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
                  });
                  input.dispatchEvent(enterDown);
                }
                return JSON.stringify({ ok: true });
              } catch (e) {
                return JSON.stringify({ ok: false, error: 'js_inject_failed' });
              }
            })();
        """.trimIndent()
    }
}
