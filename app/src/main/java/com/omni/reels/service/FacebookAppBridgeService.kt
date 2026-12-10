package com.omni.reels.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Bridge Aksesibilitas v5.9 (Verified Multi-Layer Engine)
 * Menambahkan:
 * - Penutupan otomatis Android Resolver / App Chooser jika muncul saat membuka link Reels
 * - Verifikasi hasil aktual pasca-LIKE (isLikedNow) dan pasca-COMMENT (kotak input tertutup/kosong + cek checkpoint)
 * - Kamus multi-bahasa & perisai checkpoint/blokir/pembatasan yang dipertahankan penuh
 */
class FacebookAppBridgeService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: FacebookAppBridgeService? = null
            private set

        val FB_PACKAGES = listOf("com.facebook.katana", "com.facebook.lite")

        fun isConnected(): Boolean = instance != null

        fun detectInstalledFacebookPackages(context: Context): List<String> {
            val pm = context.packageManager
            val found = mutableListOf<String>()
            for (pkg in FB_PACKAGES) {
                try {
                    pm.getPackageInfo(pkg, 0)
                    found.add(pkg)
                } catch (_: Exception) {}
            }
            return found
        }

        fun detectInstalledFacebookPackage(context: Context): String? {
            return detectInstalledFacebookPackages(context).firstOrNull()
        }

        fun appShortName(pkg: String): String {
            return when (pkg) {
                "com.facebook.katana" -> "Facebook"
                "com.facebook.lite" -> "FB Lite"
                else -> pkg
            }
        }

        fun openReelInFacebookApp(context: Context, rawUrl: String, preferredPackage: String? = null): Boolean {
            val cleanUrl = rawUrl.trim()
            if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) return false
            val installed = detectInstalledFacebookPackages(context)
            val pkg = if (preferredPackage != null && installed.contains(preferredPackage)) {
                preferredPackage
            } else {
                installed.firstOrNull()
            } ?: return false
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(cleanUrl)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
                return try {
                    val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(cleanUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(fallbackIntent)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Event dipantau secara pasif; aksi dijalankan saat dipanggil oleh worker
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ==================== MULTI-LANGUAGE LEXICON ====================

    private val likeIncludeKeywords = listOf(
        "suka", "sukai", "sukakan", "tombol suka", "beri suka", "tanda suka", "menyukai", "reaksi",
        "like", "like button", "give a like", "react", "reaction",
        "gusto", "i-like", "thích", "ถูกใจ", "ไลค์",
        "me gusta", "gustar", "curtir", "gostar", "j'aime", "aime", "gefällt mir", "liken",
        "أعجبني", "إعجاب", "赞", "讚", "喜欢", "喜歡", "いいね", "좋아요"
    )

    private val likeExcludeKeywords = listOf(
        "tidak suka", "tak suka", "batal suka", "hapus suka", "buang suka", "orang menyukai", "yang menyukai", "suka komentar",
        "unlike", "remove like", "dislike", "people like", "liked by", "like comment",
        "batal menyukai", "bỏ thích", "เลิกถูกใจ", "no me gusta", "quitar me gusta", "descurtir",
        "je n'aime plus", "gefällt mir nicht mehr", "إلغاء الإعجاب", "取消赞", "取消讚", "いいねを取り消す", "좋아요 취소"
    )

    private val likedStateKeywords = listOf(
        "batal suka", "tak suka", "tidak suka", "disukai", "sudah disukai", "telah disukai", "anda menyukai",
        "unlike", "remove like", "liked", "you liked",
        "batal menyukai", "đã thích", "ถูกใจแล้ว", "me gusta", "curtido", "j'aime",
        "gefällt mir", "إعجاب", "已赞", "已讚", "いいね済み", "좋아요"
    )

    private val commentOpenKeywords = listOf(
        "komentar", "komentari", "komen", "ulas", "ulasan", "tulis komentar", "tambahkan komentar",
        "ruangan komen", "ruang komentar", "balas komentar",
        "comment", "comments", "write a comment", "add a comment", "leave a comment", "comment section",
        "magkomento", "komento", "bình luận", "viết bình luận", "แสดงความคิดเห็น", "ความคิดเห็น", "คอมเมนต์",
        "comentar", "comentarios", "escribe un comentario", "comentar", "comentários", "escrever um comentário",
        "commenter", "commentaires", "écrire un commentaire", "kommentieren", "kommentare", "kommentar schreiben",
        "تعليق", "التعليقات", "اكتب تعليقًا", "评论", "評論", "留言", "写评论", "寫評論", "コメント", "コメントする", "댓글", "댓글 달기"
    )

    private val commentExcludeKeywords = listOf(
        "balas", "balasan", "sembunyikan", "sembunyi", "laporkan", "lapor", "terjemahkan", "suka", "like", "bagikan", "share",
        "reply", "replies", "hide", "report", "translate", "like", "share",
        "sagot", "itago", "iulat", "trả lời", "ẩn", "báo cáo", "ตอบกลับ", "ซ่อน", "รายงาน",
        "responder", "ocultar", "reportar", "ocultar", "denunciar", "répondre", "masquer", "signaler",
        "antworten", "ausblenden", "melden", "رد", "إخفاء", "إبلاغ", "回复", "回覆", "隐藏", "隱藏", "举报", "檢舉",
        "返信", "非表示", "報告", "답글", "숨기기", "신고"
    )

    private val commentPlaceholderKeywords = listOf(
        "tulis komentar", "tambahkan komentar", "komentar sebagai", "komen sebagai", "tulis ulasan", "tulis komen",
        "write a comment", "add a comment", "comment as", "write something", "leave a comment",
        "sumulat ng komento", "magkomento bilang", "viết bình luận", "nhập bình luận", "เขียนความคิดเห็น", "แสดงความคิดเห็น",
        "escribe un comentario", "comentar como", "escrever um comentário", "comentar como",
        "écrire un commentaire", "commenter en tant que", "kommentar schreiben", "kommentieren als",
        "اكتب تعليقًا", "التعليق بصفتك", "写评论", "寫評論", "输入评论", "輸入評論", "コメントを入力", "コメントする", "댓글을 입력하세요", "댓글 남기기"
    )

    private val sendKeywords = listOf(
        "kirim", "hantar", "posting", "pos", "kirim komentar", "hantar komen", "siarkan", "terbitkan",
        "send", "post", "post comment", "submit", "publish", "reply",
        "ipadala", "i-post", "gửi", "đăng", "gửi bình luận", "ส่ง", "โพสต์", "ส่งความคิดเห็น",
        "enviar", "publicar", "enviar comentario", "enviar", "publicar", "envoyer", "publier", "senden", "posten", "veröffentlichen",
        "إرسال", "نشر", "发送", "發送", "发布", "發布", "提交", "送信", "投稿", "보내기", "게시", "등록"
    )

    private val sendExcludeKeywords = listOf(
        "stiker", "pelekat", "gif", "emoji", "foto", "gambar", "kamera", "avatar", "batal", "batal kirim", "bagikan",
        "sticker", "gif", "emoji", "photo", "image", "camera", "avatar", "cancel", "discard", "share",
        "sticker", "larawan", "kanselahin", "nhãn dán", "hình ảnh", "máy ảnh", "hủy",
        "สติกเกอร์", "รูปภาพ", "กล้อง", "ยกเลิก", "pegatina", "imagen", "cámara", "cancelar",
        "figurinha", "imagem", "câmera", "cancelar", "autocollant", "image", "caméra", "annuler",
        "sticker", "bild", "kamera", "abbrechen", "ملصق", "صورة", "كاميرا", "إلغاء",
        "贴纸", "貼紙", "图片", "圖片", "相机", "相機", "取消", "スタンプ", "画像", "カメラ", "キャンセル",
        "스티커", "사진", "카메라", "취소"
    )

    private val popupDismissKeywords = listOf(
        "nanti saja", "nanti", "lain kali", "lewati", "lewatkan", "langkau", "tidak, terima kasih",
        "jangan sekarang", "tutup", "abaikan",
        "not now", "later", "skip", "no thanks", "no, thanks", "dismiss", "close", "maybe later",
        "hindi ngayon", "laktawan", "salamat na lang", "để sau", "bỏ qua", "không, cảm ơn",
        "ไว้ทีหลัง", "ข้าม", "ไม่เป็นไร", "ปิด",
        "ahora no", "más tarde", "omitir", "no, gracias", "cerrar", "agora não", "mais tarde", "pular",
        "não, obrigado", "fechar", "plus tard", "ignorer", "non merci", "fermer", "jetzt nicht", "später",
        "überspringen", "nein, danke", "schließen",
        "ليس الآن", "لاحقًا", "تخطي", "لا شكرًا", "إغلاق", "稍后", "稍後", "跳过", "跳過", "不用了", "关闭", "關閉",
        "後で", "スキップ", "閉じる", "나중에", "건너뛰기", "닫기"
    )

    private val checkpointAndRestrictionKeywords = listOf(
        "konfirmasi identitas", "sahkan identiti", "verifikasi identitas", "verifikasi akun", "sahkan akaun",
        "checkpoint", "confirm your identity", "verify your identity", "verify your account", "identity confirmation",
        "security check", "pemeriksaan keamanan", "semakan keselamatan",
        "confirma tu identidad", "verificar tu identidad", "confirme sua identidade", "vérifiez votre identité",
        "identität bestätigen", "xác minh danh tính", "ยืนยันตัวตน", "تأكيد هويتك", "验证身份", "驗證身分",
        "本人確認", "신원 확인",
        "akun anda dikunci", "akaun anda dikunci", "akun dikunci", "akaun dikunci", "akun ditangguhkan", "akaun digantung",
        "akun dinonaktifkan", "akaun dinyahaktifkan", "account locked", "your account has been locked",
        "account suspended", "account disabled", "temporarily locked", "dikunci sementara", "dikunci buat sementara",
        "cuenta bloqueada", "conta bloqueada", "compte verrouillé", "konto gesperrt", "tài khoản bị khóa",
        "บัญชีถูกล็อค", "تم قفل الحساب", "帐户已锁定", "帳號已鎖定", "アカウントがロック", "계정이 잠겼",
        "kami membatasi", "kami menyekat", "dibatasi sementara", "disekat sementara", "anda diblokir sementara",
        "anda disekat buat sementara", "fitur dibatasi", "dibatasi untuk sementara", "pembatasan akun", "sekatan akaun",
        "temporarily blocked", "you're temporarily blocked", "you are temporarily blocked", "action blocked",
        "temporarily restricted", "account restricted", "feature unavailable", "we limit how often",
        "slow down", "rate limit", "too many requests", "try again later", "coba lagi nanti", "cuba lagi nanti",
        "bloqueado temporalmente", "bloqueio temporário", "bloqué temporairement", "vorübergehend blockiert",
        "bị chặn tạm thời", "ถูกบล็อกชั่วคราว", "محظور مؤقتًا", "已被暂时封锁", "已被暫時封鎖",
        "一時的にブロック", "일시적으로 차단",
        "sesi kedaluwarsa", "sesi telah tamat", "sesi berakhir", "login kembali", "log masuk semula",
        "masukkan kata sandi lagi", "session expired", "logged out", "log in again", "re-enter password",
        "sesión caducada", "sessão expirada", "session expirée", "sitzung abgelaufen", "phiên hết hạn",
        "เซสชันหมดอายุ", "انتهت الجلسة", "会话已过期", "工作階段已過期", "セッションの有効期限", "세션이 만료",
        "aktivitas mencurigakan", "aktiviti mencurigakan", "tidak dapat menyelesaikan permintaan",
        "tidak dapat memproses", "ada yang salah", "terjadi kesalahan", "suspicious activity", "unusual activity",
        "automated behavior", "we noticed unusual", "something went wrong", "couldn't complete request",
        "captcha", "security captcha", "i'm not a robot", "saya bukan robot", "bukan robot",
        "actividad sospechosa", "atividade suspeita", "activité suspecte", "verdächtige aktivität",
        "hoạt động đáng ngờ", "กิจกรรมที่น่าสงสัย", "نشاط مشبوه", "可疑活动", "可疑活動",
        "不審なアクティビティ", "의심스러운 활동"
    )

    // ==================== CORE NODE & WINDOW UTILITIES ====================

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels.coerceAtLeast(720)
    private fun screenHeight(): Int = resources.displayMetrics.heightPixels.coerceAtLeast(1280)

    private fun collectNodes(root: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (root == null) return
        out.add(root)
        val count = root.childCount
        for (i in 0 until count) {
            val child = try { root.getChild(i) } catch (_: Exception) { null }
            if (child != null) collectNodes(child, out)
        }
    }

    private fun collectAllWindowNodes(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(160)
        val seenRoots = HashSet<Int>()
        try {
            val activeRoot = rootInActiveWindow
            if (activeRoot != null) {
                seenRoots.add(System.identityHashCode(activeRoot))
                collectNodes(activeRoot, out)
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val wins = windows
                if (wins != null) {
                    for (w in wins) {
                        val r = try { w.root } catch (_: Exception) { null }
                        if (r != null && seenRoots.add(System.identityHashCode(r))) {
                            collectNodes(r, out)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return out
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = try { cur.parent } catch (_: Exception) { null }
            depth++
        }
        return null
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString() ?: ""
        val d = node.contentDescription?.toString() ?: ""
        val h = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) (node.hintText?.toString() ?: "") else ""
        return "$t $d $h".trim().lowercase()
    }

    private fun nodeViewId(node: AccessibilityNodeInfo): String {
        return (node.viewIdResourceName ?: "").lowercase()
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): Rect {
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Exception) {}
        return r
    }

    // ==================== GESTURE ENGINE ====================

    private suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long = 85L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val safeX = x.coerceIn(10f, screenWidth() - 10f)
        val safeY = y.coerceIn(10f, screenHeight() - 10f)
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(45L, 260L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!accepted && cont.isActive) cont.resume(false)
        }
    }

    private suspend fun dispatchDoubleTapCenter(): Boolean {
        val cx = screenWidth() * (0.45f + Random.nextFloat() * 0.10f)
        val cy = screenHeight() * (0.38f + Random.nextFloat() * 0.12f)
        val first = dispatchTapGesture(cx, cy, 70L)
        if (!first) return false
        delay(Random.nextLong(80, 120))
        return dispatchTapGesture(cx + Random.nextInt(-10, 11), cy + Random.nextInt(-10, 11), 70L)
    }

    private suspend fun dispatchSubtleScrollMicroGesture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val x = screenWidth() * (0.45f + Random.nextFloat() * 0.12f)
        val startY = screenHeight() * 0.58f
        val endY = startY - Random.nextInt(55, 115)
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x + Random.nextInt(-8, 9), endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, Random.nextLong(180, 320))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        suspendCancellableCoroutine<Unit> { cont ->
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { if (cont.isActive) cont.resume(Unit) }
                override fun onCancelled(g: GestureDescription?) { if (cont.isActive) cont.resume(Unit) }
            }, null)
            if (!ok && cont.isActive) cont.resume(Unit)
        }
    }

    private suspend fun clickOrTapNode(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableAncestor(node)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val r = nodeBounds(node)
        if (!r.isEmpty && r.width() > 4 && r.height() > 4) {
            return dispatchTapGesture(r.exactCenterX(), r.exactCenterY(), Random.nextLong(70, 115))
        }
        return false
    }

    // ==================== WINDOW READY, POPUP & CHECKPOINT SCANNER ====================

    private suspend fun dismissResolverIfPresent(): Boolean {
        val activePkg = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Exception) { "" }
        if (activePkg.contains("resolver", ignoreCase = true) || activePkg.contains("chooser", ignoreCase = true)) {
            val all = collectAllWindowNodes()
            for (node in all) {
                if (!node.isVisibleToUser) continue
                val label = nodeLabel(node)
                if (label.contains("facebook") || label.contains("fb lite")) {
                    if (clickOrTapNode(node)) {
                        delay(1000)
                        return true
                    }
                }
            }
        }
        return false
    }

    private val browserPackages = listOf("chrome", "browser", "webview", "firefox", "opera", "duckduckgo", "brave", "edge")

    private suspend fun waitForFacebookWindow(
        context: Context,
        targetUrl: String,
        preferredPackage: String?,
        timeoutMs: Long = 14_000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var relaunched = false
        while (System.currentTimeMillis() < deadline) {
            dismissResolverIfPresent()
            val activePkg = rootInActiveWindow?.packageName?.toString() ?: ""
            if (FB_PACKAGES.contains(activePkg)) {
                return true
            }
            val lowerPkg = activePkg.lowercase()
            if (browserPackages.any { lowerPkg.contains(it) }) {
                // Tautan sempat terbuka di browser eksternal; kembali & paksa buka di paket Facebook target
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(650)
                openReelInFacebookApp(context, targetUrl, preferredPackage)
                relaunched = true
                delay(900)
                continue
            }
            if (!relaunched && (deadline - System.currentTimeMillis()) < (timeoutMs / 2)) {
                relaunched = true
                openReelInFacebookApp(context, targetUrl, preferredPackage)
            }
            delay(500)
        }
        return FB_PACKAGES.contains(rootInActiveWindow?.packageName?.toString() ?: "")
    }

    private suspend fun dismissBlockingPopups() {
        val all = collectAllWindowNodes()
        for (node in all) {
            if (!node.isVisibleToUser) continue
            val label = nodeLabel(node)
            if (label.isEmpty() || label.length > 42) continue
            if (popupDismissKeywords.any { kw -> label == kw || label.startsWith("$kw ") || label.contains(kw) }) {
                if (clickOrTapNode(node)) {
                    delay(900)
                    return
                }
            }
        }
    }

    fun detectCheckpointOrBlockWarning(): String? {
        val all = collectAllWindowNodes()
        for (node in all) {
            if (!node.isVisibleToUser) continue
            val label = nodeLabel(node)
            if (label.isEmpty()) continue
            val hit = checkpointAndRestrictionKeywords.firstOrNull { kw -> label.contains(kw) }
            if (hit != null) return hit
        }
        return null
    }

    private fun ensureNoCheckpointWarning() {
        val warning = detectCheckpointOrBlockWarning()
        if (warning != null) {
            throw IllegalStateException("CHECKPOINT_GUARD: Terdeteksi peringatan/pembatasan Facebook ($warning)")
        }
    }

    // ==================== MULTI-LOCALE NODE & EDITABLE FINDERS ====================

    private fun findBestMatchingNode(
        includeKeywords: List<String>,
        excludeKeywords: List<String> = emptyList(),
        viewIdHints: List<String> = emptyList(),
        preferRightRail: Boolean = false
    ): AccessibilityNodeInfo? {
        val all = collectAllWindowNodes()
        val w = screenWidth()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = -1

        for (node in all) {
            if (!node.isVisibleToUser) continue
            val label = nodeLabel(node)
            val vid = nodeViewId(node)
            if (label.isEmpty() && vid.isEmpty()) continue
            if (excludeKeywords.any { kw -> label.contains(kw) }) continue

            var score = 0
            val exactMatch = includeKeywords.any { kw -> label == kw }
            val boundaryMatch = includeKeywords.any { kw ->
                label.startsWith("$kw ") || label.endsWith(" $kw") || label.contains(" $kw ")
            }
            val containsMatch = includeKeywords.any { kw -> kw.length >= 2 && label.contains(kw) }
            val idMatch = viewIdHints.any { hint -> vid.contains(hint) }

            if (exactMatch) score += 110
            else if (boundaryMatch) score += 80
            else if (containsMatch) score += 45
            if (idMatch) score += 65

            if (score <= 0) continue

            val r = nodeBounds(node)
            if (r.isEmpty) continue
            if (findClickableAncestor(node) != null) score += 20
            if (preferRightRail && r.centerX() >= (w * 0.62f)) score += 35
            if (label.length > 48) score -= 45

            if (score > bestScore) {
                bestScore = score
                bestNode = node
            }
        }
        return bestNode
    }

    private fun findEditableBox(): AccessibilityNodeInfo? {
        val all = collectAllWindowNodes()
        var best: AccessibilityNodeInfo? = null
        for (node in all.asReversed()) {
            if (!node.isVisibleToUser) continue
            val cls = node.className?.toString() ?: ""
            val vid = nodeViewId(node)
            if (node.isEditable || cls.contains("EditText", ignoreCase = true) ||
                vid.contains("composer") || vid.contains("comment_edit") || vid.contains("input")) {
                val r = nodeBounds(node)
                if (!r.isEmpty) {
                    best = node
                    break
                }
            }
        }
        return best
    }

    private fun isLikedNow(): Boolean {
        val all = collectAllWindowNodes()
        for (node in all) {
            if (!node.isVisibleToUser) continue
            val label = nodeLabel(node)
            if (label.isEmpty() || label.length > 45) continue
            if (node.isSelected && (likeIncludeKeywords.any { label.contains(it) })) {
                return true
            }
            if (likedStateKeywords.any { kw -> label == kw || label.contains(kw) }) {
                return true
            }
        }
        return false
    }

    private fun findSpatialSendButton(editRect: Rect): AccessibilityNodeInfo? {
        val all = collectAllWindowNodes()
        var best: AccessibilityNodeInfo? = null
        var bestRight = -1
        for (node in all) {
            if (!node.isVisibleToUser) continue
            val r = nodeBounds(node)
            if (r.isEmpty || r.width() > screenWidth() / 2) continue
            val alignedY = r.centerY() in (editRect.top - 70)..(editRect.bottom + 70)
            val toTheRight = r.centerX() >= (editRect.right - 35)
            if (alignedY && toTheRight) {
                val label = nodeLabel(node)
                if (sendExcludeKeywords.any { kw -> label.contains(kw) }) {
                    continue
                }
                if (r.centerX() > bestRight) {
                    bestRight = r.centerX()
                    best = node
                }
            }
        }
        return best
    }

    // ==================== PUBLIC AUTOMATION ACTIONS ====================

    suspend fun performNativeView(context: Context, targetUrl: String, watchSeconds: Int, preferredPackage: String? = null): Boolean {
        if (!openReelInFacebookApp(context, targetUrl, preferredPackage)) {
            throw IllegalStateException("Gagal membuka link di aplikasi Facebook HP")
        }
        waitForFacebookWindow(context, targetUrl, preferredPackage)
        delay(Random.nextLong(2400, 4200))
        dismissBlockingPopups()
        ensureNoCheckpointWarning()

        if (Random.nextBoolean()) {
            dispatchSubtleScrollMicroGesture()
            delay(Random.nextLong(600, 1200))
        }

        val baseSec = watchSeconds.coerceIn(10, 120)
        val jitterSec = Random.nextInt(-2, 6)
        val waitMs = (baseSec + jitterSec).coerceAtLeast(8) * 1000L
        delay(waitMs)
        ensureNoCheckpointWarning()
        return true
    }

    suspend fun performNativeLike(context: Context, targetUrl: String, watchSeconds: Int, preferredPackage: String? = null): Boolean {
        if (!openReelInFacebookApp(context, targetUrl, preferredPackage)) {
            throw IllegalStateException("Gagal membuka link di aplikasi Facebook HP")
        }
        waitForFacebookWindow(context, targetUrl, preferredPackage)
        delay(Random.nextLong(3800, 6500))
        dismissBlockingPopups()
        ensureNoCheckpointWarning()

        if (isLikedNow()) {
            delay(watchSeconds.coerceIn(4, 10) * 1000L)
            ensureNoCheckpointWarning()
            return true
        }

        var triggered = false
        for (attempt in 1..3) {
            val likeNode = findBestMatchingNode(
                includeKeywords = likeIncludeKeywords,
                excludeKeywords = likeExcludeKeywords,
                viewIdHints = listOf("like", "ufibutton", "reaction", "heart"),
                preferRightRail = true
            )
            if (likeNode != null) {
                triggered = clickOrTapNode(likeNode)
                if (triggered) {
                    delay(1200)
                    if (isLikedNow()) break
                }
            }
            delay(1000)
        }

        if (!triggered || !isLikedNow()) {
            val dtOk = dispatchDoubleTapCenter()
            if (dtOk) {
                triggered = true
                delay(1200)
            }
        }

        if (!triggered) {
            val tapX = screenWidth() * 0.91f
            val tapY = screenHeight() * 0.56f
            triggered = dispatchTapGesture(tapX, tapY, 85L)
            delay(1200)
        }

        ensureNoCheckpointWarning()
        if (!triggered) {
            throw IllegalStateException("Tombol Suka/Like gagal diakses di semua lapisan multi-bahasa & fallback")
        }

        // Post-action verification: verifikasi perubahan status Like & pemindaian pembatasan lanjutan
        delay(1200)
        ensureNoCheckpointWarning()
        if (!isLikedNow()) {
            // Satu kali percobaan ulang terarah bila status Like belum berubah di UI
            dispatchDoubleTapCenter()
            delay(1300)
            ensureNoCheckpointWarning()
        }

        delay(watchSeconds.coerceIn(5, 14) * 1000L)
        ensureNoCheckpointWarning()
        return true
    }

    suspend fun performNativeComment(
        context: Context,
        targetUrl: String,
        commentText: String,
        watchSeconds: Int,
        preferredPackage: String? = null
    ): Boolean {
        if (!openReelInFacebookApp(context, targetUrl, preferredPackage)) {
            throw IllegalStateException("Gagal membuka link di aplikasi Facebook HP")
        }
        waitForFacebookWindow(context, targetUrl, preferredPackage)
        delay(Random.nextLong(4200, 7000))
        dismissBlockingPopups()
        ensureNoCheckpointWarning()

        var editBox: AccessibilityNodeInfo? = findEditableBox()
        for (attempt in 1..5) {
            if (editBox != null) break

            val commentBtn = findBestMatchingNode(
                includeKeywords = commentOpenKeywords,
                excludeKeywords = commentExcludeKeywords,
                viewIdHints = listOf("comment", "feedback", "composer"),
                preferRightRail = true
            )
            if (commentBtn != null) {
                clickOrTapNode(commentBtn)
                delay(1800)
                editBox = findEditableBox()
                if (editBox != null) break
            }

            if (attempt == 3) {
                dispatchTapGesture(screenWidth() * 0.91f, screenHeight() * 0.65f, 85L)
                delay(1800)
                editBox = findEditableBox()
                if (editBox != null) break
            } else if (attempt == 4) {
                dispatchTapGesture(screenWidth() * 0.91f, screenHeight() * 0.72f, 85L)
                delay(1800)
                editBox = findEditableBox()
                if (editBox != null) break
            }

            val placeholder = findBestMatchingNode(
                includeKeywords = commentPlaceholderKeywords,
                excludeKeywords = listOf("balas", "reply", "responder", "répondre", "antworten"),
                preferRightRail = false
            )
            if (placeholder != null) {
                clickOrTapNode(placeholder)
                delay(1400)
                editBox = findEditableBox()
                if (editBox != null) break
            }

            delay(1000)
        }

        val initialEditBox = editBox ?: throw IllegalStateException("Kotak input komentar tidak muncul di aplikasi Facebook")

        ensureNoCheckpointWarning()

        var currentEditBox: AccessibilityNodeInfo = initialEditBox
        var textInjected = false
        for (tryInput in 1..3) {
            val activeEdit: AccessibilityNodeInfo = findEditableBox() ?: currentEditBox
            val er = nodeBounds(activeEdit)
            if (!er.isEmpty) {
                dispatchTapGesture(er.exactCenterX(), er.exactCenterY(), 75L)
            }
            activeEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            activeEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(550)

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, commentText)
            }
            if (activeEdit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                textInjected = true
            } else {
                try {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("omni_comment", commentText))
                    if (activeEdit.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                        textInjected = true
                    }
                } catch (_: Exception) {}
            }

            if (textInjected) {
                delay(750)
                val verifyBox = findEditableBox()
                val currentTxt = verifyBox?.text?.toString() ?: ""
                if (currentTxt.isNotBlank()) {
                    currentEditBox = verifyBox ?: activeEdit
                    break
                }
            }
            delay(700)
        }

        if (!textInjected) {
            throw IllegalStateException("Gagal mengetik komentar ke kotak input aplikasi Facebook")
        }

        delay(Random.nextLong(1100, 1900))
        val editRect = nodeBounds(findEditableBox() ?: currentEditBox)

        var sent = false
        for (attempt in 1..4) {
            val sendBtn = findBestMatchingNode(
                includeKeywords = sendKeywords,
                excludeKeywords = sendExcludeKeywords,
                viewIdHints = listOf("send", "post", "submit", "publish"),
                preferRightRail = true
            )
            if (sendBtn != null && clickOrTapNode(sendBtn)) {
                sent = true
                break
            }

            if (!editRect.isEmpty) {
                val spatialSend = findSpatialSendButton(editRect)
                if (spatialSend != null && clickOrTapNode(spatialSend)) {
                    sent = true
                    break
                }
            }

            if (attempt == 3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val curEdit = findEditableBox()
                if (curEdit != null && curEdit.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    sent = true
                    break
                }
            }

            if (attempt == 4 && !editRect.isEmpty) {
                sent = dispatchTapGesture(screenWidth() * 0.93f, editRect.exactCenterY(), 85L)
                if (sent) break
            }

            delay(900)
        }

        if (!sent) {
            throw IllegalStateException("Tombol Kirim komentar tidak ditemukan di semua lapisan multi-bahasa & fallback")
        }

        delay(Random.nextLong(3500, 5200))
        ensureNoCheckpointWarning()

        // Post-action verification: cek apakah teks komentar masih tersangkut identik di kotak input
        val postBox = findEditableBox()
        val remainingTxt = postBox?.text?.toString()?.trim() ?: ""
        if (remainingTxt.isNotEmpty() && remainingTxt.equals(commentText.trim(), ignoreCase = true)) {
            val retrySend = findBestMatchingNode(
                includeKeywords = sendKeywords,
                excludeKeywords = sendExcludeKeywords,
                viewIdHints = listOf("send", "post", "submit", "publish"),
                preferRightRail = true
            )
            if (retrySend != null) {
                clickOrTapNode(retrySend)
                delay(2000)
                ensureNoCheckpointWarning()
            }
        }

        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(850)
        if (findEditableBox() != null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }

        delay(watchSeconds.coerceIn(5, 12) * 1000L)
        ensureNoCheckpointWarning()
        return true
    }
}
