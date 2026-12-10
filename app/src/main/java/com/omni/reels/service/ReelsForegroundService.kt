package com.omni.reels.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.omni.reels.MainActivity
import com.omni.reels.R
import com.omni.reels.data.DbHelper
import com.omni.reels.engine.ReelsAutomationEngine
import com.omni.reels.engine.SmartCommentEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ReelsForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: DbHelper
    private lateinit var engine: ReelsAutomationEngine
    private lateinit var smartComments: SmartCommentEngine
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val CHANNEL_ID = "omni_reels_channel"
        const val NOTIF_ID = 2001
        @Volatile var isRunning = false

        fun start(context: Context): Boolean {
            return try {
                val intent = Intent(context.applicationContext, ReelsForegroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
                true
            } catch (e: Exception) {
                DbHelper.getInstance(context).log("WARN", "Gagal startForegroundService otomatis: ${e.message}")
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.applicationContext.stopService(Intent(context.applicationContext, ReelsForegroundService::class.java))
            } catch (_: Exception) {}
        }
    }

    override fun onCreate() {
        super.onCreate()
        db = DbHelper.getInstance(this)
        engine = ReelsAutomationEngine(this)
        smartComments = SmartCommentEngine(this)
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OmniReels::WorkerLock").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("Reels Booster v6.0 Auto-Pilot aktif")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            db.log("ERROR", "Gagal masuk mode Foreground: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            isRunning = true
            db.recoverStaleJobs()
            db.log("INFO", "Auto-Pilot v6.0 aktif: jadwal berjalan otomatis tiap interval tanpa perlu dipencet.")
            startWorkerLoop()
        }
        return START_STICKY
    }

    private fun refreshWakeLock() {
        try {
            wakeLock?.let { wl ->
                if (!wl.isHeld) wl.acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private var lastRestState: String = "ACTIVE"

    private fun isAntiCheckpointEnabled(): Boolean {
        // Default aktif ("1") jika belum pernah dimatikan secara eksplisit
        return db.getDraft("antiCpEnabled") != "0"
    }

    private fun getTodayDateKey(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun ensureDailyCounterDate() {
        val today = getTodayDateKey()
        if (db.getDraft("antiCpDailyDate") != today) {
            db.saveDraft("antiCpDailyDate", today)
            db.saveDraft("antiCpCount_REELS_VIEW", "0")
            db.saveDraft("antiCpCount_REELS_LIKE", "0")
            db.saveDraft("antiCpCount_REELS_COMMENT", "0")
        }
    }

    private fun getDailyCount(jobType: String): Int {
        ensureDailyCounterDate()
        return db.getDraft("antiCpCount_$jobType").toIntOrNull() ?: 0
    }

    private fun incrementDailyCount(jobType: String) {
        ensureDailyCounterDate()
        val next = getDailyCount(jobType) + 1
        db.saveDraft("antiCpCount_$jobType", next.toString())
    }

    private fun getDailyLimit(jobType: String): Int {
        return when (jobType) {
            "REELS_COMMENT" -> db.getDraft("antiCpMaxComment").toIntOrNull()?.coerceIn(1, 300) ?: 15
            "REELS_LIKE" -> db.getDraft("antiCpMaxLike").toIntOrNull()?.coerceIn(1, 500) ?: 35
            "REELS_VIEW" -> db.getDraft("antiCpMaxView").toIntOrNull()?.coerceIn(1, 1000) ?: 60
            else -> 999
        }
    }

    private fun isCheckpointError(message: String): Boolean {
        val lower = message.lowercase()
        val triggers = listOf(
            "checkpoint_guard", "checkpoint", "verifikasi", "verify", "identitas", "identity",
            "sesi kedaluwarsa", "session expired", "sesi telah tamat", "logged out", "login kembali",
            "akun anda dikunci", "akaun anda dikunci", "account locked", "account suspended", "account disabled",
            "temporarily blocked", "dibatasi sementara", "disekat sementara", "temporarily restricted",
            "account restricted", "action blocked", "kami membatasi", "kami menyekat",
            "aktivitas mencurigakan", "aktiviti mencurigakan", "suspicious activity", "unusual activity",
            "captcha", "coba lagi nanti", "cuba lagi nanti", "try again later", "rate limit", "too many requests"
        )
        return triggers.any { lower.contains(it) }
    }

    private fun triggerCheckpointCircuitBreaker(reason: String) {
        val baseLockHours = db.getDraft("antiCpLockHours").toIntOrNull()?.coerceIn(1, 48) ?: 6
        val strikeCount = (db.getDraft("antiCpStrikeCount").toIntOrNull() ?: 0) + 1
        db.saveDraft("antiCpStrikeCount", strikeCount.toString())
        // Eskalasi waktu pendinginan otomatis agar akun tidak terus menerus menekan endpoint saat terkena pembatasan
        val effectiveHours = (baseLockHours * strikeCount).coerceIn(1, 72)
        val until = System.currentTimeMillis() + (effectiveHours * 3_600_000L)
        db.saveDraft("antiCpLockUntil", until.toString())
        db.saveDraft("antiCpLastReason", reason.take(140))
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(until))
        db.log("WARN", "PROTEKSI ANTI-CHECKPOINT (Strike #$strikeCount): Otomasi dikunci otomatis $effectiveHours jam hingga $fmt. Pemicu: ${reason.take(100)}")
        updateNotificationText("Anti-Checkpoint aktif hingga $fmt")
    }

    private fun getCheckpointLockReason(): String? {
        if (!isAntiCheckpointEnabled()) return null
        val lockUntil = db.getDraft("antiCpLockUntil").toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        if (lockUntil > now) {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lockUntil))
            return "Circuit Breaker Anti-Checkpoint hingga $fmt"
        }
        return null
    }

    private fun updateNotificationText(content: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(content))
        } catch (_: Exception) {}
    }

    private fun isWithinQuietHours(startHour: Int, endHour: Int): Boolean {
        if (startHour == endHour) return false
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return if (startHour < endHour) {
            hour in startHour until endHour
        } else {
            // Rentang melewati tengah malam, misal 23:00 -> 06:00
            hour >= startHour || hour < endHour
        }
    }

    private fun getActiveRestReason(): String? {
        val cpLock = getCheckpointLockReason()
        if (cpLock != null) return cpLock

        val enabled = db.getDraft("restEnabled") == "1"
        if (!enabled) return null

        val startHour = db.getDraft("restStartHour").toIntOrNull()?.coerceIn(0, 23) ?: 23
        val endHour = db.getDraft("restEndHour").toIntOrNull()?.coerceIn(0, 23) ?: 6
        if (isWithinQuietHours(startHour, endHour)) {
            val s = "%02d:00".format(startHour)
            val e = "%02d:00".format(endHour)
            return "Jam Istirahat Otomatis ($s–$e)"
        }

        val cooldownUntil = db.getDraft("restCooldownUntil").toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        if (cooldownUntil > now) {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(cooldownUntil))
            return "Jeda Cooldown hingga $fmt"
        }
        return null
    }

    private fun recordCompletedActionForRest() {
        if (db.getDraft("restEnabled") != "1") return
        val maxActions = db.getDraft("restMaxActions").toIntOrNull()?.coerceIn(0, 500) ?: 0
        val breakMinutes = db.getDraft("restBreakMinutes").toIntOrNull()?.coerceIn(5, 360) ?: 30
        if (maxActions <= 0) return

        val nextCount = (db.getDraft("restActionCounter").toIntOrNull() ?: 0) + 1
        if (nextCount >= maxActions) {
            val until = System.currentTimeMillis() + (breakMinutes * 60_000L)
            db.saveDraft("restActionCounter", "0")
            db.saveDraft("restCooldownUntil", until.toString())
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(until))
            db.log("INFO", "Target $maxActions aksi tercapai. Masuk jeda istirahat $breakMinutes menit hingga pukul $fmt.")
        } else {
            db.saveDraft("restActionCounter", nextCount.toString())
        }
    }

    private fun pickNextNativeFacebookPackage(): String? {
        val installed = FacebookAppBridgeService.detectInstalledFacebookPackages(this)
        if (installed.isEmpty()) return null
        val rotateEnabled = db.getDraft("rotateFbLite") == "1"
        if (!rotateEnabled || installed.size < 2) {
            return installed.first()
        }
        val cursor = (db.getDraft("fbRotateCursor").toIntOrNull() ?: 0).coerceAtLeast(0)
        val chosen = installed[cursor % installed.size]
        db.saveDraft("fbRotateCursor", ((cursor + 1) % installed.size).toString())
        return chosen
    }

    private fun triggerDueAutoRules() {
        val now = System.currentTimeMillis()
        val due = db.dueAutoRules(now)
        for (rule in due) {
            try {
                val arr = JSONArray(rule.urlsJson)
                val urls = (0 until arr.length()).map { arr.getString(it) }
                if (urls.isEmpty()) {
                    db.advanceAutoRule(rule, 0, now)
                    continue
                }
                val idx = rule.urlCursor % urls.size
                val currentUrl = urls[idx]
                when (rule.mode) {
                    "VIEW_ONLY" -> {
                        db.scheduleJobsForUrl("REELS_VIEW", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now)
                    }
                    "LIKE_ONLY" -> {
                        db.scheduleJobsForUrl("REELS_LIKE", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now)
                    }
                    "COMMENT_ONLY" -> {
                        db.scheduleJobsForUrl("REELS_COMMENT", currentUrl, rule.intervalMinutes, rule.targetCount, rule.commentsText, rule.watchSeconds, rule.categoryMode, now)
                    }
                    "VIEW_LIKE" -> {
                        db.scheduleJobsForUrl("REELS_VIEW", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now)
                        db.scheduleJobsForUrl("REELS_LIKE", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now + 10_000L)
                    }
                    else -> {
                        db.scheduleJobsForUrl("REELS_VIEW", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now)
                        db.scheduleJobsForUrl("REELS_LIKE", currentUrl, rule.intervalMinutes, rule.targetCount, "", rule.watchSeconds, rule.categoryMode, now + 10_000L)
                        db.scheduleJobsForUrl("REELS_COMMENT", currentUrl, rule.intervalMinutes, rule.targetCount, rule.commentsText, rule.watchSeconds, rule.categoryMode, now + 20_000L)
                    }
                }
                db.advanceAutoRule(rule, urls.size, now)
                db.log("INFO", "Auto-Loop #${rule.id} otomatis menjadwalkan link #${idx + 1}/${urls.size} (${rule.mode}, interval ${rule.intervalMinutes}m).")
            } catch (e: Exception) {
                db.log("ERROR", "Gagal memicu Auto-Loop #${rule.id}: ${e.message}")
                db.advanceAutoRule(rule, 1, now)
            }
        }
    }

    private fun startWorkerLoop() {
        serviceScope.launch {
            while (isActive) {
                try {
                    val restReason = getActiveRestReason()
                    if (restReason != null) {
                        if (lastRestState != restReason) {
                            lastRestState = restReason
                            db.log("INFO", "Mode Istirahat aktif: $restReason. Aksi ditunda sementara.")
                            updateNotificationText("Istirahat: $restReason")
                        }
                        delay(15_000)
                        continue
                    } else if (lastRestState != "ACTIVE") {
                        lastRestState = "ACTIVE"
                        db.log("INFO", "Jam istirahat selesai. Auto-Pilot v6.0 kembali berjalan normal.")
                        updateNotificationText("Reels Booster v6.0 Auto-Pilot aktif")
                    }

                    triggerDueAutoRules()
                    val job = db.claimNextJob()
                    if (job == null) {
                        delay(3000)
                        continue
                    }
                    refreshWakeLock()
                    val account = db.getAccount(job.accountId)
                        ?: throw IllegalStateException("Akun #${job.accountId} tidak ditemukan")
                    val payload = JSONObject(job.payloadJson)

                    val useNativeFbApp = db.getDraft("useNativeFbApp") == "1"
                    if (isAntiCheckpointEnabled() && (job.type == "REELS_COMMENT" || job.type == "REELS_LIKE" || job.type == "REELS_VIEW")) {
                        val usedToday = getDailyCount(job.type)
                        val capToday = getDailyLimit(job.type)
                        if (usedToday >= capToday) {
                            db.completeJob(job.id)
                            db.log("INFO", "Anti-Checkpoint: Batas harian ${job.type} ($usedToday/$capToday) tercapai, aksi dilewati hingga besok.")
                            delay(3000)
                            continue
                        }
                    }

                    try {
                        when (job.type) {
                            "LOGIN_FACEBOOK" -> {
                                if (useNativeFbApp && account.email == "aplikasi-facebook-hp@native") {
                                    db.completeJob(job.id)
                                } else {
                                    val (status, cookies) = engine.loginFacebook(account)
                                    db.saveAccountSession(account.id, status, cookies)
                                    db.completeJob(job.id)
                                    db.log("INFO", "Login FB sukses: ${account.email}")
                                }
                            }
                            "REELS_COMMENT" -> {
                                val targetUrl = payload.getString("targetUrl")
                                val manualText = payload.optString("commentText", "")
                                val catMode = payload.optString("categoryMode", "AUTO")
                                val used = db.getUsedCommentsForUrl(targetUrl)
                                val watchSec = payload.optInt("watchSeconds", 15)

                                if (useNativeFbApp) {
                                    val bridge = FacebookAppBridgeService.instance
                                        ?: throw IllegalStateException("Mode Aplikasi FB aktif, tetapi izin Aksesibilitas belum dinyalakan")
                                    val targetPkg = pickNextNativeFacebookPackage()
                                        ?: throw IllegalStateException("Aplikasi Facebook belum terpasang di HP/Redfinger")
                                    val appLabel = FacebookAppBridgeService.appShortName(targetPkg)
                                    val (cat, finalComment) = if (manualText.isNotBlank()) {
                                        Pair("MANUAL", manualText)
                                    } else {
                                        smartComments.generateUniqueComment("", catMode, used)
                                    }
                                    bridge.performNativeComment(this@ReelsForegroundService, targetUrl, finalComment, watchSec, targetPkg)
                                    db.recordUsedComment(targetUrl, finalComment)
                                    db.completeJob(job.id)
                                    db.log("INFO", "[$appLabel][$cat] Komentar terkirim: $finalComment")
                                } else {
                                    val res = engine.commentReelsSmart(
                                        account = account,
                                        targetUrl = targetUrl,
                                        manualComment = manualText.ifBlank { null },
                                        categoryMode = catMode,
                                        usedComments = used,
                                        watchSeconds = watchSec
                                    )
                                    db.recordUsedComment(targetUrl, res.sentComment)
                                    db.saveAccountSession(account.id, "ACTIVE", res.cookies)
                                    db.completeJob(job.id)
                                    db.log("INFO", "[${res.detectedCategory}] ${account.email}: ${res.sentComment}")
                                }
                            }
                            "REELS_VIEW" -> {
                                val targetUrl = payload.getString("targetUrl")
                                val watchSec = payload.optInt("watchSeconds", 25)
                                if (useNativeFbApp) {
                                    val bridge = FacebookAppBridgeService.instance
                                        ?: throw IllegalStateException("Mode Aplikasi FB aktif, tetapi izin Aksesibilitas belum dinyalakan")
                                    val targetPkg = pickNextNativeFacebookPackage()
                                        ?: throw IllegalStateException("Aplikasi Facebook belum terpasang di HP/Redfinger")
                                    val appLabel = FacebookAppBridgeService.appShortName(targetPkg)
                                    bridge.performNativeView(this@ReelsForegroundService, targetUrl, watchSec, targetPkg)
                                    db.completeJob(job.id)
                                    db.log("INFO", "[$appLabel] Tonton Reels selesai (${watchSec}d)")
                                } else {
                                    val cookies = engine.viewReels(account, targetUrl, watchSec)
                                    db.saveAccountSession(account.id, "ACTIVE", cookies)
                                    db.completeJob(job.id)
                                    db.log("INFO", "Tonton Reels selesai oleh ${account.email}")
                                }
                            }
                            "REELS_LIKE" -> {
                                val targetUrl = payload.getString("targetUrl")
                                val watchSec = payload.optInt("watchSeconds", 15)
                                if (useNativeFbApp) {
                                    val bridge = FacebookAppBridgeService.instance
                                        ?: throw IllegalStateException("Mode Aplikasi FB aktif, tetapi izin Aksesibilitas belum dinyalakan")
                                    val targetPkg = pickNextNativeFacebookPackage()
                                        ?: throw IllegalStateException("Aplikasi Facebook belum terpasang di HP/Redfinger")
                                    val appLabel = FacebookAppBridgeService.appShortName(targetPkg)
                                    bridge.performNativeLike(this@ReelsForegroundService, targetUrl, watchSec, targetPkg)
                                    db.completeJob(job.id)
                                    db.log("INFO", "[$appLabel] Like Reels berhasil")
                                } else {
                                    val cookies = engine.likeReels(account, targetUrl, watchSec)
                                    db.saveAccountSession(account.id, "ACTIVE", cookies)
                                    db.completeJob(job.id)
                                    db.log("INFO", "Like Reels berhasil oleh ${account.email}")
                                }
                            }
                            else -> db.failOrRetryJob(job, "Tipe job tidak dikenal: ${job.type}")
                        }
                        if (job.type == "REELS_COMMENT" || job.type == "REELS_VIEW" || job.type == "REELS_LIKE") {
                            incrementDailyCount(job.type)
                            recordCompletedActionForRest()
                            if (isAntiCheckpointEnabled()) {
                                val minJ = db.getDraft("antiCpMinJitterSec").toIntOrNull()?.coerceIn(5, 300) ?: 35
                                val maxJ = db.getDraft("antiCpMaxJitterSec").toIntOrNull()?.coerceIn(minJ, 600) ?: 95
                                val jitterSec = if (maxJ > minJ) Random.nextInt(minJ, maxJ + 1) else minJ
                                db.log("INFO", "Anti-Checkpoint: Jeda acak alami ${jitterSec}d sebelum aksi berikutnya.")
                                delay(jitterSec * 1000L)
                            }
                        }
                    } catch (jobErr: Exception) {
                        val errMsg = jobErr.message ?: jobErr.toString()
                        if (isAntiCheckpointEnabled() && isCheckpointError(errMsg)) {
                            db.completeJob(job.id)
                            triggerCheckpointCircuitBreaker(errMsg)
                        } else {
                            db.failOrRetryJob(job, errMsg)
                        }
                    }
                } catch (e: Exception) {
                    db.log("ERROR", "Worker error: ${e.message ?: e.toString()}")
                    delay(4000)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Omni Reels Background Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_reels)
            .setContentTitle("Omni Reels Booster v6.0")
            .setContentText(content)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        db.log("INFO", "Layanan latar belakang dihentikan.")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
