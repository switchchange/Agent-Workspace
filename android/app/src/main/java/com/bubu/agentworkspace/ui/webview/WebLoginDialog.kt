package com.bubu.agentworkspace.ui.webview

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager

/**
 * Full-screen interactive WebView authentication modal (Phase 3 / 4.txt §3).
 *
 * Binds the visible [WebView] to the agent's isolated profile (`aw_agent_<id>`) via
 * [WebViewSessionManager.configureIsolatedWebView], so manual login cookies are saved
 * strictly inside that account's profile and never leak to other web accounts.
 */
@Composable
fun WebLoginDialog(
    agentId: String,
    agentName: String,
    initialUrl: String,
    sessionManager: WebViewSessionManager,
    isIndonesian: Boolean = true,
    onLoginSaved: (currentUrl: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val targetUrl = remember(initialUrl) { sessionManager.normalizeUrl(initialUrl) }
    var currentUrl by remember { mutableStateOf(targetUrl) }
    var isLoading by remember { mutableStateOf(true) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewPooled by remember { mutableStateOf(false) }

    DisposableEffect(agentId) {
        onDispose {
            // v1.7.1: a pooled agent WebView is returned to the pool
            // alive (session/page intact), never destroyed here.
            webViewRef?.let { wv ->
                sessionManager.releaseInteractiveWebView(agentId, wv, webViewPooled)
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isIndonesian) "Sesi Agen: $agentName" else "Agent Session: $agentName",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (sessionManager.isMultiProfileSupported()) {
                                    if (isIndonesian) "Profil Terisolasi: ${sessionManager.profileNameFor(agentId)}"
                                    else "Isolated Profile: ${sessionManager.profileNameFor(agentId)}"
                                } else {
                                    if (isIndonesian) "Vault Cookie Terenkripsi per Akun"
                                    else "Encrypted Per-Account Cookie Vault"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(onClick = onDismiss) {
                            Text(if (isIndonesian) "Tutup" else "Close")
                        }
                    }
                    Text(
                        text = currentUrl,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (sessionManager.isRotatePending(agentId)) {
                        // v1.7.14 manual rotation fallback for THIS
                        // agent only: light page, then pin thread URL.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { webViewRef?.loadUrl("https://muse.ai/thread/new") },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (isIndonesian) "Thread Baru" else "New Thread", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { webViewRef?.stopLoading() },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (isIndonesian) "Stop Render" else "Stop Render", maxLines = 1)
                            }
                            Button(
                                onClick = { onLoginSaved(webViewRef?.url ?: currentUrl) },
                                modifier = Modifier.weight(1.4f),
                            ) {
                                Text(if (isIndonesian) "Pin URL Ini" else "Pin This URL", maxLines = 1)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { webViewRef?.reload() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isIndonesian) "Muat Ulang" else "Reload", maxLines = 1)
                        }
                        Button(
                            onClick = { onLoginSaved(webViewRef?.url ?: currentUrl) },
                            modifier = Modifier.weight(1.6f),
                        ) {
                            Text(
                                if (isIndonesian) "Simpan Sesi Login" else "Save Login Session",
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                // v1.7.13 Carbon low: clip the WebView surface to
                // its box so a hung pooled renderer cannot paint
                // over the whole dialog (white-screen bug).
                Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        // Mount this agent's own pooled WebView when idle
                        // so Master fixes the real page; same isolated
                        // profile either way.
                        val (obtained, pooled) = sessionManager.obtainInteractiveWebView(agentId)
                        webViewPooled = pooled
                        // v1.7.13: reset pooled offscreen properties
                        // before mount; stop a hung giant-thread load
                        // when rotation is pending (cookies untouched).
                        (obtained.parent as? ViewGroup)?.removeView(obtained)
                        obtained.alpha = 1f
                        obtained.visibility = View.VISIBLE
                        if (sessionManager.isRotatePending(agentId)) {
                            runCatching { obtained.stopLoading() }
                        }
                        obtained.apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            if (!pooled) sessionManager.configureIsolatedWebView(agentId, this)
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    isLoading = true
                                    if (!url.isNullOrBlank()) currentUrl = url
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    if (!url.isNullOrBlank()) currentUrl = url
                                    runCatching { sessionManager.cookieManagerFor(agentId).flush() }
                                }
                            }
                            webViewRef = this
                            // Pooled view already on the chat page: keep
                            // it as-is (banner/login state visible);
                            // otherwise load the target.
                            val cur = url.orEmpty()
                            if (cur.isBlank() || cur == "about:blank") loadUrl(targetUrl)
                            else { currentUrl = cur; isLoading = false }
                        }
                    },
                )
                }
            }
        }
    }
}
