package com.aswin.copycat

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tap to send's accessibility service: it takes the screenshot, reads the page address, and draws the white/black
 * light key over everything. It is switched on only for the second a tap takes (see [Tapper]) and off again after,
 * so it costs nothing in between and banking apps never see it running.
 */
class Tap : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return false }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object { @Volatile var instance: Tap? = null }
}

/**
 * Phone side of the light key (the Mac's Notch.swift has the other half):
 * grab → (screen on, unlocked) → switch [Tap] on → screenshot + page address →
 * white overlay, key-on → key-seen → black, key-off → key-ok → buzz, send. Anything else: nothing is sent.
 */
object Tapper {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var id = -1
    private var view: View? = null
    private var white = false
    private var what: (() -> Unit)? = null // the send, decided before the light goes on

    // Browsers whose address bar we can read: package → view id of the bar.
    private val bars = mapOf(
        "com.android.chrome" to "url_bar",
        "com.sec.android.app.sbrowser" to "location_bar_edit_text",
        "org.mozilla.firefox" to "mozac_browser_toolbar_url_view",
        "com.brave.browser" to "url_bar",
        "com.microsoft.emmx" to "url_bar",
        "com.kiwibrowser.browser" to "url_bar",
        "app.vanadium.browser" to "url_bar",
    )

    fun grab(ctx: Context, round: Int) = thread {
        val app = ctx.applicationContext
        gate(app)?.let { return@thread ack(round, it) }
        if (id != -1) return@thread ack(round, "busy")
        id = round
        val svc = enable(app) ?: run { finish(app, round); return@thread ack(round, "no-service") }
        // What's on screen is read before anything lights up, so the Mac never gets a white frame.
        val pkg = svc.rootInActiveWindow?.packageName?.toString()
        val url = pkg?.let { bars[it] }?.let { pageUrl(svc, "$pkg:id/$it") }
        val doc = if (url == null) pkg?.let { Docs.onScreen(svc, it) } else null
        what = if (url != null) {
            { Link.send(JSONObject().put("t", "link").put("v", url)) }
        } else if (doc != null) {
            { svc.contentResolver.openInputStream(doc.first)?.let { Link.sendFile(doc.second, it) } }
        } else {
            val bmp = shot(svc) // null on screens that block screenshots (banking apps, for example)
            // The photo match (~2 s) runs during the light key; the send waits for it.
            val photo = if (bmp != null && pkg in Photos.viewers) java.util.concurrent.FutureTask { Photos.onScreen(svc, bmp) }
                .also { thread { it.run() } } else null
            if (bmp == null) null else ({
                val p = photo?.get()
                if (p != null) svc.contentResolver.openInputStream(p.first)?.let { Link.sendFile(p.second, it) }
                else {
                    val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    val name = "Screenshot " + SimpleDateFormat("yyyy-MM-dd 'at' HH.mm.ss", Locale.US).format(Date()) + ".png"
                    Link.sendFile(name, ByteArrayInputStream(png), tap = true)
                }
            })
        }
        if (what == null) { finish(app, round); return@thread ack(round, "nothing-to-send") }
        android.util.Log.i("CopyCatTap", "grab $round: lighting up, sending ${url?.let { "link" } ?: doc?.second ?: "screenshot or photo"}")
        main.post { light(svc, round) }
    }

    /**
     * The page address. Samsung Internet (and Chrome, sometimes) shows only the domain in its bar, behind an invisible
     * left-to-right mark; the full address appears while the bar is being edited. So: click the bar, read it, and back
     * out (the phone is face-down on the notch, so the flicker of the keyboard isn't seen). Domain only if that fails.
     */
    private fun pageUrl(svc: Tap, id: String): String? {
        fun bar() = svc.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()
        fun clean(t: CharSequence?) = t?.filter { Character.getType(it) != Character.FORMAT.toInt() }?.trim()?.toString()
            ?.takeIf { it.isNotEmpty() && ' ' !in it }
        val shown = clean(bar()?.text) ?: return null
        var full = shown.takeIf { "://" in it }
        if (full == null && bar()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
            repeat(15) { if (full == null) { Thread.sleep(40); full = clean(bar()?.text)?.takeIf { "://" in it } } }
            // Back hides the keyboard, then leaves editing; stop as soon as the bar lets go, so no page is lost.
            repeat(3) { if (bar()?.isFocused == true) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(250) } }
        }
        return full ?: "https://$shown"
    }

    /**
     * Before any light: the phone is on and unlocked. No proximity check: the S24's sensor only sits under the top
     * centre and read "far" on every real tap, and the light key already proves which part of a screen is on the notch.
     * a hand over the notch while you're using the phone flashes it white for ~1 s; add a motion check if
     * that happens often.
     */
    private fun gate(ctx: Context): String? {
        if (!ctx.getSystemService(PowerManager::class.java).isInteractive) return "screen-off"
        if (ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "locked"
        return null
    }

    private fun shot(svc: Tap): Bitmap? {
        var png: Bitmap? = null
        val done = CountDownLatch(1)
        svc.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, Executors.newSingleThreadExecutor(), object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                runCatching {
                    val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)!!
                    png = hw.copy(Bitmap.Config.ARGB_8888, false)
                    r.hardwareBuffer.close()
                }
                done.countDown()
            }
            override fun onFailure(code: Int) { done.countDown() }
        })
        done.await(2, TimeUnit.SECONDS)
        return png
    }

    /** Full-screen white over everything (status bar and cutout too: that's the edge on the notch), at full brightness. */
    private fun light(svc: Tap, round: Int) {
        if (id != round) return
        val v = View(svc).apply { setBackgroundColor(Color.WHITE) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.OPAQUE,
        ).apply {
            screenBrightness = 1f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        svc.getSystemService(WindowManager::class.java).addView(v, lp)
        view = v
        white = true
        // key-on once the white frame is actually on the display.
        v.viewTreeObserver.registerFrameCommitCallback { if (id == round) Link.send(JSONObject().put("t", "key-on").put("id", round)) }
        main.postDelayed({ if (id == round && white) finish(svc, round) }, 1200) // the Mac never saw it

    }

    /** From the Mac: key-seen / key-ok / key-fail for [round]. */
    fun mac(ctx: Context, t: String, round: Int) = main.post {
        android.util.Log.i("CopyCatTap", "grab $round: $t")
        if (id != round) return@post
        val v = view ?: return@post
        when (t) {
            "key-seen" -> {
                v.setBackgroundColor(Color.BLACK)
                white = false
                v.viewTreeObserver.registerFrameCommitCallback { if (id == round) Link.send(JSONObject().put("t", "key-off").put("id", round)) }
                main.postDelayed({ if (id == round) finish(ctx, round) }, 1600)
            }
            "key-ok" -> {
                val send = what
                runCatching { ctx.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)) }
                finish(ctx, round)
                send?.let { thread { it() } }
            }
            else -> finish(ctx, round)
        }
    }

    private fun finish(ctx: Context, round: Int) {
        if (id != round) return
        main.post {
            view?.let { v -> runCatching { Tap.instance?.getSystemService(WindowManager::class.java)?.removeView(v) } }
            view = null
            Tap.instance?.disableSelf()
            off(ctx)
        }
        what = null
        id = -1
    }

    private fun ack(round: Int, why: String) {
        android.util.Log.i("CopyCatTap", "grab $round declined: $why")
        Link.send(JSONObject().put("t", "grab-ack").put("id", round).put("ok", false).put("why", why))
    }

    private fun me(ctx: Context) = ComponentName(ctx, Tap::class.java).flattenToString()

    /** Adds [Tap] to the enabled list (WRITE_SECURE_SETTINGS, granted by Pair over USB) and waits for it to bind. */
    private fun enable(ctx: Context): Tap? {
        Tap.instance?.let { return it }
        val cr = ctx.contentResolver
        val list = others(ctx)
        runCatching {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (list + me(ctx)).joinToString(":"))
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }.onFailure { Link.error = "Tap to send needs a permission, pair again over USB"; return null }
        repeat(100) { Tap.instance?.let { return it }; Thread.sleep(20) }
        return null
    }

    private fun others(ctx: Context) = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        .orEmpty().split(':').filter { it.isNotEmpty() && !it.equals(me(ctx), true) && !it.equals("${ctx.packageName}/.Tap", true) }

    /** Takes [Tap] off the enabled list (also at service start, in case the app died mid-tap). Other services stay. */
    fun off(ctx: Context) {
        val now = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val rest = others(ctx).joinToString(":")
        if (now != rest) runCatching { Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rest) }
    }
}

/**
 * A document open in a viewer, found by the name it shows near the top ("L26" in Samsung Notes' PDF reader for
 * Download/L26.pdf), via the media index. Needs "All files access" (Pair over USB grants it); without it nothing is
 * found and the tap sends a screenshot. Cut down from TapDrop's FileFinder.
 */
object Docs {
    // Viewers whose title is the file name without its extension. Elsewhere only a full "name.pdf" on screen counts.
    private val viewers = setOf(
        "com.samsung.android.app.notes", "com.sec.android.app.myfiles", "com.google.android.apps.docs",
        "com.google.android.apps.pdfviewer", "com.google.android.apps.nbu.files", "com.google.android.documentsui",
        "com.adobe.reader", "com.microsoft.office.officehubrow", "com.microsoft.office.word", "com.microsoft.office.excel",
        "com.microsoft.office.powerpoint", "cn.wps.moffice_eng", "com.flyersoft.moonreader", "com.paperknife.app",
    )
    private val docExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "txt", "md",
        "csv", "epub", "zip", "rar", "7z")
    private val uiWords = setOf("navigate up", "more options", "back", "share", "search", "edit", "done", "close", "menu",
        "pdf reader", "add to note", "note assist", "print", "download", "save", "delete", "details", "open with")
    private val fileName = Regex("^[^/\\\\\n]{1,200}\\.([A-Za-z0-9]{1,8})$")

    fun onScreen(svc: Tap, pkg: String): Pair<android.net.Uri, String>? {
        val root = svc.rootInActiveWindow ?: return null
        val top = svc.resources.displayMetrics.heightPixels * 0.22
        val texts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 25 || texts.size > 40) return
            val r = android.graphics.Rect().also(n::getBoundsInScreen)
            if (r.top < top) listOfNotNull(n.text, n.contentDescription).forEach { texts += it.toString().trim() }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        val titled = pkg in viewers
        return texts.distinct()
            .filter { t -> t.length in 2..160 && t.count(Char::isLetterOrDigit) >= 2 && t.lowercase() !in uiWords && "://" !in t }
            .firstNotNullOfOrNull { t ->
                val m = fileName.matchEntire(t)
                when {
                    m != null && m.groupValues[1].lowercase() in docExt -> find(svc, t, exact = true)
                    titled -> find(svc, t, exact = false)
                    else -> null
                }
            }
    }

    /** Newest file named exactly [name], or (exact = false) [name] plus a document extension. */
    private fun find(ctx: android.content.Context, name: String, exact: Boolean): Pair<android.net.Uri, String>? = runCatching {
        val esc = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val args = android.os.Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                if (exact) "_display_name = ?" else "_display_name LIKE ? ESCAPE '\\'")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(if (exact) name else "$esc.%"))
            putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf("date_modified"))
            putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION, android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 20)
        }
        val files = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)
        ctx.contentResolver.query(files, arrayOf("_id", "_display_name"), args, null)?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(1) ?: continue
                // LIKE ignores case and matches "L26.old.pdf"; insist on exactly the title plus one document extension.
                if (!exact && !(n.substringBeforeLast('.').equals(name, true) && n.substringAfterLast('.', "").lowercase() in docExt)) continue
                return@runCatching android.content.ContentUris.withAppendedId(files, c.getLong(0)) to n
            }
            null
        }
    }.getOrNull()
}

/**
 * The photo open in a gallery: the screenshot, cropped to where each recent photo would sit fitted to the screen,
 * compared by difference hash (64 bits) against that photo's thumbnail. Cut way down from TapDrop's MediaMatcher.
 * only the 60 newest photos and only unzoomed views; older or zoomed ones send a screenshot as before.
 * Add TapDrop's date-on-screen hint if older photos matter.
 */
object Photos {
    val viewers = setOf("com.sec.android.gallery3d", "com.google.android.apps.photos", "com.google.android.apps.nbu.files",
        "com.sec.android.app.myfiles", "org.fossify.gallery")
    // Of 64. Measured on one Gallery screen against the 40 newest photos: right photo 3-4, nearest wrong one 9.
    private const val MAX_BITS = 6

    fun onScreen(ctx: Context, screen: Bitmap): Pair<android.net.Uri, String>? = runCatching {
        val cr = ctx.contentResolver
        val images = android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)
        val args = android.os.Bundle().apply {
            putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf("date_modified"))
            putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION, android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 60)
        }
        var best: Triple<Int, android.net.Uri, String>? = null
        val t0 = System.currentTimeMillis()
        cr.query(images, arrayOf("_id", "_display_name", "orientation", "width", "height"), args, null)?.use { c ->
            while (c.moveToNext() && (best?.first ?: 64) > 3) {
                val uri = android.content.ContentUris.withAppendedId(images, c.getLong(0))
                val raw = runCatching { cr.loadThumbnail(uri, android.util.Size(128, 128), null) }.getOrNull() ?: continue
                // Camera photos are stored sideways with an orientation tag; this phone's thumbnails come back sideways
                // too, so turn any thumbnail still shaped like the stored (unturned) image.
                val deg = c.getInt(2)
                val th = if (deg % 180 == 90 && c.getInt(3) != c.getInt(4) && (raw.width > raw.height) == (c.getInt(3) > c.getInt(4)))
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true)
                else raw
                val d = java.lang.Long.bitCount(hash(th) xor hash(fitted(screen, th.width, th.height)))
                if (d < (best?.first ?: 64)) best = Triple(d, uri, c.getString(1) ?: "photo.jpg")
            }
        }
        android.util.Log.i("CopyCatTap", "photo: best ${best?.third} at ${best?.first} bits (need <= $MAX_BITS), ${System.currentTimeMillis() - t0} ms")
        best?.takeIf { it.first <= MAX_BITS }?.let { it.second to it.third }
    }.getOrNull()

    /** The part of [screen] a w×h photo fills when fitted, centred, to the whole screen (how galleries open it). */
    private fun fitted(screen: Bitmap, w: Int, h: Int): Bitmap {
        val k = minOf(screen.width / w.toFloat(), screen.height / h.toFloat())
        val cw = (w * k).toInt().coerceIn(1, screen.width)
        val ch = (h * k).toInt().coerceIn(1, screen.height)
        return Bitmap.createBitmap(screen, (screen.width - cw) / 2, (screen.height - ch) / 2, cw, ch)
    }

    /**
     * dHash: 9×8 grey, one bit per left/right brightness step. Shrunk by halving (each step averages 2×2 pixels), since
     * one big bilinear step skips most pixels and garbles text (a menu photo scored 17 against itself that way).
     */
    private fun hash(b: Bitmap): Long {
        var small = b
        while (small.width > 18 || small.height > 16)
            small = Bitmap.createScaledBitmap(small, maxOf(9, small.width / 2), maxOf(8, small.height / 2), true)
        small = Bitmap.createScaledBitmap(small, 9, 8, true)
        var h = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            fun grey(px: Int) = Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114
            h = h shl 1 or (if (grey(small.getPixel(x, y)) > grey(small.getPixel(x + 1, y))) 1L else 0L)
        }
        return h
    }
}
