package com.omni.reels.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.random.Random

data class AccountRecord(
    val id: Long,
    val email: String,
    val password: String,
    val userAgent: String,
    val cookies: String,
    val status: String,
    val totpSecret: String = ""
)

data class JobRecord(
    val id: Long,
    val accountId: Long,
    val type: String,
    val payloadJson: String,
    val scheduledAt: Long,
    val attempts: Int,
    val maxAttempts: Int
)

data class AutoRuleRecord(
    val id: Long,
    val mode: String,
    val urlsJson: String,
    val intervalMinutes: Int,
    val targetCount: Int,
    val watchSeconds: Int,
    val categoryMode: String,
    val commentsText: String,
    val nextRunAt: Long,
    val urlCursor: Int,
    val enabled: Int
)

class DbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "omni_reels_mobile_v4.db", null, 2) {

    companion object {
        @Volatile
        private var INSTANCE: DbHelper? = null

        fun getInstance(context: Context): DbHelper {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: DbHelper(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS accounts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                email TEXT NOT NULL UNIQUE,
                password TEXT NOT NULL,
                user_agent TEXT NOT NULL,
                cookies TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'PENDING',
                last_error TEXT NOT NULL DEFAULT '',
                totp_secret TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS jobs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                idempotency_key TEXT NOT NULL UNIQUE,
                account_id INTEGER NOT NULL,
                type TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                scheduled_at INTEGER NOT NULL,
                status TEXT NOT NULL DEFAULT 'PENDING',
                attempts INTEGER NOT NULL DEFAULT 0,
                max_attempts INTEGER NOT NULL DEFAULT 3,
                last_error TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL,
                FOREIGN KEY(account_id) REFERENCES accounts(id) ON DELETE CASCADE
            )
        """.trimIndent())

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_poll ON jobs(status, scheduled_at)")

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS used_comments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_url TEXT NOT NULL,
                comment_text TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                UNIQUE(target_url, comment_text)
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS auto_rules (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mode TEXT NOT NULL,
                urls_json TEXT NOT NULL,
                interval_minutes INTEGER NOT NULL,
                target_count INTEGER NOT NULL,
                watch_seconds INTEGER NOT NULL,
                category_mode TEXT NOT NULL,
                comments_text TEXT NOT NULL DEFAULT '',
                next_run_at INTEGER NOT NULL,
                url_cursor INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS ui_drafts (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                level TEXT NOT NULL,
                message TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE accounts ADD COLUMN totp_secret TEXT NOT NULL DEFAULT ''")
            } catch (_: Exception) {}
        }
    }

    private val desktopUserAgents = listOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    )

    private fun deterministicUa(email: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(email.toByteArray())
        val idx = (digest[0].toInt() and 0xFF) % desktopUserAgents.size
        return desktopUserAgents[idx]
    }

    fun log(level: String, message: String) {
        try {
            val cv = ContentValues().apply {
                put("level", level)
                put("message", message.take(800))
                put("created_at", System.currentTimeMillis())
            }
            writableDatabase.insert("audit_logs", null, cv)
        } catch (_: Exception) {}
    }

    fun saveDraft(key: String, value: String) {
        try {
            val cv = ContentValues().apply {
                put("key", key)
                put("value", value)
                put("updated_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("ui_drafts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {}
    }

    fun getDraft(key: String): String {
        return try {
            readableDatabase.rawQuery("SELECT value FROM ui_drafts WHERE key = ?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: "" else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun ensureNativeAppAccount(): Long {
        val existing = readableDatabase.rawQuery("SELECT id FROM accounts LIMIT 1", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        }
        if (existing != -1L) return existing
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("email", "aplikasi-facebook-hp@native")
            put("password", "NATIVE_APP_SESSION")
            put("user_agent", desktopUserAgents[0])
            put("cookies", "")
            put("status", "ACTIVE")
            put("totp_secret", "")
            put("created_at", now)
        }
        val id = writableDatabase.insertWithOnConflict("accounts", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id != -1L) {
            log("INFO", "Profil sinkronisasi Aplikasi Facebook HP dibuat otomatis.")
        }
        return id
    }

    fun getAllDraftsJson(): String {
        val obj = JSONObject()
        try {
            readableDatabase.rawQuery("SELECT key, value FROM ui_drafts", null).use { c ->
                while (c.moveToNext()) {
                    obj.put(c.getString(0), c.getString(1))
                }
            }
        } catch (_: Exception) {}
        return obj.toString()
    }

    fun getUsedCommentsForUrl(targetUrl: String): Set<String> {
        val set = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT comment_text FROM used_comments WHERE target_url = ?",
            arrayOf(targetUrl)
        ).use { c ->
            while (c.moveToNext()) set.add(c.getString(0))
        }
        return set
    }

    fun recordUsedComment(targetUrl: String, commentText: String) {
        val cv = ContentValues().apply {
            put("target_url", targetUrl)
            put("comment_text", commentText)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("used_comments", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun parseUrls(rawUrlsText: String): List<String> {
        return rawUrlsText
            .split(Regex("[\r\n,]+"))
            .map { it.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .distinct()
    }

    fun importFacebookAccountSeparate(
        emailInput: String,
        passwordInput: String,
        totpSecretInput: String = ""
    ): Int {
        val email = emailInput.trim()
        val pass = passwordInput
        val totp = totpSecretInput.trim().replace(" ", "").uppercase()
        if (email.isEmpty() || pass.isEmpty()) return 0

        val db = writableDatabase
        val now = System.currentTimeMillis()
        var added = 0

        db.beginTransaction()
        try {
            val accCv = ContentValues().apply {
                put("email", email)
                put("password", pass)
                put("user_agent", deterministicUa(email))
                put("totp_secret", totp)
                put("status", "PENDING")
                put("created_at", now)
            }
            val accId = db.insertWithOnConflict("accounts", null, accCv, SQLiteDatabase.CONFLICT_IGNORE)
            if (accId != -1L) {
                val jobCv = ContentValues().apply {
                    put("idempotency_key", "fb_login_$accId")
                    put("account_id", accId)
                    put("type", "LOGIN_FACEBOOK")
                    put("payload_json", "{}")
                    put("scheduled_at", now)
                    put("status", "PENDING")
                    put("updated_at", now)
                }
                db.insertWithOnConflict("jobs", null, jobCv, SQLiteDatabase.CONFLICT_IGNORE)
                added = 1
            } else {
                val upd = ContentValues().apply {
                    put("password", pass)
                    if (totp.isNotEmpty()) put("totp_secret", totp)
                    put("status", "PENDING")
                }
                db.update("accounts", upd, "email = ?", arrayOf(email))
                val existingId = db.rawQuery("SELECT id FROM accounts WHERE email = ?", arrayOf(email)).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else -1L
                }
                if (existingId != -1L) {
                    val jobCv = ContentValues().apply {
                        put("idempotency_key", "fb_login_${existingId}_${System.currentTimeMillis()}")
                        put("account_id", existingId)
                        put("type", "LOGIN_FACEBOOK")
                        put("payload_json", "{}")
                        put("scheduled_at", now)
                        put("status", "PENDING")
                        put("updated_at", now)
                    }
                    db.insertWithOnConflict("jobs", null, jobCv, SQLiteDatabase.CONFLICT_IGNORE)
                    added = 1
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0) {
            val tag2fa = if (totp.isNotEmpty()) " (dengan 2FA)" else ""
            log("INFO", "Akun $email$tag2fa disimpan & dijadwalkan login ulang.")
        }
        return added
    }

    fun importFacebookAccounts(rawText: String): Int {
        val lines = rawText.lines().map { it.trim() }.filter { it.contains("|") }
        var total = 0
        for (line in lines) {
            val parts = line.split("|")
            val email = parts.getOrNull(0)?.trim() ?: ""
            val pass = parts.getOrNull(1)?.trim() ?: ""
            val totp = parts.getOrNull(2)?.trim() ?: ""
            total += importFacebookAccountSeparate(email, pass, totp)
        }
        return total
    }

    fun createAutoRule(
        mode: String,
        rawUrlsText: String,
        intervalMinutes: Int,
        targetCount: Int,
        watchSeconds: Int,
        categoryMode: String,
        commentsText: String
    ): Long {
        val urls = parseUrls(rawUrlsText)
        require(urls.isNotEmpty()) { "Masukkan minimal 1 link Reels valid (http:// atau https://)" }
        require(mode in listOf("COMBO", "LIKE_ONLY", "VIEW_LIKE", "COMMENT_ONLY", "VIEW_ONLY")) { "Mode otomatis tidak valid" }

        val safeInterval = intervalMinutes.coerceIn(1, 1440)
        val safeCount = targetCount.coerceIn(1, 2000)
        val safeWatch = watchSeconds.coerceIn(10, 120)
        val urlsArr = JSONArray(urls)
        val now = System.currentTimeMillis()

        val cv = ContentValues().apply {
            put("mode", mode)
            put("urls_json", urlsArr.toString())
            put("interval_minutes", safeInterval)
            put("target_count", safeCount)
            put("watch_seconds", safeWatch)
            put("category_mode", categoryMode.ifBlank { "AUTO" })
            put("comments_text", commentsText)
            put("next_run_at", now)
            put("url_cursor", 0)
            put("enabled", 1)
            put("created_at", now)
        }
        val id = writableDatabase.insert("auto_rules", null, cv)
        if (id != -1L) {
            log("INFO", "Auto-Loop #$id ($mode) aktif untuk ${urls.size} link Reels setiap $safeInterval menit.")
        }
        return id
    }

    fun toggleAutoRule(ruleId: Long, enabled: Boolean) {
        val cv = ContentValues().apply {
            put("enabled", if (enabled) 1 else 0)
            if (enabled) put("next_run_at", System.currentTimeMillis())
        }
        writableDatabase.update("auto_rules", cv, "id = ?", arrayOf(ruleId.toString()))
        log("INFO", "Auto-Loop #$ruleId ${if (enabled) "diaktifkan" else "dijeda"}.")
    }

    fun deleteAutoRule(ruleId: Long) {
        writableDatabase.delete("auto_rules", "id = ?", arrayOf(ruleId.toString()))
        log("INFO", "Auto-Loop #$ruleId dihapus.")
    }

    fun dueAutoRules(nowMs: Long = System.currentTimeMillis()): List<AutoRuleRecord> {
        val list = mutableListOf<AutoRuleRecord>()
        readableDatabase.rawQuery(
            """SELECT id, mode, urls_json, interval_minutes, target_count, watch_seconds,
                      category_mode, comments_text, next_run_at, url_cursor, enabled
               FROM auto_rules WHERE enabled = 1 AND next_run_at <= ? ORDER BY id ASC""",
            arrayOf(nowMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    AutoRuleRecord(
                        id = c.getLong(0),
                        mode = c.getString(1),
                        urlsJson = c.getString(2),
                        intervalMinutes = c.getInt(3),
                        targetCount = c.getInt(4),
                        watchSeconds = c.getInt(5),
                        categoryMode = c.getString(6),
                        commentsText = c.getString(7),
                        nextRunAt = c.getLong(8),
                        urlCursor = c.getInt(9),
                        enabled = c.getInt(10)
                    )
                )
            }
        }
        return list
    }

    fun advanceAutoRule(rule: AutoRuleRecord, totalUrls: Int, nowMs: Long = System.currentTimeMillis()) {
        val nextCursor = if (totalUrls > 0) (rule.urlCursor + 1) % totalUrls else 0
        val nextRun = nowMs + rule.intervalMinutes.coerceAtLeast(1) * 60_000L
        val cv = ContentValues().apply {
            put("url_cursor", nextCursor)
            put("next_run_at", nextRun)
        }
        writableDatabase.update("auto_rules", cv, "id = ?", arrayOf(rule.id.toString()))
    }

    fun scheduleJobsForUrl(
        type: String,
        targetUrl: String,
        spreadMinutes: Int,
        targetCount: Int,
        commentsText: String,
        watchSeconds: Int,
        categoryMode: String,
        startAtMs: Long = 0L
    ): Int {
        val cleanUrl = targetUrl.trim()
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) return 0

        val db = writableDatabase
        val now = System.currentTimeMillis()
        val baseStart = if (startAtMs > now) startAtMs else now
        val manualComments = commentsText.lines().map { it.trim() }.filter { it.isNotEmpty() }

        val accIds = mutableListOf<Long>()
        db.rawQuery(
            "SELECT id FROM accounts ORDER BY RANDOM() LIMIT ?",
            arrayOf(targetCount.coerceIn(1, 2000).toString())
        ).use { c ->
            while (c.moveToNext()) accIds.add(c.getLong(0))
        }
        if (accIds.isEmpty()) return 0

        val totalMs = spreadMinutes.coerceIn(1, 1440) * 60_000L
        val slice = totalMs / accIds.size
        val campTag = "${now}_${Random.nextInt(1000, 9999)}"

        db.beginTransaction()
        try {
            accIds.forEachIndexed { idx, accId ->
                val jitter = if (slice > 1000L) Random.nextLong(0, slice) else 0L
                val scheduledAt = baseStart + (slice * idx) + jitter
                val payload = JSONObject().apply {
                    put("targetUrl", cleanUrl)
                    put("watchSeconds", watchSeconds.coerceIn(10, 120))
                    put("categoryMode", categoryMode.ifBlank { "AUTO" })
                    if (type == "REELS_COMMENT" && manualComments.isNotEmpty()) {
                        put("commentText", manualComments[idx % manualComments.size])
                    }
                }
                val cv = ContentValues().apply {
                    put("idempotency_key", "${type}_${campTag}_${accId}")
                    put("account_id", accId)
                    put("type", type)
                    put("payload_json", payload.toString())
                    put("scheduled_at", scheduledAt)
                    put("status", "PENDING")
                    put("updated_at", now)
                }
                db.insertWithOnConflict("jobs", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return accIds.size
    }

    fun scheduleMultiUrlCampaign(
        mode: String,
        rawUrlsText: String,
        spreadMinutes: Int,
        targetCount: Int,
        commentsText: String,
        watchSeconds: Int,
        categoryMode: String,
        startAtMs: Long = 0L
    ): Int {
        val urls = parseUrls(rawUrlsText)
        require(urls.isNotEmpty()) { "Masukkan minimal 1 link Reels valid" }

        var totalScheduled = 0
        urls.forEachIndexed { index, url ->
            val offsetStart = if (startAtMs > 0L) startAtMs + index * 30_000L else System.currentTimeMillis() + index * 30_000L
            when (mode) {
                "VIEW_ONLY" -> {
                    totalScheduled += scheduleJobsForUrl("REELS_VIEW", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart)
                }
                "LIKE_ONLY" -> {
                    totalScheduled += scheduleJobsForUrl("REELS_LIKE", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart)
                }
                "COMMENT_ONLY" -> {
                    totalScheduled += scheduleJobsForUrl("REELS_COMMENT", url, spreadMinutes, targetCount, commentsText, watchSeconds, categoryMode, offsetStart)
                }
                "VIEW_LIKE" -> {
                    totalScheduled += scheduleJobsForUrl("REELS_VIEW", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart)
                    totalScheduled += scheduleJobsForUrl("REELS_LIKE", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart + 10_000L)
                }
                else -> {
                    totalScheduled += scheduleJobsForUrl("REELS_VIEW", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart)
                    totalScheduled += scheduleJobsForUrl("REELS_LIKE", url, spreadMinutes, targetCount, "", watchSeconds, categoryMode, offsetStart + 10_000L)
                    totalScheduled += scheduleJobsForUrl("REELS_COMMENT", url, spreadMinutes, targetCount, commentsText, watchSeconds, categoryMode, offsetStart + 20_000L)
                }
            }
        }
        if (totalScheduled > 0) {
            log("INFO", "Dijadwalkan $totalScheduled job ($mode) untuk ${urls.size} link Reels.")
        }
        return totalScheduled
    }

    fun updateJobSchedule(jobId: Long, newScheduledAt: Long): Boolean {
        val cv = ContentValues().apply {
            put("scheduled_at", newScheduledAt)
            put("updated_at", System.currentTimeMillis())
        }
        val changed = writableDatabase.update("jobs", cv, "id = ? AND status = 'PENDING'", arrayOf(jobId.toString()))
        if (changed > 0) {
            log("INFO", "Jadwal Job #$jobId diubah manual.")
            return true
        }
        return false
    }

    fun deleteJob(jobId: Long): Boolean {
        val deleted = writableDatabase.delete("jobs", "id = ? AND status != 'RUNNING'", arrayOf(jobId.toString()))
        if (deleted > 0) {
            log("INFO", "Job #$jobId dihapus dari antrean.")
            return true
        }
        return false
    }

    fun recoverStaleJobs() {
        val cv = ContentValues().apply {
            put("status", "PENDING")
            put("updated_at", System.currentTimeMillis())
        }
        val count = writableDatabase.update("jobs", cv, "status = 'RUNNING'", null)
        if (count > 0) log("WARN", "Memulihkan $count job tertunda pasca-restart.")
    }

    fun claimNextJob(): JobRecord? {
        val now = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val job = db.rawQuery(
                "SELECT id, account_id, type, payload_json, scheduled_at, attempts, max_attempts FROM jobs WHERE status = 'PENDING' AND scheduled_at <= ? ORDER BY scheduled_at ASC, id ASC LIMIT 1",
                arrayOf(now.toString())
            ).use { c ->
                if (!c.moveToFirst()) null
                else JobRecord(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4), c.getInt(5), c.getInt(6))
            } ?: return null

            val cv = ContentValues().apply {
                put("status", "RUNNING")
                put("attempts", job.attempts + 1)
                put("updated_at", now)
            }
            db.update("jobs", cv, "id = ?", arrayOf(job.id.toString()))
            db.setTransactionSuccessful()
            return job.copy(attempts = job.attempts + 1)
        } finally {
            db.endTransaction()
        }
    }

    fun getAccount(accountId: Long): AccountRecord? {
        return readableDatabase.rawQuery(
            "SELECT id, email, password, user_agent, cookies, status, totp_secret FROM accounts WHERE id = ?",
            arrayOf(accountId.toString())
        ).use { c ->
            if (!c.moveToFirst()) null
            else AccountRecord(
                c.getLong(0),
                c.getString(1),
                c.getString(2),
                c.getString(3),
                c.getString(4),
                c.getString(5),
                c.getString(6) ?: ""
            )
        }
    }

    fun saveAccountSession(accountId: Long, status: String, cookies: String) {
        val cv = ContentValues().apply {
            put("status", status)
            put("cookies", cookies)
        }
        writableDatabase.update("accounts", cv, "id = ?", arrayOf(accountId.toString()))
        if (status == "ACTIVE") {
            writableDatabase.delete(
                "jobs",
                "account_id = ? AND type = 'LOGIN_FACEBOOK' AND status = 'PENDING'",
                arrayOf(accountId.toString())
            )
        }
    }

    fun completeJob(jobId: Long) {
        val cv = ContentValues().apply {
            put("status", "COMPLETED")
            put("last_error", "")
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("jobs", cv, "id = ?", arrayOf(jobId.toString()))
    }

    fun failOrRetryJob(job: JobRecord, errorMsg: String) {
        val now = System.currentTimeMillis()
        val cv = ContentValues()
        if (job.attempts < job.maxAttempts) {
            val backoff = (1L shl job.attempts) * 15_000L
            cv.put("status", "PENDING")
            cv.put("scheduled_at", now + backoff)
            cv.put("last_error", errorMsg)
            cv.put("updated_at", now)
            log("WARN", "Job #${job.id} retry (${job.attempts}/${job.maxAttempts}): $errorMsg")
        } else {
            cv.put("status", "FAILED")
            cv.put("last_error", errorMsg)
            cv.put("updated_at", now)
            log("ERROR", "Job #${job.id} FAILED: $errorMsg")
        }
        writableDatabase.update("jobs", cv, "id = ?", arrayOf(job.id.toString()))
    }

    fun getDashboardSnapshotJson(): String {
        val root = JSONObject()

        val accountsArr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT id, email, status, totp_secret, cookies FROM accounts ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val ck = c.getString(4) ?: ""
                accountsArr.put(JSONObject().apply {
                    put("id", c.getLong(0))
                    put("email", c.getString(1))
                    put("status", c.getString(2))
                    put("has2fa", !(c.getString(3).isNullOrBlank()))
                    put("hasCookie", ck.contains("c_user=") && ck.contains("xs="))
                })
            }
        }

        val rulesArr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT id, mode, urls_json, interval_minutes, target_count, next_run_at, enabled FROM auto_rules ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val uArr = try { JSONArray(c.getString(2)) } catch (_: Exception) { JSONArray() }
                rulesArr.put(JSONObject().apply {
                    put("id", c.getLong(0))
                    put("mode", c.getString(1))
                    put("urlCount", uArr.length())
                    put("firstUrl", if (uArr.length() > 0) uArr.getString(0) else "")
                    put("intervalMinutes", c.getInt(3))
                    put("targetCount", c.getInt(4))
                    put("nextRunAt", c.getLong(5))
                    put("enabled", c.getInt(6) == 1)
                })
            }
        }

        val jobsArr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT j.id, j.type, j.status, j.attempts, j.scheduled_at, j.last_error, a.email FROM jobs j LEFT JOIN accounts a ON a.id = j.account_id ORDER BY j.id DESC LIMIT 40",
            null
        ).use { c ->
            while (c.moveToNext()) {
                jobsArr.put(JSONObject().apply {
                    put("id", c.getLong(0))
                    put("type", c.getString(1))
                    put("status", c.getString(2))
                    put("attempts", c.getInt(3))
                    put("scheduledAt", c.getLong(4))
                    put("lastError", c.getString(5))
                    put("email", c.getString(6) ?: "-")
                })
            }
        }

        val logsArr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT level, message, created_at FROM audit_logs ORDER BY id DESC LIMIT 40",
            null
        ).use { c ->
            while (c.moveToNext()) {
                logsArr.put(JSONObject().apply {
                    put("level", c.getString(0))
                    put("message", c.getString(1))
                    put("createdAt", c.getLong(2))
                })
            }
        }

        root.put("accountCount", accountsArr.length())
        root.put("accounts", accountsArr)
        root.put("rules", rulesArr)
        root.put("jobs", jobsArr)
        root.put("logs", logsArr)
        return root.toString()
    }
}
