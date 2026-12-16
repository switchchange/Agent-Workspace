package com.bubu.agentworkspace.ai.webview

/**
 * Auto-approve watcher for Muse WebView agents (Filtered mode).
 *
 * Problem it solves: a Muse WebView agent stops dead when muse.ai shows a
 * tool-approval card ("Allow" / publish action) and nobody clicks it, so the
 * mandor relay stalls waiting for a reply that never comes. This watcher is
 * installed at document start on muse.ai origins and clicks ordinary,
 * one-time approval buttons automatically while an agent turn is running.
 *
 * Safety rules (Filtered, always on for headless turns):
 * - Only exact one-time labels are clicked: "Allow" / "Approve", or a
 *   publish action ("Post photo", "Publish", "Upload", "Share", ...) inside
 *   a card whose text is publish context.
 * - The button must sit in an approval-like card: a nearby negative option
 *   ("Don't ...", "Deny", "Reject", "Cancel") or approval/review wording.
 *   Ordinary page UI buttons are never clicked.
 * - "Always allow" is NEVER clicked (permanent grant), nor "Confirm"/"Send".
 * - Danger cards stay manual: payment/purchase, passwords/credentials,
 *   sign-out, invites, sharing with people, sending email/messages to a
 *   person, and cards whose main purpose is deleting.
 * - Clicks only happen while native code has armed the watcher for a
 *   headless turn (window.__awAutoApproveEnabled). The interactive login
 *   view is never armed, so a human driving the page is never overridden.
 * - Every click is queued in window.__awAutoApproveLog for the native side
 *   to drain into the audit log (time + label only).
 *
 * The "A task needs review" bar hides its card behind a Review sheet; the
 * watcher clicks that exact Review button to reveal the card, and a later
 * scan clicks the vetted Allow inside under the same rules.
 */
object AutoApproveScript {

    /** Origins the document-start script is allowed to run on. */
    val ORIGINS: Set<String> = setOf("https://muse.ai", "https://*.muse.ai")

    /**
     * Installs the watcher (idempotent). Safe to evaluate repeatedly; the
     * native tick re-evaluates it when the scan function is missing (SPA
     * navigation, WebView without document-start support).
     */
    val INSTALL_JS: String = """
        (() => {
          try {
            if (window.__awAutoApproveInstalled) return;
            window.__awAutoApproveInstalled = true;
            if (!Array.isArray(window.__awAutoApproveLog)) window.__awAutoApproveLog = [];
            if (typeof window.__awAutoApproveEnabled !== 'boolean') {
              window.__awAutoApproveEnabled = false;
            }
            var ALLOW_LABELS = { 'allow': 1, 'approve': 1 };
            var PUBLISH_LABELS = {
              'post photo': 1, 'post carousel': 1, 'post': 1, 'publish': 1,
              'publish now': 1, 'share': 1, 'upload': 1, 'schedule': 1
            };
            var NEVER_RE = /always (allow|approve)/i;
            var DANGER_RE = /\b(payment|pay now|purchase|buy|checkout|billing|subscribe|subscription|charge|bank|credit card|debit card|send money|transfer money|password|passcode|credential|api[ _-]?key|secret|access token|two-factor|2fa|log ?out|sign ?out|deactivate|invite|share with|security settings)\b|change (your )?email|[\u0024\u20ac\u00a3\u00a5]/i;
            var SEND_PERSON_RE = /\bsend (an? )?(email|message|sms|text message|dm|direct message)\b|\bemail to\b|\bmessage to\b/i;
            var DELETE_RE = /\b(delete|remove|erase|wipe|trash|purge|destroy)\b/i;
            var PUBLISH_CTX_RE = /\b(publish|post|upload|share|schedule)\b/i;
            var NEGATIVE_RE = /^(don'?t|do not|deny|reject|decline|cancel|not now|skip)\b/i;
            var APPROVAL_CTX_RE = /\b(allow|approve|approval|review|permission|needs review)\b/i;

            function labelOf(el) {
              var t = (el.innerText || el.textContent || '');
              return t.trim().toLowerCase().replace(/\s+/g, ' ');
            }
            function isVisible(el) {
              try {
                var r = el.getBoundingClientRect();
                if (r.width <= 0 || r.height <= 0) return false;
                var s = window.getComputedStyle(el);
                return s.display !== 'none' && s.visibility !== 'hidden';
              } catch (e) { return false; }
            }
            // Climb to the smallest ancestor that looks like a card: it holds
            // some explanatory text plus the buttons. Returns its text and
            // whether a negative option sits next to the affirmative.
            function cardInfo(btn) {
              var node = btn;
              for (var i = 0; i < 7 && node; i++) {
                node = node.parentElement;
                if (!node) break;
                var text = (node.innerText || '').trim();
                if (text.length < 15 || text.length > 2500) continue;
                var btns = node.querySelectorAll('button,[role="button"]');
                if (btns.length < 1 || btns.length > 8) continue;
                var hasNegative = false;
                for (var j = 0; j < btns.length; j++) {
                  if (btns[j] === btn) continue;
                  if (NEGATIVE_RE.test(labelOf(btns[j]))) { hasNegative = true; break; }
                }
                return { text: text, hasNegative: hasNegative };
              }
              return { text: '', hasNegative: false };
            }
            function recordAndClick(btn, label) {
              if (btn.__awClicked) return false;
              btn.__awClicked = true;
              window.__awAutoApproveLog.push({ at: Date.now(), label: label.slice(0, 32) });
              btn.click();
              return true;
            }
            function scan() {
              try {
                if (!window.__awAutoApproveEnabled) return;
                var host = location.hostname || '';
                if (host !== 'muse.ai' && host.slice(-8) !== '.muse.ai') return;
                var buttons = document.querySelectorAll('button,[role="button"]');
                for (var i = 0; i < buttons.length; i++) {
                  var b = buttons[i];
                  if (b.disabled || !isVisible(b)) continue;
                  var label = labelOf(b);
                  if (!label || NEVER_RE.test(label)) continue;
                  var isAllow = !!ALLOW_LABELS[label];
                  var isPublish = !!PUBLISH_LABELS[label];
                  if (!isAllow && !isPublish) continue;
                  var card = cardInfo(b);
                  // Must look like an approval prompt, not ordinary UI.
                  if (!card.hasNegative && !APPROVAL_CTX_RE.test(card.text)) continue;
                  if (DANGER_RE.test(card.text) || SEND_PERSON_RE.test(card.text)) continue;
                  if (isPublish && !PUBLISH_CTX_RE.test(card.text)) continue;
                  // A card mainly about deleting stays manual, unless it is
                  // a publish/upload card that merely mentions removal.
                  if (DELETE_RE.test(card.text) && !PUBLISH_CTX_RE.test(card.text)) continue;
                  if (recordAndClick(b, label)) return; // one per scan
                }
                // "A task needs review" bar: reveal the hidden card. The
                // next scan vets the Allow inside the sheet as usual.
                for (var k = 0; k < buttons.length; k++) {
                  var rb = buttons[k];
                  if (rb.disabled || !isVisible(rb)) continue;
                  if (labelOf(rb) !== 'review') continue;
                  var rcard = cardInfo(rb);
                  if (/needs review|task needs/i.test(rcard.text)) {
                    if (recordAndClick(rb, 'review')) return;
                  }
                }
              } catch (e) {}
            }
            window.__awScanAutoApprove = scan;
            try {
              var obs = new MutationObserver(function () { scan(); });
              obs.observe(document.documentElement, { childList: true, subtree: true });
            } catch (e) {}
            setInterval(scan, 1500);
            scan();
          } catch (e) {}
        })();
    """.trimIndent()

    /**
     * Native tick: arm the watcher for this headless turn, make sure it is
     * installed, scan once, and return the drained click log as JSON.
     * JS timers in a hidden WebView can be throttled, so the adapter calls
     * this on every poll while a turn runs.
     */
    fun tickJs(): String = """
        (() => {
          try {
            window.__awAutoApproveEnabled = true;
            if (typeof window.__awScanAutoApprove !== 'function') {
              $INSTALL_JS
              window.__awAutoApproveEnabled = true;
            }
            if (typeof window.__awScanAutoApprove === 'function') {
              window.__awScanAutoApprove();
            }
            var log = Array.isArray(window.__awAutoApproveLog)
              ? window.__awAutoApproveLog.splice(0) : [];
            return JSON.stringify(log);
          } catch (e) { return '[]'; }
        })();
    """.trimIndent()

    /** Disarm (interactive view): the watcher must never override a human. */
    const val DISARM_JS: String = "window.__awAutoApproveEnabled = false;"
}
