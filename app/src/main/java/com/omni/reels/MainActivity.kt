package com.omni.reels

import android.Manifest
import android.content.Intent
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.omni.reels.data.DbHelper
import com.omni.reels.service.FacebookAppBridgeService
import com.omni.reels.service.ReelsForegroundService
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var db: DbHelper
    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private var manualLoginOverlay: LinearLayout? = null
    private var manualWebView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = DbHelper.getInstance(this)
        requestNotificationPermissionIfNeeded()

        rootContainer = FrameLayout(this)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeBridge(), "ReelsNative")
            loadUrl("file:///android_asset/dashboard.html")
        }
        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootContainer)
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val urlRegex = Regex("https?://[^\s]+", RegexOption.IGNORE_CASE)
        val foundUrls = urlRegex.findAll(sharedText).map { it.value.trim() }.toList()
        if (foundUrls.isEmpty()) return

        val existing = db.getDraft("reelsUrls")
        val merged = (db.parseUrls(existing) + foundUrls).distinct().joinToString("\n")
        db.saveDraft("reelsUrls", merged)
        db.log("INFO", "Sinkronisasi Share dari Aplikasi Facebook: ${foundUrls.first()}")
        Toast.makeText(this, "Link Reels tersinkronisasi dari Aplikasi Facebook!", Toast.LENGTH_LONG).show()
        try {
            webView.post { webView.reload() }
        } catch (_: Exception) {}
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (manualLoginOverlay != null) {
            if (manualWebView?.canGoBack() == true) {
                manualWebView?.goBack()
            } else {
                closeManualLoginOverlay()
            }
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        closeManualLoginOverlay()
        try {
            webView.removeJavascriptInterface("ReelsNative")
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showManualLoginOverlay(accountId: Long) {
        val acc = db.getAccount(accountId) ?: run {
            Toast.makeText(this, "Akun tidak ditemukan", Toast.LENGTH_SHORT).show()
            return
        }
        closeManualLoginOverlay()

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.removeAllCookies {
            if (acc.cookies.isNotBlank()) {
                acc.cookies.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                    cm.setCookie("https://www.facebook.com/", pair)
                    cm.setCookie("https://m.facebook.com/", pair)
                }
            }
            cm.flush()

            val overlay = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#0f172a"))
            }

            val topBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#020617"))
                setPadding(20, 16, 20, 16)
            }

            val titleTv = TextView(this).apply {
                text = "Login: ${acc.email}"
                setTextColor(Color.WHITE)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val btnSave = Button(this).apply {
                text = "Simpan Sesi"
                setBackgroundColor(Color.parseColor("#22c55e"))
                setTextColor(Color.parseColor("#052e16"))
                setOnClickListener {
                    cm.flush()
                    val cookies = cm.getCookie("https://www.facebook.com/")
                        ?: cm.getCookie("https://m.facebook.com/")
                        ?: ""
                    if (cookies.contains("c_user=") && cookies.contains("xs=")) {
                        db.saveAccountSession(acc.id, "ACTIVE", cookies)
                        db.log("INFO", "Login manual berhasil & sesi disimpan untuk ${acc.email}")
                        Toast.makeText(this@MainActivity, "Sesi berhasil disimpan!", Toast.LENGTH_SHORT).show()
                        closeManualLoginOverlay()
                    } else {
                        Toast.makeText(this@MainActivity, "Belum masuk Facebook — selesaikan login & 2FA dulu", Toast.LENGTH_LONG).show()
                    }
                }
            }

            val btnClose = Button(this).apply {
                text = "Tutup"
                setBackgroundColor(Color.parseColor("#ef4444"))
                setTextColor(Color.WHITE)
                setOnClickListener { closeManualLoginOverlay() }
            }

            topBar.addView(titleTv)
            topBar.addView(btnSave)
            topBar.addView(btnClose)

            val loginWv = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; SM-A536E) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.104 Mobile Safari/537.36"
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val scheme = request?.url?.scheme?.lowercase() ?: ""
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        cm.flush()
                        val ck = cm.getCookie("https://www.facebook.com/") ?: cm.getCookie("https://m.facebook.com/") ?: ""
                        if (ck.contains("c_user=") && ck.contains("xs=")) {
                            titleTv.text = "✓ Sesi Terdeteksi! Klik Simpan Sesi"
                            titleTv.setTextColor(Color.parseColor("#4ade80"))
                        }
                    }
                }
                loadUrl("https://m.facebook.com/login/")
            }

            overlay.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            overlay.addView(loginWv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

            manualLoginOverlay = overlay
            manualWebView = loginWv
            rootContainer.addView(
                overlay,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
    }

    private fun closeManualLoginOverlay() {
        manualWebView?.let { wv ->
            try {
                wv.stopLoading()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {}
        }
        manualLoginOverlay?.let { ov ->
            try {
                rootContainer.removeView(ov)
            } catch (_: Exception) {}
        }
        manualWebView = null
        manualLoginOverlay = null
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private inline fun safeJson(block: () -> JSONObject): String {
        return try {
            block().toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.toString()).toString()
        }
    }

    inner class NativeBridge {
        @JavascriptInterface
        fun startService(): String = safeJson {
            val started = ReelsForegroundService.start(applicationContext)
            JSONObject().put("ok", started).put("error", if (started) "" else "Izin background service ditolak sistem")
        }

        @JavascriptInterface
        fun stopService(): String = safeJson {
            ReelsForegroundService.stop(applicationContext)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun isServiceRunning(): Boolean = ReelsForegroundService.isRunning

        @JavascriptInterface
        fun saveDraft(key: String, value: String) {
            db.saveDraft(key, value)
        }

        @JavascriptInterface
        fun getAllDrafts(): String = db.getAllDraftsJson()

        @JavascriptInterface
        fun importFacebookSeparate(email: String, password: String, totpSecret: String): String = safeJson {
            val added = db.importFacebookAccountSeparate(email, password, totpSecret)
            JSONObject().put("ok", added > 0).put("added", added)
                .put("error", if (added == 0) "Email dan password wajib diisi" else "")
        }

        @JavascriptInterface
        fun openManualLogin(accountId: Long): String = safeJson {
            runOnUiThread { showManualLoginOverlay(accountId) }
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun importFacebook(rawText: String): String = safeJson {
            val added = db.importFacebookAccounts(rawText)
            JSONObject().put("ok", added > 0).put("added", added)
                .put("error", if (added == 0) "Tidak ada akun valid baru (gunakan format email|password|2fa)" else "")
        }

        @JavascriptInterface
        fun createAutoRule(
            mode: String,
            rawUrlsText: String,
            intervalMinutes: Int,
            targetCount: Int,
            watchSeconds: Int,
            categoryMode: String,
            commentsText: String
        ): String = safeJson {
            ReelsForegroundService.start(applicationContext)
            val ruleId = db.createAutoRule(mode, rawUrlsText, intervalMinutes, targetCount, watchSeconds, categoryMode, commentsText)
            JSONObject().put("ok", ruleId > 0).put("ruleId", ruleId)
        }

        @JavascriptInterface
        fun toggleAutoRule(ruleId: Long, enabled: Boolean): String = safeJson {
            db.toggleAutoRule(ruleId, enabled)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun deleteAutoRule(ruleId: Long): String = safeJson {
            db.deleteAutoRule(ruleId)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun scheduleMultiUrlCampaign(
            mode: String,
            rawUrlsText: String,
            spreadMinutes: Int,
            targetCount: Int,
            commentsText: String,
            watchSeconds: Int,
            categoryMode: String,
            startAtMs: Long
        ): String = safeJson {
            ReelsForegroundService.start(applicationContext)
            val scheduled = db.scheduleMultiUrlCampaign(mode, rawUrlsText, spreadMinutes, targetCount, commentsText, watchSeconds, categoryMode, startAtMs)
            JSONObject().put("ok", scheduled > 0).put("scheduled", scheduled)
                .put("error", if (scheduled == 0) "Belum ada akun Facebook yang diimpor" else "")
        }

        @JavascriptInterface
        fun updateJobSchedule(jobId: Long, newScheduledAt: Long): String = safeJson {
            val ok = db.updateJobSchedule(jobId, newScheduledAt)
            JSONObject().put("ok", ok).put("error", if (ok) "" else "Job sudah berjalan atau selesai")
        }

        @JavascriptInterface
        fun deleteJob(jobId: Long): String = safeJson {
            val ok = db.deleteJob(jobId)
            JSONObject().put("ok", ok).put("error", if (ok) "" else "Job sedang berjalan dan tidak bisa dihapus")
        }

        @JavascriptInterface
        fun getFacebookAppSyncStatus(): String = safeJson {
            val installedPkgs = FacebookAppBridgeService.detectInstalledFacebookPackages(applicationContext)
            val pkg = installedPkgs.firstOrNull()
            val accOn = FacebookAppBridgeService.isConnected()
            val useNative = db.getDraft("useNativeFbApp") == "1"
            val rotateFbLite = db.getDraft("rotateFbLite") == "1"
            val labels = installedPkgs.joinToString(" + ") { FacebookAppBridgeService.appShortName(it) }
            val cursor = (db.getDraft("fbRotateCursor").toIntOrNull() ?: 0).coerceAtLeast(0)
            val nextApp = if (installedPkgs.isEmpty()) "-"
            else if (!rotateFbLite || installedPkgs.size < 2) FacebookAppBridgeService.appShortName(installedPkgs.first())
            else FacebookAppBridgeService.appShortName(installedPkgs[cursor % installedPkgs.size])
            JSONObject()
                .put("ok", true)
                .put("installed", pkg != null)
                .put("packageName", labels.ifEmpty { "" })
                .put("installedCount", installedPkgs.size)
                .put("hasBothApps", installedPkgs.size >= 2)
                .put("accessibilityEnabled", accOn)
                .put("useNativeMode", useNative)
                .put("rotateFbLite", rotateFbLite)
                .put("nextRotateApp", nextApp)
        }

        @JavascriptInterface
        fun setRotateFbLite(enabled: Boolean): String = safeJson {
            db.saveDraft("rotateFbLite", if (enabled) "1" else "0")
            if (enabled) {
                db.log("INFO", "Rotasi otomatis 2 akun (Facebook <-> FB Lite) diaktifkan.")
            } else {
                db.log("INFO", "Rotasi otomatis Facebook <-> FB Lite dimatikan.")
            }
            JSONObject().put("ok", true).put("rotateFbLite", enabled)
        }

        @JavascriptInterface
        fun setUseNativeFbMode(enabled: Boolean): String = safeJson {
            db.saveDraft("useNativeFbApp", if (enabled) "1" else "0")
            if (enabled) {
                db.ensureNativeAppAccount()
                db.log("INFO", "Mode Sinkronisasi Aplikasi Facebook HP diaktifkan.")
            } else {
                db.log("INFO", "Mode Sinkronisasi Aplikasi Facebook HP dimatikan (kembali ke WebView).")
            }
            JSONObject().put("ok", true).put("useNativeMode", enabled)
        }

        @JavascriptInterface
        fun openAccessibilitySettings(): String = safeJson {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Buka Pengaturan > Aksesibilitas secara manual", Toast.LENGTH_LONG).show()
                }
            }
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun openUrlInFacebookApp(rawUrlsText: String): String = safeJson {
            val urls = db.parseUrls(rawUrlsText)
            val target = urls.firstOrNull()
            if (target == null) {
                JSONObject().put("ok", false).put("error", "Masukkan minimal 1 link Reels terlebih dahulu")
            } else {
                val opened = FacebookAppBridgeService.openReelInFacebookApp(applicationContext, target)
                JSONObject().put("ok", opened).put("error", if (opened) "" else "Aplikasi Facebook tidak terpasang di HP/Redfinger")
            }
        }

        @JavascriptInterface
        fun getRestSchedule(): String = safeJson {
            val enabled = db.getDraft("restEnabled") == "1"
            val startHour = db.getDraft("restStartHour").toIntOrNull()?.coerceIn(0, 23) ?: 23
            val endHour = db.getDraft("restEndHour").toIntOrNull()?.coerceIn(0, 23) ?: 6
            val maxActions = db.getDraft("restMaxActions").toIntOrNull()?.coerceIn(0, 500) ?: 10
            val breakMinutes = db.getDraft("restBreakMinutes").toIntOrNull()?.coerceIn(5, 360) ?: 30
            val actionCounter = db.getDraft("restActionCounter").toIntOrNull() ?: 0
            val cooldownUntil = db.getDraft("restCooldownUntil").toLongOrNull() ?: 0L
            val now = System.currentTimeMillis()
            val curHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

            val inQuiet = enabled && startHour != endHour && if (startHour < endHour) {
                curHour in startHour until endHour
            } else {
                curHour >= startHour || curHour < endHour
            }
            val inCooldown = enabled && cooldownUntil > now
            val cooldownLabel = if (inCooldown) {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(cooldownUntil))
            } else ""

            JSONObject()
                .put("ok", true)
                .put("enabled", enabled)
                .put("startHour", startHour)
                .put("endHour", endHour)
                .put("maxActions", maxActions)
                .put("breakMinutes", breakMinutes)
                .put("actionCounter", actionCounter)
                .put("inQuietHours", inQuiet)
                .put("inCooldown", inCooldown)
                .put("cooldownUntilLabel", cooldownLabel)
        }

        @JavascriptInterface
        fun saveRestSchedule(
            enabled: Boolean,
            startHour: Int,
            endHour: Int,
            maxActions: Int,
            breakMinutes: Int
        ): String = safeJson {
            val sH = startHour.coerceIn(0, 23)
            val eH = endHour.coerceIn(0, 23)
            val mA = maxActions.coerceIn(0, 500)
            val bM = breakMinutes.coerceIn(5, 360)
            db.saveDraft("restEnabled", if (enabled) "1" else "0")
            db.saveDraft("restStartHour", sH.toString())
            db.saveDraft("restEndHour", eH.toString())
            db.saveDraft("restMaxActions", mA.toString())
            db.saveDraft("restBreakMinutes", bM.toString())
            if (!enabled) {
                db.saveDraft("restCooldownUntil", "0")
                db.saveDraft("restActionCounter", "0")
                db.log("INFO", "Jam Istirahat Otomatis dimatikan.")
            } else {
                val breakDesc = if (mA > 0) ", jeda ${bM}m tiap $mA aksi" else ""
                db.log("INFO", "Jam Istirahat Otomatis disimpan: %02d:00–%02d:00%s.".format(sH, eH, breakDesc))
            }
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun clearCooldownRest(): String = safeJson {
            db.saveDraft("restCooldownUntil", "0")
            db.saveDraft("restActionCounter", "0")
            db.log("INFO", "Jeda cooldown istirahat diakhiri secara manual.")
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun getAntiCheckpointStatus(): String = safeJson {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            if (db.getDraft("antiCpDailyDate") != today) {
                db.saveDraft("antiCpDailyDate", today)
                db.saveDraft("antiCpCount_REELS_VIEW", "0")
                db.saveDraft("antiCpCount_REELS_LIKE", "0")
                db.saveDraft("antiCpCount_REELS_COMMENT", "0")
            }
            val enabled = db.getDraft("antiCpEnabled") != "0"
            val maxView = db.getDraft("antiCpMaxView").toIntOrNull()?.coerceIn(1, 1000) ?: 60
            val maxLike = db.getDraft("antiCpMaxLike").toIntOrNull()?.coerceIn(1, 500) ?: 35
            val maxComment = db.getDraft("antiCpMaxComment").toIntOrNull()?.coerceIn(1, 300) ?: 15
            val minJitter = db.getDraft("antiCpMinJitterSec").toIntOrNull()?.coerceIn(5, 300) ?: 35
            val maxJitter = db.getDraft("antiCpMaxJitterSec").toIntOrNull()?.coerceIn(minJitter, 600) ?: 95
            val lockHours = db.getDraft("antiCpLockHours").toIntOrNull()?.coerceIn(1, 48) ?: 6
            val usedView = db.getDraft("antiCpCount_REELS_VIEW").toIntOrNull() ?: 0
            val usedLike = db.getDraft("antiCpCount_REELS_LIKE").toIntOrNull() ?: 0
            val usedComment = db.getDraft("antiCpCount_REELS_COMMENT").toIntOrNull() ?: 0
            val lockUntil = db.getDraft("antiCpLockUntil").toLongOrNull() ?: 0L
            val strikeCount = (db.getDraft("antiCpStrikeCount").toIntOrNull() ?: 0).coerceAtLeast(0)
            val now = System.currentTimeMillis()
            val isLocked = enabled && lockUntil > now
            val lockLabel = if (isLocked) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lockUntil)) else ""
            val lastReason = db.getDraft("antiCpLastReason")

            JSONObject()
                .put("ok", true)
                .put("enabled", enabled)
                .put("maxView", maxView)
                .put("maxLike", maxLike)
                .put("maxComment", maxComment)
                .put("minJitterSec", minJitter)
                .put("maxJitterSec", maxJitter)
                .put("lockHours", lockHours)
                .put("usedView", usedView)
                .put("usedLike", usedLike)
                .put("usedComment", usedComment)
                .put("isLocked", isLocked)
                .put("lockUntilLabel", lockLabel)
                .put("strikeCount", strikeCount)
                .put("lastReason", lastReason)
        }

        @JavascriptInterface
        fun saveAntiCheckpointConfig(
            enabled: Boolean,
            maxComment: Int,
            maxLike: Int,
            maxView: Int,
            minJitterSec: Int,
            maxJitterSec: Int,
            lockHours: Int
        ): String = safeJson {
            val mC = maxComment.coerceIn(1, 300)
            val mL = maxLike.coerceIn(1, 500)
            val mV = maxView.coerceIn(1, 1000)
            val minJ = minJitterSec.coerceIn(5, 300)
            val maxJ = maxJitterSec.coerceIn(minJ, 600)
            val lH = lockHours.coerceIn(1, 48)

            db.saveDraft("antiCpEnabled", if (enabled) "1" else "0")
            db.saveDraft("antiCpMaxComment", mC.toString())
            db.saveDraft("antiCpMaxLike", mL.toString())
            db.saveDraft("antiCpMaxView", mV.toString())
            db.saveDraft("antiCpMinJitterSec", minJ.toString())
            db.saveDraft("antiCpMaxJitterSec", maxJ.toString())
            db.saveDraft("antiCpLockHours", lH.toString())
            if (!enabled) {
                db.saveDraft("antiCpLockUntil", "0")
                db.log("INFO", "Proteksi Anti-Checkpoint dimatikan.")
            } else {
                db.log("INFO", "Proteksi Anti-Checkpoint aktif: maks Komen=$mC, Like=$mL, View=$mV/hari | jeda acak ${minJ}-${maxJ}d | auto-kunci ${lH}j.")
            }
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun resetAntiCheckpointLock(): String = safeJson {
            db.saveDraft("antiCpLockUntil", "0")
            db.saveDraft("antiCpStrikeCount", "0")
            db.saveDraft("antiCpLastReason", "")
            db.log("INFO", "Kunci Circuit Breaker Anti-Checkpoint & strike counter direset secara manual.")
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun getSnapshot(): String = try {
            db.getDashboardSnapshotJson()
        } catch (_: Exception) {
            """{"accountCount":0,"accounts":[],"rules":[],"jobs":[],"logs":[]}"""
        }
    }
}
