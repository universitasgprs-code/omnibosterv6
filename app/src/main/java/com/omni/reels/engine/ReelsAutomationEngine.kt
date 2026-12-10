package com.omni.reels.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.omni.reels.data.AccountRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLDecoder
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

data class CommentResult(
    val cookies: String,
    val detectedCategory: String,
    val sentComment: String
)

class ReelsAutomationEngine(private val context: Context) {

    private val smartComments = SmartCommentEngine(context)

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; SM-A536E) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.104 Mobile Safari/537.36"
        private const val FB_BASE = "https://www.facebook.com/"
    }

    private fun hasAuthCookie(cookies: String): Boolean {
        return cookies.contains("c_user=") && cookies.contains("xs=")
    }

    private fun decodeBase32(secret: String): ByteArray {
        val clean = secret.uppercase().replace(Regex("[^A-Z2-7]"), "")
        if (clean.isEmpty()) return ByteArray(0)
        val out = ArrayList<Byte>()
        var buffer = 0
        var bitsLeft = 0
        for (ch in clean) {
            val val5 = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in '2'..'7' -> ch.code - '2'.code + 26
                else -> continue
            }
            buffer = (buffer shl 5) or val5
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    private fun generateTotpCode(secretBase32: String): String? {
        return try {
            val key = decodeBase32(secretBase32)
            if (key.isEmpty()) return null
            val counter = System.currentTimeMillis() / 1000L / 30L
            val data = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            val hash = mac.doFinal(data)
            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)
            val otp = binary % 1_000_000
            otp.toString().padStart(6, '0')
        } catch (_: Exception) {
            null
        }
    }

    private fun unquoteJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try {
            val parsed = JSONTokener(raw).nextValue()
            parsed?.toString() ?: ""
        } catch (_: Exception) {
            raw.trim('"')
        }
    }

    private suspend fun restoreCookies(savedCookies: String) = withContext(Dispatchers.Main) {
        val cm = CookieManager.getInstance()
        val cleared = CompletableDeferred<Unit>()
        cm.removeAllCookies { cleared.complete(Unit) }
        cleared.await()
        cm.setAcceptCookie(true)
        if (savedCookies.isNotBlank()) {
            savedCookies.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                cm.setCookie(FB_BASE, pair)
                cm.setCookie("https://m.facebook.com/", pair)
                cm.setCookie("https://mbasic.facebook.com/", pair)
            }
        }
        cm.flush()
    }

    private suspend fun dumpCookies(): String = withContext(Dispatchers.Main) {
        val cm = CookieManager.getInstance()
        cm.flush()
        cm.getCookie(FB_BASE) ?: cm.getCookie("https://m.facebook.com/") ?: ""
    }

    private fun normalizeDesktopReelsUrl(url: String): String {
        return url.trim()
            .replace("https://m.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("http://m.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://mbasic.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://web.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("http://web.facebook.com", "https://www.facebook.com", ignoreCase = true)
    }

    private fun extractReelId(url: String): String? {
        val patterns = listOf(
            Regex("""/reel/(\d+)"""),
            Regex("""/reels/(\d+)"""),
            Regex("""/videos/(\d+)"""),
            Regex("""[?&]v=(\d+)"""),
            Regex("""/share/r/([a-zA-Z0-9_-]+)""")
        )
        for (rx in patterns) {
            val m = rx.find(url)
            if (m != null && m.groupValues.size > 1) return m.groupValues[1]
        }
        return null
    }

    private fun buildCandidateUrls(rawUrl: String, preferMbasic: Boolean = false): List<String> {
        val primary = normalizeDesktopReelsUrl(rawUrl)
        val reelId = extractReelId(primary)
        val list = LinkedHashSet<String>()
        if (preferMbasic && reelId != null && reelId.all { it.isDigit() }) {
            list.add("https://mbasic.facebook.com/story.php?story_fbid=$reelId&id=1")
            list.add("https://mbasic.facebook.com/watch/?v=$reelId")
            list.add("https://m.facebook.com/story.php?story_fbid=$reelId&id=1")
            list.add("https://m.facebook.com/reel/$reelId")
        }
        list.add(primary)
        if (reelId != null && reelId.all { it.isDigit() }) {
            list.add("https://www.facebook.com/watch/?v=$reelId")
            list.add("https://www.facebook.com/$reelId")
            list.add("https://m.facebook.com/story.php?story_fbid=$reelId&id=1")
            list.add("https://mbasic.facebook.com/story.php?story_fbid=$reelId&id=1")
        }
        return list.toList()
    }

    private suspend fun <T> withIsolatedWebView(
        account: AccountRecord,
        useMobileViewport: Boolean = false,
        block: suspend (suspend (String) -> Unit, suspend (String) -> String) -> T
    ): T = withIsolatedWebViewNative(account, useMobileViewport) { load, eval, _ ->
        block(load, eval)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun <T> withIsolatedWebViewNative(
        account: AccountRecord,
        useMobileViewport: Boolean = false,
        block: suspend (suspend (String) -> Unit, suspend (String) -> String, suspend () -> Unit) -> T
    ): T {
        restoreCookies(account.cookies)

        val effectiveUa = if (useMobileViewport) {
            MOBILE_UA
        } else if (account.userAgent.contains("Mobile", ignoreCase = true)) {
            DESKTOP_UA
        } else {
            account.userAgent
        }

        val webView = withContext(Dispatchers.Main) {
            WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.useWideViewPort = !useMobileViewport
                settings.loadWithOverviewMode = !useMobileViewport
                settings.userAgentString = effectiveUa
                if (!useMobileViewport) {
                    layout(0, 0, 1280, 900)
                } else {
                    layout(0, 0, 412, 915)
                }
            }
        }

        val loadUrlAndWait: suspend (String) -> Unit = { targetUrl ->
            val loaded = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val urlStr = request?.url?.toString() ?: return false
                        val scheme = request.url?.scheme?.lowercase() ?: ""
                        if (scheme != "http" && scheme != "https") {
                            if (scheme == "intent" && urlStr.contains("S.browser_fallback_url=")) {
                                try {
                                    val rawFallback = urlStr.substringAfter("S.browser_fallback_url=").substringBefore(";")
                                    val decoded = URLDecoder.decode(rawFallback, "UTF-8")
                                    if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
                                        view?.loadUrl(normalizeDesktopReelsUrl(decoded))
                                    }
                                } catch (_: Exception) {}
                            }
                            return true
                        }
                        return false
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        val desc = error?.description?.toString() ?: "Koneksi internet gagal"
                        if (desc.contains("ERR_UNKNOWN_URL_SCHEME", ignoreCase = true)) return
                        if (request?.isForMainFrame == true && !loaded.isCompleted) {
                            loaded.completeExceptionally(IllegalStateException("Gagal memuat halaman: $desc"))
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!loaded.isCompleted) {
                            if (url != null && url.startsWith("chrome-error://")) {
                                loaded.completeExceptionally(IllegalStateException("Halaman gagal dimuat (periksa koneksi internet)"))
                            } else {
                                loaded.complete(Unit)
                            }
                        }
                    }
                }
                webView.loadUrl(targetUrl)
            }
            withTimeout(35_000) { loaded.await() }
            delay(Random.nextLong(2200, 3600))
        }

        val evalJs: suspend (String) -> String = { script ->
            val res = CompletableDeferred<String>()
            withContext(Dispatchers.Main) {
                webView.evaluateJavascript(script) { value ->
                    res.complete(unquoteJsString(value))
                }
            }
            withTimeout(15_000) { res.await() }
        }

        val pressNativeEnter: suspend () -> Unit = {
            withContext(Dispatchers.Main) {
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                webView.requestFocus()
                val now = SystemClock.uptimeMillis()
                webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
                webView.dispatchKeyEvent(KeyEvent(now, now + 45, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
            }
        }

        try {
            return block(loadUrlAndWait, evalJs, pressNativeEnter)
        } finally {
            withContext(Dispatchers.Main) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private suspend fun fillAndSubmitLoginForm(eval: suspend (String) -> String, email: String, pass: String): String {
        val escapedEmail = JSONObject.quote(email)
        val escapedPass = JSONObject.quote(pass)
        return eval("""
            (function(){
                const e = document.querySelector('input#email, input[name="email"], input[type="text"][autocomplete="username"]');
                const p = document.querySelector('input#pass, input[name="pass"], input[type="password"]');
                if (!e || !p) return 'NO_FORM';

                const setVal = (el, val) => {
                    el.focus();
                    const proto = el.tagName === 'INPUT' ? window.HTMLInputElement.prototype : window.HTMLTextAreaElement.prototype;
                    const desc = Object.getOwnPropertyDescriptor(proto, 'value');
                    if (desc && desc.set) desc.set.call(el, val);
                    else el.value = val;
                    el.dispatchEvent(new Event('input', {bubbles:true}));
                    el.dispatchEvent(new Event('change', {bubbles:true}));
                };

                setVal(e, $escapedEmail);
                setVal(p, $escapedPass);

                const b = document.querySelector('button[name="login"], button#loginbutton, input[name="login"], button[type="submit"], [role="button"][aria-label*="Masuk"], [role="button"][aria-label*="Log In"]');
                if (b) { b.click(); return 'CLICKED'; }
                const form = p.closest('form');
                if (form) { form.submit(); return 'FORM_SUBMIT'; }
                return 'NO_BTN';
            })();
        """.trimIndent())
    }

    private suspend fun trySubmit2faTotp(eval: suspend (String) -> String, totpSecret: String): Boolean {
        if (totpSecret.isBlank()) return false
        val code = generateTotpCode(totpSecret) ?: return false
        val escapedCode = JSONObject.quote(code)

        val state = eval("""
            (function(){
                const inp = document.querySelector('input#approvals_code, input[name="approvals_code"], input[autocomplete="one-time-code"], input[type="tel"], input[type="number"], input[type="text"]');
                if (!inp) return 'NO_2FA_INPUT';
                inp.focus();
                const desc = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                if (desc && desc.set) desc.set.call(inp, $escapedCode);
                else inp.value = $escapedCode;
                inp.dispatchEvent(new Event('input', {bubbles:true}));
                inp.dispatchEvent(new Event('change', {bubbles:true}));

                const btn = document.querySelector('#checkpointSubmitButton, button[type="submit"], input[type="submit"], [role="button"][aria-label*="Lanjutkan"], [role="button"][aria-label*="Continue"], [role="button"][aria-label*="Kirim"], [role="button"][aria-label*="Submit"]');
                if (btn) { btn.click(); return '2FA_CLICKED'; }
                const form = inp.closest('form');
                if (form) { form.submit(); return '2FA_SUBMIT'; }
                return '2FA_NO_BTN';
            })();
        """.trimIndent())

        if (state == "2FA_CLICKED" || state == "2FA_SUBMIT") {
            delay(Random.nextLong(5500, 8000))
            eval("""
                (function(){
                    const btn = document.querySelector('#checkpointSubmitButton, button[type="submit"], [role="button"][aria-label*="Percayai"], [role="button"][aria-label*="Trust"], [role="button"][aria-label*="Simpan"], [role="button"][aria-label*="Save"], [role="button"][aria-label*="Lanjutkan"], [role="button"][aria-label*="Continue"]');
                    if (btn) btn.click();
                })();
            """.trimIndent())
            delay(Random.nextLong(4000, 6000))
            return true
        }
        return false
    }

    suspend fun loginFacebook(account: AccountRecord): Pair<String, String> {
        val desktopErr = try {
            return withIsolatedWebView(account, useMobileViewport = false) { load, eval ->
                load("https://www.facebook.com/login")
                if (!hasAuthCookie(dumpCookies())) {
                    val state = fillAndSubmitLoginForm(eval, account.email, account.password)
                    if (state == "CLICKED" || state == "FORM_SUBMIT") {
                        delay(Random.nextLong(6500, 9500))
                    }
                }
                var urlNow = eval("window.location.href")
                if (urlNow.contains("checkpoint", ignoreCase = true) || urlNow.contains("two_step_verification", ignoreCase = true)) {
                    if (account.totpSecret.isNotBlank()) {
                        trySubmit2faTotp(eval, account.totpSecret)
                        urlNow = eval("window.location.href")
                    }
                    if (!hasAuthCookie(dumpCookies()) && (urlNow.contains("checkpoint", ignoreCase = true) || urlNow.contains("two_step_verification", ignoreCase = true))) {
                        throw IllegalStateException("Akun terkena 2FA/Checkpoint — gunakan tombol Login Manual di Dashboard")
                    }
                }
                val cookiesNow = dumpCookies()
                if (!hasAuthCookie(cookiesNow)) {
                    val snippet = eval("(document.body && document.body.innerText ? document.body.innerText.slice(0, 120).split(' ').join(' ') : '')")
                    throw IllegalStateException("Login Desktop belum masuk ($snippet)")
                }
                Pair("ACTIVE", cookiesNow)
            }
        } catch (e: Exception) {
            if (e.message?.contains("Checkpoint", ignoreCase = true) == true) throw e
            e.message ?: "Login Desktop gagal"
        }

        return withIsolatedWebView(account, useMobileViewport = true) { load, eval ->
            load("https://m.facebook.com/login/")
            if (!hasAuthCookie(dumpCookies())) {
                val state = fillAndSubmitLoginForm(eval, account.email, account.password)
                if (state == "CLICKED" || state == "FORM_SUBMIT") {
                    delay(Random.nextLong(6500, 9500))
                }
            }
            var urlNow = eval("window.location.href")
            if (urlNow.contains("checkpoint", ignoreCase = true) || urlNow.contains("two_step_verification", ignoreCase = true)) {
                if (account.totpSecret.isNotBlank()) {
                    trySubmit2faTotp(eval, account.totpSecret)
                    urlNow = eval("window.location.href")
                }
                if (!hasAuthCookie(dumpCookies()) && (urlNow.contains("checkpoint", ignoreCase = true) || urlNow.contains("two_step_verification", ignoreCase = true))) {
                    throw IllegalStateException("Akun terkena 2FA/Checkpoint — gunakan tombol Login Manual di Dashboard")
                }
            }
            val cookiesNow = dumpCookies()
            if (!hasAuthCookie(cookiesNow)) {
                throw IllegalStateException("Login gagal — gunakan Login Manual atau cek 2FA ($desktopErr)")
            }
            Pair("ACTIVE", cookiesNow)
        }
    }

    private suspend fun playReelsRetention(eval: suspend (String) -> String, watchSeconds: Int) {
        eval("""
            (function(){
                const v = document.querySelector('video');
                if (v) { v.muted = true; v.play().catch(()=>{}); return 'PLAYING'; }
                return 'NO_VIDEO';
            })();
        """.trimIndent())
        val totalMs = watchSeconds.coerceAtLeast(10) * 1000L
        val endAt = System.currentTimeMillis() + totalMs
        while (System.currentTimeMillis() < endAt) {
            delay(Random.nextLong(2500, 4500))
        }
    }

    private suspend fun extractReelsCaption(eval: suspend (String) -> String): String {
        return eval("""
            (function(){
                const meta = document.querySelector('meta[property="og:description"], meta[name="description"]');
                const metaTxt = meta ? meta.getAttribute('content') || '' : '';
                const bodyTxt = (document.body && document.body.innerText) ? document.body.innerText.slice(0, 700) : '';
                return (document.title || '') + ' ' + metaTxt + ' ' + bodyTxt;
            })();
        """.trimIndent())
    }

    private suspend fun verifyAndPlayVideo(
        eval: suspend (String) -> String,
        watchSeconds: Int
    ): Pair<Boolean, String> {
        val pageUrl = eval("window.location.href")
        if (pageUrl.contains("/login", ignoreCase = true) || pageUrl.contains("checkpoint", ignoreCase = true)) {
            return Pair(false, "Sesi login/checkpoint pada $pageUrl")
        }

        // Cari elemen <video> dan paksa putar (hingga 5 kali percobaan)
        var videoReady = false
        for (attempt in 1..5) {
            val status = eval("""
                (function(){
                    const v = document.querySelector('video');
                    if (!v) return 'NO_VIDEO';
                    v.muted = true;
                    v.playsInline = true;
                    v.scrollIntoView({block:'center'});
                    try { v.play().catch(()=>{}); } catch(_){}
                    const playBtn = document.querySelector('[aria-label*="Putar"], [aria-label*="Play"], [role="button"][aria-label*="putar"]');
                    if (v.paused && playBtn) { try { playBtn.click(); } catch(_){} }
                    return 'FOUND:' + (v.currentTime || 0).toFixed(2) + ':paused=' + v.paused + ':rs=' + v.readyState;
                })();
            """.trimIndent())
            if (status.startsWith("FOUND:")) {
                videoReady = true
                break
            }
            delay(1500)
        }

        if (!videoReady) {
            return Pair(false, "Elemen video Reels tidak ditemukan di halaman")
        }

        val startTimeStr = eval("(function(){ const v = document.querySelector('video'); return v ? String(v.currentTime || 0) : '-1'; })();")
        val startTime = startTimeStr.toDoubleOrNull() ?: 0.0

        val totalMs = watchSeconds.coerceAtLeast(10) * 1000L
        val endAt = System.currentTimeMillis() + totalMs
        var maxObservedTime = startTime
        var progressed = false

        while (System.currentTimeMillis() < endAt) {
            delay(Random.nextLong(2500, 3500))
            val tick = eval("""
                (function(){
                    const v = document.querySelector('video');
                    if (!v) return 'NO_VIDEO';
                    if (v.paused && !v.ended) {
                        v.muted = true;
                        try { v.play().catch(()=>{}); } catch(_){}
                    }
                    return String(v.currentTime || 0) + '|' + String(v.paused) + '|' + String(v.readyState);
                })();
            """.trimIndent())
            val parts = tick.split("|")
            val curTime = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            if (curTime > maxObservedTime + 0.5 || (curTime > 1.0 && startTime == 0.0)) {
                progressed = true
            }
            if (curTime > maxObservedTime) {
                maxObservedTime = curTime
            }
        }

        val delta = maxObservedTime - startTime
        if (!progressed && delta < 1.5) {
            return Pair(false, "Video tidak berputar (currentTime tertahan di ${"%.1f".format(maxObservedTime)}s)")
        }

        return Pair(true, "Berputar ${"%.1f".format(delta.coerceAtLeast(maxObservedTime))}s")
    }

    suspend fun viewReels(account: AccountRecord, targetUrl: String, watchSeconds: Int): String {
        val candidates = buildCandidateUrls(targetUrl, preferMbasic = false)
            .filterNot { it.contains("mbasic.facebook.com") }
        var lastError = "Video Reels gagal diputar"

        for (candidateUrl in candidates) {
            val useMobileVp = candidateUrl.contains("m.facebook.com")
            val result = withIsolatedWebView(account, useMobileViewport = useMobileVp) { load, eval ->
                load(candidateUrl)
                val (ok, detail) = verifyAndPlayVideo(eval, watchSeconds)
                if (ok) {
                    Pair<String?, String?>(dumpCookies(), null)
                } else {
                    Pair<String?, String?>(null, "$detail ($candidateUrl)")
                }
            }
            if (result.first != null) {
                return result.first!!
            }
            lastError = result.second ?: lastError
        }

        throw IllegalStateException(lastError)
    }

    private suspend fun tryPostCommentOnCurrentPage(
        eval: suspend (String) -> String,
        pressNativeEnter: suspend () -> Unit,
        commentText: String
    ): String? {
        val pageUrl = eval("window.location.href")
        if (pageUrl.contains("/login", ignoreCase = true) || pageUrl.contains("checkpoint", ignoreCase = true)) {
            return "Sesi kedaluwarsa/Checkpoint pada $pageUrl"
        }

        eval("window.scrollBy(0, 350);")
        delay(1200)

        var boxFound = false
        for (attempt in 1..7) {
            val probe = eval("""
                (function(){
                    const isVisible = (el) => {
                        if (!el) return false;
                        const r = el.getBoundingClientRect();
                        return r.width > 0 && r.height > 0;
                    };
                    const boxes = Array.from(document.querySelectorAll(
                        'div[contenteditable="true"][role="textbox"], div[contenteditable="true"][aria-label*="Komentar"], div[contenteditable="true"][aria-label*="Comment"], div[contenteditable="true"][aria-label*="Tulis"], div[contenteditable="true"][aria-label*="Write"], div[contenteditable="true"][data-lexical-editor="true"], textarea[name="comment_text"], textarea, input[name="comment_text"]'
                    )).filter(isVisible);
                    if (boxes.length > 0) return 'FOUND';

                    const candidates = Array.from(document.querySelectorAll('[role="button"], button, a')).filter(isVisible);
                    for (const el of candidates) {
                        const aria = (el.getAttribute('aria-label') || '').toLowerCase();
                        const txt = (el.innerText || '').trim().toLowerCase();
                        if (
                            aria.includes('komentar') || aria.includes('comment') ||
                            txt === 'komentari' || txt === 'komentar' || txt === 'comment' ||
                            txt.includes('tulis komentar') || txt.includes('write a comment')
                        ) {
                            el.click();
                            return 'CLICKED_TRIGGER';
                        }
                    }
                    window.scrollBy(0, 260);
                    return 'WAITING';
                })();
            """.trimIndent())

            if (probe == "FOUND") {
                boxFound = true
                break
            }
            delay(1800)
        }

        if (!boxFound) {
            val diag = eval("""
                (function(){
                    const title = (document.title || '').slice(0, 50);
                    const ceCount = document.querySelectorAll('[contenteditable="true"]').length;
                    const taCount = document.querySelectorAll('textarea, input[name="comment_text"]').length;
                    return 'title=' + title + ' | ce=' + ceCount + ' | ta=' + taCount;
                })();
            """.trimIndent())
            return "Kotak komentar tidak muncul ($diag)"
        }

        val quotedText = JSONObject.quote(commentText)
        // Tahap 1: Ketik teks ke kotak komentar yang aktif
        val typeResult = eval("""
            (function(){
                const isVisible = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const boxes = Array.from(document.querySelectorAll(
                    'div[contenteditable="true"][role="textbox"], div[contenteditable="true"][aria-label*="Komentar"], div[contenteditable="true"][aria-label*="Comment"], div[contenteditable="true"][aria-label*="Tulis"], div[contenteditable="true"][aria-label*="Write"], div[contenteditable="true"][data-lexical-editor="true"], textarea[name="comment_text"], textarea, input[name="comment_text"]'
                )).filter(isVisible);
                const box = boxes[boxes.length - 1];
                if (!box) return 'NO_BOX';

                box.scrollIntoView({block:'center'});
                box.click();
                box.focus();

                if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                    const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')?.set
                        || Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;
                    if (setter) setter.call(box, $quotedText);
                    else box.value = $quotedText;
                    box.dispatchEvent(new Event('input', {bubbles:true}));
                    box.dispatchEvent(new Event('change', {bubbles:true}));
                    return 'TYPED_INPUT';
                } else {
                    try {
                        const sel = window.getSelection();
                        const range = document.createRange();
                        range.selectNodeContents(box);
                        sel.removeAllRanges();
                        sel.addRange(range);
                    } catch (_) {}
                    let inserted = false;
                    try { inserted = document.execCommand('insertText', false, $quotedText); } catch (_) {}
                    if (!inserted || !(box.innerText || '').trim()) {
                        try {
                            const dt = new DataTransfer();
                            dt.setData('text/plain', $quotedText);
                            box.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true}));
                        } catch (_) {}
                    }
                    if (!(box.innerText || '').trim()) {
                        box.innerText = $quotedText;
                        box.dispatchEvent(new InputEvent('input', {bubbles:true, inputType:'insertText', data:$quotedText}));
                    }
                    return (box.innerText || '').trim() ? 'TYPED_CE' : 'TYPE_EMPTY';
                }
            })();
        """.trimIndent())

        if (typeResult == "NO_BOX" || typeResult == "TYPE_EMPTY") {
            return "Gagal mengetik teks ke kotak komentar ($typeResult)"
        }

        // Jeda agar state React/Lexical aktif dan tombol Kirim di dalam composer siap diklik
        delay(Random.nextLong(1400, 2200))

        // Tahap 2: Cari tombol Kirim HANYA di dalam wadah composer kotak komentar aktif (bukan seluruh halaman)
        val sendResult = eval("""
            (function(){
                const isVisible = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const boxes = Array.from(document.querySelectorAll(
                    'div[contenteditable="true"][role="textbox"], div[contenteditable="true"][aria-label*="Komentar"], div[contenteditable="true"][aria-label*="Comment"], div[contenteditable="true"][aria-label*="Tulis"], div[contenteditable="true"][aria-label*="Write"], div[contenteditable="true"][data-lexical-editor="true"], textarea[name="comment_text"], textarea, input[name="comment_text"]'
                )).filter(isVisible);
                const box = boxes[boxes.length - 1];
                if (!box) return 'NO_BOX';

                // Prioritas 1: Jika berada di dalam <form> HTML standar (seperti mbasic.facebook.com)
                const form = box.closest('form');
                if (form) {
                    const sub = form.querySelector('input[type="submit"], button[type="submit"]');
                    if (sub && !sub.disabled) {
                        sub.click();
                        return 'FORM_SUBMIT';
                    }
                }

                // Prioritas 2: Cari container composer terdekat (hingga 10 level ke atas)
                let scope = form;
                if (!scope) {
                    let cur = box.parentElement;
                    for (let i = 0; i < 10 && cur && cur !== document.body; i++) {
                        if (cur.querySelector('#focused-state-composer-submit, [role="button"][aria-label*="Kirim"], [role="button"][aria-label*="Send"], [role="button"][aria-label*="Komentari"], [role="button"][aria-label*="Comment"], [role="button"][aria-label*="Post"], button[type="submit"], input[type="submit"]')) {
                            scope = cur;
                            break;
                        }
                        cur = cur.parentElement;
                    }
                }
                if (!scope) scope = box.closest('[role="dialog"]') || document.body;

                const blockedWords = ['emoji', 'stiker', 'sticker', 'gif', 'foto', 'photo', 'kamera', 'camera', 'avatar', 'batal', 'cancel', 'lampirkan', 'attach', 'tutup', 'close', 'bagikan', 'share', 'suka', 'like'];
                const sendSelectors = [
                    '#focused-state-composer-submit [role="button"]',
                    '#focused-state-composer-submit',
                    '[role="button"][aria-label*="Kirim"]',
                    '[role="button"][aria-label*="Send"]',
                    '[role="button"][aria-label*="Komentari"]',
                    '[role="button"][aria-label*="Comment"]',
                    '[role="button"][aria-label*="Balas"]',
                    '[role="button"][aria-label*="Post"]',
                    'button[type="submit"]',
                    'input[type="submit"]'
                ];
                for (const sel of sendSelectors) {
                    const btns = Array.from(scope.querySelectorAll(sel)).filter(isVisible);
                    for (const btn of btns) {
                        if (btn === box || btn.contains(box)) continue;
                        if (btn.getAttribute('aria-disabled') === 'true' || btn.disabled) continue;
                        const label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.innerText || '') + ' ' + (btn.value || '')).toLowerCase();
                        if (blockedWords.some(w => label.includes(w))) continue;
                        btn.click();
                        return 'CLICKED_SCOPED_SEND';
                    }
                }

                // Prioritas 3: Fallback geometris — klik tombol paling kanan yang sejajar/tepat di bawah kotak komentar
                const boxRect = box.getBoundingClientRect();
                const nearbyBtns = Array.from(scope.querySelectorAll('[role="button"], button')).filter(btn => {
                    if (!isVisible(btn) || btn === box || btn.contains(box)) return false;
                    if (btn.getAttribute('aria-disabled') === 'true' || btn.disabled) return false;
                    const label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.innerText || '')).toLowerCase();
                    if (blockedWords.some(w => label.includes(w))) return false;
                    const r = btn.getBoundingClientRect();
                    const nearY = r.top >= boxRect.top - 25 && r.bottom <= boxRect.bottom + 85;
                    const rightOfBox = r.left >= boxRect.left + (boxRect.width * 0.45);
                    return nearY && rightOfBox && r.width <= 120 && r.height <= 80;
                }).sort((a, b) => b.getBoundingClientRect().right - a.getBoundingClientRect().right);

                if (nearbyBtns.length > 0) {
                    nearbyBtns[0].click();
                    return 'CLICKED_GEO_SEND';
                }

                return 'NO_SCOPED_BTN';
            })();
        """.trimIndent())

        val probeSnippet = JSONObject.quote(commentText.trim().take(24))
        val checkStillInBoxScript = """
            (function(){
                const isVisible = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const boxes = Array.from(document.querySelectorAll(
                    'div[contenteditable="true"][role="textbox"], div[contenteditable="true"][aria-label*="Komentar"], div[contenteditable="true"][aria-label*="Comment"], div[contenteditable="true"][data-lexical-editor="true"], textarea[name="comment_text"], textarea, input[name="comment_text"]'
                )).filter(isVisible);
                const box = boxes[boxes.length - 1];
                const boxTxt = box ? ((box.value !== undefined ? box.value : box.innerText) || '').trim() : '';
                const snippet = $probeSnippet;
                if (box && snippet && boxTxt.includes(snippet)) {
                    return 'STILL_IN_BOX';
                }
                return 'VERIFIED';
            })();
        """.trimIndent()

        if (sendResult == "CLICKED_SCOPED_SEND" || sendResult == "FORM_SUBMIT" || sendResult == "CLICKED_GEO_SEND") {
            delay(Random.nextLong(3500, 5000))
            if (eval(checkStillInBoxScript) == "VERIFIED") {
                return null
            }
        }

        // Tahap 3: Jika tombol kirim tidak ada atau teks masih tertahan, kirim Native Android KeyEvent.KEYCODE_ENTER
        eval("""
            (function(){
                const isVisible = (el) => {
                    if (!el) return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const boxes = Array.from(document.querySelectorAll(
                    'div[contenteditable="true"][role="textbox"], div[contenteditable="true"][aria-label*="Komentar"], div[contenteditable="true"][aria-label*="Comment"], div[contenteditable="true"][data-lexical-editor="true"], textarea[name="comment_text"], textarea, input[name="comment_text"]'
                )).filter(isVisible);
                const box = boxes[boxes.length - 1];
                if (box) { box.click(); box.focus(); }
            })();
        """.trimIndent())
        delay(500)
        pressNativeEnter()
        delay(Random.nextLong(4500, 6500))

        val finalVerify = eval(checkStillInBoxScript)
        if (finalVerify == "STILL_IN_BOX") {
            return "Teks masih tertahan di kotak komentar ($sendResult + NATIVE_ENTER) — mencoba rute lain"
        }

        return null
    }

    suspend fun likeReels(account: AccountRecord, targetUrl: String, watchSeconds: Int): String {
        var workingAccount = account
        if (!hasAuthCookie(workingAccount.cookies)) {
            val (_, freshCookies) = loginFacebook(workingAccount)
            workingAccount = workingAccount.copy(cookies = freshCookies)
        }

        val candidates = buildCandidateUrls(targetUrl)
        var lastError = "Tombol Like Reels tidak ditemukan"

        for ((index, candidateUrl) in candidates.withIndex()) {
            val useMobileVp = candidateUrl.contains("mbasic.facebook.com") || candidateUrl.contains("m.facebook.com")
            val liked = withIsolatedWebView(workingAccount, useMobileViewport = useMobileVp) { load, eval ->
                load(candidateUrl)
                if (index == 0) {
                    playReelsRetention(eval, watchSeconds.coerceIn(8, 20))
                }
                val pageUrl = eval("window.location.href")
                if (pageUrl.contains("/login", ignoreCase = true) || pageUrl.contains("checkpoint", ignoreCase = true)) {
                    return@withIsolatedWebView "SESSION_ERR"
                }

                var clicked = false
                for (attempt in 1..5) {
                    val res = eval("""
                        (function(){
                            const isVisible = (el) => {
                                if (!el) return false;
                                const r = el.getBoundingClientRect();
                                return r.width > 0 && r.height > 0;
                            };
                            const pressed = document.querySelector('[aria-label*="Hapus Suka"], [aria-label*="Remove Like"], [role="button"][aria-pressed="true"]');
                            if (pressed && ((pressed.getAttribute('aria-label') || '').toLowerCase().includes('suka') || (pressed.getAttribute('aria-label') || '').toLowerCase().includes('like'))) {
                                return 'ALREADY_LIKED';
                            }
                            const candidates = Array.from(document.querySelectorAll('[role="button"], button, a')).filter(isVisible);
                            for (const el of candidates) {
                                const aria = (el.getAttribute('aria-label') || '').toLowerCase();
                                const txt = (el.innerText || '').trim().toLowerCase();
                                const isNegative = aria.includes('tidak suka') || aria.includes('unlike') || aria.includes('hapus suka') || aria.includes('remove like');
                                if (!isNegative && (
                                    aria === 'suka' || aria === 'like' ||
                                    aria.startsWith('suka ') || aria.startsWith('like ') ||
                                    aria.includes('tombol suka') || aria.includes('like button') ||
                                    txt === 'suka' || txt === 'like'
                                )) {
                                    el.scrollIntoView({block:'center'});
                                    el.click();
                                    return 'CLICKED_LIKE';
                                }
                            }
                            window.scrollBy(0, 220);
                            return 'RETRY';
                        })();
                    """.trimIndent())

                    if (res == "CLICKED_LIKE" || res == "ALREADY_LIKED") {
                        clicked = true
                        break
                    }
                    delay(1500)
                }

                if (clicked) {
                    delay(Random.nextLong(2200, 3500))
                    "OK"
                } else {
                    "NO_LIKE_BTN"
                }
            }

            if (liked == "OK") {
                return dumpCookies()
            }
            lastError = if (liked == "SESSION_ERR") "Sesi akun kedaluwarsa saat Like" else "Tombol Like tidak ditemukan pada $candidateUrl"
        }

        throw IllegalStateException(lastError)
    }

    suspend fun commentReelsSmart(
        account: AccountRecord,
        targetUrl: String,
        manualComment: String?,
        categoryMode: String,
        usedComments: Set<String>,
        watchSeconds: Int
    ): CommentResult {
        var workingAccount = account
        if (!hasAuthCookie(workingAccount.cookies)) {
            val (_, freshCookies) = loginFacebook(workingAccount)
            workingAccount = workingAccount.copy(cookies = freshCookies)
        }

        val candidates = buildCandidateUrls(targetUrl, preferMbasic = true)
        var lastError = "Kotak komentar Reels tidak ditemukan"

        for ((index, candidateUrl) in candidates.withIndex()) {
            val useMobileVp = candidateUrl.contains("mbasic.facebook.com") || candidateUrl.contains("m.facebook.com")
            val attemptResult = withIsolatedWebViewNative(workingAccount, useMobileViewport = useMobileVp) { load, eval, pressNativeEnter ->
                load(candidateUrl)
                if (index == 0) {
                    playReelsRetention(eval, watchSeconds.coerceIn(10, 20))
                }
                val (category, finalComment) = if (!manualComment.isNullOrBlank()) {
                    Pair("MANUAL", manualComment)
                } else {
                    val caption = extractReelsCaption(eval)
                    smartComments.generateUniqueComment(caption, categoryMode, usedComments)
                }

                val err = tryPostCommentOnCurrentPage(eval, pressNativeEnter, finalComment)
                if (err == null) {
                    Pair<CommentResult?, String?>(CommentResult(dumpCookies(), category, finalComment), null)
                } else {
                    Pair<CommentResult?, String?>(null, err)
                }
            }

            if (attemptResult.first != null) {
                return attemptResult.first!!
            }
            lastError = attemptResult.second ?: lastError
        }

        throw IllegalStateException(lastError)
    }
}
