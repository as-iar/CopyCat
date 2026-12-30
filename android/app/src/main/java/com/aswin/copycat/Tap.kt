package com.aswin.copycat

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import kotlin.math.roundToInt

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
 * A Mac's screen leans back, so a phone pressed on its notch leans face-down; a phone you're looking at leans face-up.
 * [z] is m/s². -1 means the lid must be ~6° past upright. Real taps declined ("facing up" in the Mac's log): raise it.
 */
internal fun facesNotch(z: Float) = z < -1f

/**
 * Phone side of the light key (the Mac's Notch.swift has the other half):
 * grab → (screen on, unlocked, facing the notch) → switch [Tap] on → screenshot + page address →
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
            val bars = if (pkg in Photos.viewers) Photos.betweenBars(svc) else null
            val photo = if (bmp != null && pkg in Photos.viewers) java.util.concurrent.FutureTask { Photos.onScreen(svc, bmp, bars) }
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
     * Before any light: the phone is on, unlocked, and its screen faces away from you. The Mac only knows its notch got
     * dark, which a passing hand does too. No proximity check: the S24's sensor only sits under the top centre and
     * read "far" on every real tap.
     */
    private fun gate(ctx: Context): String? {
        if (!ctx.getSystemService(PowerManager::class.java).isInteractive) return "screen-off"
        if (ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "locked"
        val z = tilt(ctx) ?: return "no-tilt"
        android.util.Log.i("CopyCatTap", "tilt %.1f".format(Locale.US, z))
        return if (facesNotch(z)) null else "facing up, tilt %.1f".format(Locale.US, z)
    }

    /** Gravity along the screen's normal: 9.8 lying face up, 0 upright, negative once the screen leans face-down. */
    private fun tilt(ctx: Context): Float? {
        val sm = ctx.getSystemService(SensorManager::class.java)
        val z = java.util.Collections.synchronizedList(mutableListOf<Float>())
        val done = CountDownLatch(5) // ~0.1 s of readings, so one jolt doesn't decide
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { z += e.values[2]; done.countDown() }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(l, sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_GAME, main)
        val ok = done.await(1, TimeUnit.SECONDS)
        sm.unregisterListener(l)
        return if (ok) synchronized(z) { z.average().toFloat() } else null
    }

    /** adb-only check of [gate], lights nothing: see PhotoTest. */
    fun testGate(ctx: Context) = thread { android.util.Log.i("CopyCatTap", "gate: ${gate(ctx.applicationContext) ?: "would light up"}") }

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
 * The photo open in a gallery, from the whole library. Every photo is kept in an index on disk as a 16×16 colour grid
 * (from its thumbnail); the screenshot, cropped to where a photo of each shape would sit fitted to the screen, is
 * shrunk the same way and the best correlation wins. Built once in the background (~7000 photos: about a minute),
 * then only new photos. unzoomed views only; a zoomed photo sends a screenshot.
 */
object Photos {
    val viewers = setOf("com.sec.android.gallery3d", "com.google.android.apps.photos", "com.google.android.apps.nbu.files",
        "com.sec.android.app.myfiles", "org.fossify.gallery")
    // Correlation (1 = identical). Logged on every tap so both can be tuned.
    private const val MIN_R = 0.96 // 20 photos: right one 0.977-0.999, best wrong one 0.959
    private const val MARGIN = 0.03 // the runner-up must be this much lower, unless it's a copy of the same picture
    private const val N = 16

    class Entry(val modified: Long, val w: Int, val h: Int, val grid: FloatArray, val name: String)
    private var index: HashMap<Long, Entry>? = null
    private val images get() = android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)

    /** Brings the index up to date: adds photos it hasn't seen (or that changed), drops deleted ones, saves. */
    @Synchronized fun update(ctx: Context): HashMap<Long, Entry> {
        val file = java.io.File(ctx.filesDir, "photos8.idx")
        val idx = index ?: HashMap<Long, Entry>().also { m ->
            (1..7).map { "photos${if (it == 1) "" else it}.idx" }.forEach { java.io.File(ctx.filesDir, it).delete() } // older formats
            runCatching { java.io.DataInputStream(file.inputStream().buffered()).use { d ->
                repeat(d.readInt()) {
                    val id = d.readLong(); val mod = d.readLong(); val w = d.readInt(); val h = d.readInt()
                    m[id] = Entry(mod, w, h, FloatArray(3 * N * N) { (d.readByte().toInt() and 0xff).toFloat() }, d.readUTF())
                }
            } }
        }
        index = idx
        val cr = ctx.contentResolver
        val seen = HashSet<Long>()
        var added = 0
        cr.query(images, arrayOf("_id", "date_modified", "_display_name"), null, null, "date_modified DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                seen += id
                if (idx[id]?.modified == c.getLong(1)) continue
                val uri = android.content.ContentUris.withAppendedId(images, id)
                // The provider's thumbnails come back upright (orientation tag applied) with the photo's own shape.
                // 128 gets Samsung's blurry 96 px thumbnail; some photos (WhatsApp's) only have that one, so decode those.
                val th = runCatching { cr.loadThumbnail(uri, android.util.Size(256, 256), null) }.getOrNull()
                    ?.takeIf { maxOf(it.width, it.height) >= 200 }
                    ?: runCatching { android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(cr, uri)) { d, info, _ ->
                        d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 256))
                        d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    } }.getOrNull() ?: continue
                idx[id] = Entry(c.getLong(1), th.width, th.height, grid(th), c.getString(2) ?: "photo.jpg")
                if (++added % 500 == 0) save(file, idx)
            }
        }
        val gone = idx.keys.retainAll(seen)
        if (added > 0 || gone) save(file, idx)
        if (added > 0) android.util.Log.i("CopyCatTap", "photo index: +$added, ${idx.size} photos")
        return idx
    }

    private fun save(file: java.io.File, idx: Map<Long, Entry>) {
        val tmp = java.io.File(file.path + ".tmp")
        java.io.DataOutputStream(tmp.outputStream().buffered()).use { d ->
            d.writeInt(idx.size)
            idx.forEach { (id, e) ->
                d.writeLong(id); d.writeLong(e.modified); d.writeInt(e.w); d.writeInt(e.h)
                e.grid.forEach { d.writeByte(it.toInt().coerceIn(0, 255)) }
                d.writeUTF(e.name)
            }
        }
        tmp.renameTo(file)
    }

    /**
     * While Samsung Gallery shows its buttons, a photo taller than the gap between them is fitted into that gap, not the
     * screen. Its top and bottom in pixels; null with the buttons hidden, or in another app.
     */
    fun betweenBars(svc: Tap): IntRange? {
        val root = svc.rootInActiveWindow ?: return null
        fun box(id: String) = root.findAccessibilityNodeInfosByViewId("com.sec.android.gallery3d:id/$id")
            ?.firstOrNull { it.isVisibleToUser }?.let { n -> android.graphics.Rect().also(n::getBoundsInScreen) }
        val top = box("toolbar")?.bottom ?: return null
        val bottom = box("bottom_control")?.top ?: return null
        return if (bottom - top > 200) top..bottom else null
    }

    fun onScreen(ctx: Context, shot: Bitmap, bars: IntRange? = null): Pair<android.net.Uri, String>? = runCatching {
        val t0 = System.currentTimeMillis()
        val idx = update(ctx)
        // Shortlist on a small copy of the screen (hundreds of crop sizes, each cheap), then rescore the top 20 on a
        // sharper one: text-heavy photos (a menu) score 0.96 at 135 px wide and 0.98 at 540.
        fun scorer(src: Bitmap): (Entry) -> Double {
            val crops = HashMap<android.graphics.Rect, FloatArray>() // one screen grid per crop, not per photo
            val k = src.height / shot.height.toFloat()
            val areas = listOfNotNull(0 to src.height, bars?.let { (it.first * k).roundToInt() to (it.last * k).roundToInt() })
            return { e ->
                areas.maxOf { (top, bottom) ->
                    val f = minOf(src.width / e.w.toFloat(), (bottom - top) / e.h.toFloat())
                    val w = (e.w * f).toInt().coerceIn(1, src.width); val h = (e.h * f).toInt().coerceIn(1, bottom - top)
                    val x = (src.width - w) / 2; val y = top + (bottom - top - h) / 2
                    corr(crops.getOrPut(android.graphics.Rect(x, y, x + w, y + h)) { grid(Bitmap.createBitmap(src, x, y, w, h)) }, e.grid)
                }
            }
        }
        val rough = scorer(halve(shot, 150, 350))
        val sharp = scorer(halve(shot, 600, 1300))
        val ranked = idx.entries.map { it to rough(it.value) }.sortedByDescending { it.second }.take(20)
            .map { (en, _) -> Triple(sharp(en.value), en.key, en.value) }.sortedByDescending { it.first }.take(2)
        val (best, next) = ranked.getOrNull(0) to ranked.getOrNull(1)
        android.util.Log.i("CopyCatTap", "photo: best ${best?.third?.name} at %.3f, next ${next?.third?.name} at %.3f (need >= $MIN_R, margin $MARGIN), ${idx.size} photos, ${System.currentTimeMillis() - t0} ms"
            .format(best?.first ?: 0.0, next?.first ?: 0.0))
        val copy = best != null && next != null && corr(best.third.grid, next.third.grid) >= 0.98
        best?.takeIf { it.first >= MIN_R && (next == null || copy || it.first - next.first >= MARGIN) }
            ?.let { android.content.ContentUris.withAppendedId(images, it.second) to it.third.name }
    }.onFailure { android.util.Log.w("CopyCatTap", "photo match failed", it) }.getOrNull()

    private fun grid(b: Bitmap): FloatArray {
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        return grid(px, b.width, b.height)
    }

    /**
     * N×N cells of red, green and blue (colour tells two pages of text apart), each the exact average of its box of
     * pixels: Android's own scaling skips pixels and garbles text. A pixel on the line between two cells counts for
     * each by its share: a long screenshot's thumbnail is ~30 px wide, and whole pixels made its cells uneven (0.94).
     */
    internal fun grid(px: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(3 * N * N)
        val cw = w / N.toFloat(); val ch = h / N.toFloat()
        for (j in 0 until N) for (i in 0 until N) {
            val x0 = i * cw; val x1 = x0 + cw; val y0 = j * ch; val y1 = y0 + ch
            var r = 0f; var g = 0f; var b = 0f; var sum = 0f
            for (y in y0.toInt() until minOf(h, kotlin.math.ceil(y1).toInt())) {
                val wy = minOf(y1, y + 1f) - maxOf(y0, y.toFloat())
                for (x in x0.toInt() until minOf(w, kotlin.math.ceil(x1).toInt())) {
                    val k = wy * (minOf(x1, x + 1f) - maxOf(x0, x.toFloat()))
                    val p = px[y * w + x]
                    r += k * (p shr 16 and 255); g += k * (p shr 8 and 255); b += k * (p and 255); sum += k
                }
            }
            val c = j * N + i
            out[c] = r / sum; out[N * N + c] = g / sum; out[2 * N * N + c] = b / sum
        }
        return out
    }

    /** Pearson correlation: ignores overall brightness and contrast; flat areas count for little. */
    internal fun corr(a: FloatArray, b: FloatArray): Double {
        val ma = a.average(); val mb = b.average()
        var ab = 0.0; var aa = 0.0; var bb = 0.0
        for (i in a.indices) { val x = a[i] - ma; val y = b[i] - mb; ab += x * y; aa += x * x; bb += y * y }
        return if (aa == 0.0 || bb == 0.0) 0.0 else ab / kotlin.math.sqrt(aa * bb)
    }

    /** Halves (exact 2×2 averages when sizes are even, as screens are) until within w×h. */
    private fun halve(b: Bitmap, w: Int, h: Int): Bitmap {
        var s = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        while (s.width > w || s.height > h) s = Bitmap.createScaledBitmap(s, maxOf(N, s.width / 2), maxOf(N, s.height / 2), true)
        return s
    }

    /** Test hook (adb, see PhotoTest): matches a saved screenshot as if it had just been taken. */
    fun test(ctx: Context, path: String, bars: IntRange?) = thread { onScreen(ctx, android.graphics.BitmapFactory.decodeFile(path), bars) }
}

/** adb-only (DUMP): `am broadcast -n com.aswin.copycat/.PhotoTest --es f /sdcard/x.png`; result in logcat CopyCatTap.
 *  `--ei top 277 --ei bottom 2000` adds the gap between Gallery's buttons.
 *  Without `f` it reports whether a tap would light the screen the way the phone is held now. */
class PhotoTest : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) { i.getStringExtra("f")?.let { Photos.test(ctx, it, if (i.hasExtra("top")) i.getIntExtra("top", 0)..i.getIntExtra("bottom", 0) else null) } ?: Tapper.testGate(ctx) }
}
