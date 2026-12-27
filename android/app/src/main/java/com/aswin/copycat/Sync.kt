package com.aswin.copycat

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.TileService
import android.telecom.TelecomManager
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.Writer
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Base64
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

const val PORT = 47820

/** AES-256-GCM, wire format base64(nonce12 ‖ ciphertext ‖ tag16), the same bytes as CryptoKit's `combined`. */
class Crypto(hex: String) {
    private val key = SecretKeySpec(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "AES")

    fun seal(s: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return Base64.getEncoder().encodeToString(iv + c.doFinal(s.toByteArray()))
    }

    fun open(s: String): String {
        val b = Base64.getDecoder().decode(s)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12)) }
        return String(c.doFinal(b, 12, b.size - 12))
    }
}

/** Tries every host at once; the first to accept a connection on [port] wins. */
fun firstOpen(hosts: List<InetAddress>, port: Int, ms: Long = 2000): String? = Selector.open().use { sel ->
    val chans = mutableListOf<SocketChannel>()
    try {
        for (h in hosts) runCatching { // one unreachable host mustn't end the search
            val c = SocketChannel.open().also { chans += it }
            c.configureBlocking(false)
            if (c.connect(InetSocketAddress(h, port))) return h.hostAddress
            c.register(sel, SelectionKey.OP_CONNECT, h)
        }
        val end = System.nanoTime() + ms * 1_000_000
        while (sel.keys().isNotEmpty()) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            sel.select(left)
            for (k in sel.selectedKeys()) {
                if (runCatching { (k.channel() as SocketChannel).finishConnect() }.getOrDefault(false)) return (k.attachment() as InetAddress).hostAddress
                k.cancel() // refused or unreachable
            }
            sel.selectedKeys().clear()
        }
        null
    } finally { chans.forEach { runCatching { it.close() } } }
}

data class Clip(val text: String, val fromMac: Boolean, val time: Long = System.currentTimeMillis())

/** Shared state between the service, the UI and the clip activity (all one process). */
object Link {
    var paired by mutableStateOf(false)
    var connected by mutableStateOf(false)
    var mac by mutableStateOf<String?>(null)
    var last by mutableStateOf<Clip?>(null)
    var error by mutableStateOf<String?>(null)
    var auto by mutableStateOf(false) // log access allowed this boot, so copies go out by themselves
    var phoneRinging by mutableStateOf(false) // Find Device: this phone is ringing
    var macRinging by mutableStateOf(false)

    @Volatile var notifs: Notifs? = null
    private var ringtone: Ringtone? = null
    private var savedVolume = -1

    @Volatile var crypto: Crypto? = null
    @Volatile private var out: Writer? = null
    @Volatile private var lastText: String? = null
    @Volatile private var selfSetAt = 0L
    private var logcat: Process? = null
    private val io = Executors.newSingleThreadExecutor()
    private var sentTs = 0L
    private var seenTs = 0L

    fun init(ctx: Context) {
        val sp = prefs(ctx)
        crypto = sp.getString("key", null)?.let(::Crypto)
        paired = crypto != null
        mac = sp.getString("mac", null)
    }

    fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("link", Context.MODE_PRIVATE)

    /** Every message carries who sent it ("d") and a strictly rising timestamp, so a recorded one can't be replayed. */
    fun send(o: JSONObject) { io.execute { write(o) } }

    private fun write(o: JSONObject) {
        sentTs = maxOf(System.currentTimeMillis(), sentTs + 1)
        o.put("d", "p").put("ts", sentTs)
        runCatching { out?.run { write(crypto!!.seal(o.toString()) + "\n"); flush() } }
    }

    /** Phone → Mac, in 512 KB chunks written one after another on the send thread, so big files don't fill memory. */
    fun sendFile(name: String, input: java.io.InputStream, tap: Boolean = false) {
        val id = System.currentTimeMillis()
        io.execute {
            input.use { s ->
                val buf = ByteArray(512 shl 10)
                var i = 0
                do {
                    val n = s.readNBytes(buf, 0, buf.size)
                    val last = n < buf.size
                    write(JSONObject().put("t", "file").put("id", id).put("n", name).put("i", i++).put("last", last)
                        .put("tap", tap).put("b", Base64.getEncoder().encodeToString(buf.copyOf(n))))
                } while (!last && out != null)
            }
        }
    }

    /** Phone → Mac. Returns false when there is no Mac to send to. */
    fun sendClip(text: String, html: String? = null): Boolean {
        if (!connected) return false
        if (text == lastText) return true
        lastText = text
        last = Clip(text, fromMac = false)
        // 1 MB cap keeps a giant web page copy under the Mac's 8 MB line limit; plain text still goes.
        send(JSONObject().put("t", "clip").put("v", text).apply { if (html != null && html.length < 1_000_000) put("h", html) })
        return true
    }

    fun attach(w: Writer?) { out = w; connected = w != null; if (w != null) error = null }

    fun receive(ctx: Context, line: String) {
        val o = JSONObject(crypto!!.open(line))
        val ts = o.optLong("ts")
        // 60s window assumes both clocks are network-synced; widen if one drifts.
        if (o.optString("d") != "m" || ts <= seenTs || kotlin.math.abs(System.currentTimeMillis() - ts) > 60_000) return
        seenTs = ts
        when (o.getString("t")) {
            "clip" -> {
                val text = o.getString("v")
                lastText = text
                selfSetAt = System.currentTimeMillis()
                val clip = if (o.has("h")) ClipData.newHtmlText("Mac", text, o.getString("h")) else ClipData.newPlainText("Mac", text)
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                last = Clip(text, fromMac = true)
            }
            "ping" -> send(battery(ctx))
            "grab" -> Tapper.grab(ctx, o.getInt("id"))
            "key-seen", "key-ok", "key-fail" -> Tapper.mac(ctx, o.getString("t"), o.getInt("id"))
            "file" -> Inbox.receive(ctx, o)
            "act" -> notifs?.act(o.getString("k"), o.getInt("i"), if (o.has("r")) o.getString("r") else null)
            "dismiss" -> notifs?.cancelNotification(o.getString("k"))
            "ring" -> if (o.getString("who") == "p") ring(ctx, o.getBoolean("v"), tell = false) else macRinging = o.getBoolean("v")
            "dial" -> {
                // Only digits and + * # reach Telecom. Android itself turns a third-party call to an emergency number
                // into the dialer screen instead of calling, so a stray 112 from the Mac can't go out by itself.
                val n = o.getString("n").filter { it.isDigit() || it in "+*#" }
                if (n.length in 3..20) runCatching {
                    ctx.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", n, null), Bundle())
                }.onFailure { error = "Calls from Mac need the phone permission, pair again over USB" }
            }
        }
    }

    /** Find Device. Rings at full alarm volume (gets through silent mode) until stopped from either side. */
    fun ring(ctx: Context, on: Boolean, tell: Boolean = true) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AudioManager::class.java)
        val nm = app.getSystemService(NotificationManager::class.java)
        synchronized(this) {
            ringtone?.stop()
            ringtone = null
            if (on) {
                if (savedVolume < 0) savedVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
                runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
                ringtone = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))?.apply {
                    audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
                    isLooping = true
                    play()
                }
                val stop = PendingIntent.getService(app, 3, Intent(app, SyncService::class.java).setAction("stop-ring"), PendingIntent.FLAG_IMMUTABLE)
                nm.notify(3, Notification.Builder(app, "ring").setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("Your Mac is looking for this phone").setOngoing(true).setContentIntent(stop)
                    .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build())
            } else {
                if (savedVolume >= 0) runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, savedVolume, 0) }
                savedVolume = -1
                nm.cancel(3)
            }
        }
        phoneRinging = on
        if (tell) send(JSONObject().put("t", "ring").put("who", "p").put("v", on))
    }

    fun ringMac(on: Boolean) {
        macRinging = on
        send(JSONObject().put("t", "ring").put("who", "m").put("v", on))
    }

    /**
     * Auto-send. Android only lets the focused app read the clipboard, but every copy makes ClipboardService log
     * "Denying clipboard access to <us>" (our listener asks, and is refused). With READ_LOGS we see that line and flash
     * an invisible activity that has focus for a moment, reads the clip, and closes. Android 13+ only gives log access
     * one run at a time ("Allow one-time access"), and only asks while the app is on screen, so this is started from
     * MainActivity and lasts until the process dies (normally: the next reboot).
     */
    fun watch(ctx: Context, retry: Boolean = false) {
        val app = ctx.applicationContext
        if (auto || app.checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return
        if (logcat?.isAlive == true && !retry) return
        logcat?.destroy()
        val since = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        // ActivityTaskManager is only here as a heartbeat: any system line at all proves access was allowed.
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-v", "brief", "-T", since, "ClipboardService:*", "ActivityTaskManager:*", "*:S"))
        logcat = p
        val me = android.os.Process.myPid().toString()
        val pid = Regex("""\(\s*(\d+)\)""")
        var heard = false
        thread(isDaemon = true) {
            runCatching { p.inputStream.bufferedReader().forEachLine { line ->
                if (!heard) { heard = true; if (error == STUCK) error = null }
                if (!auto && pid.find(line)?.groupValues?.get(1).let { it != null && it != me }) setAuto(app, true)
                // fixed 2s window to skip our own writes from the Mac; widen it if Mac clips ever bounce back.
                if ("Denying clipboard access to ${app.packageName}" in line && System.currentTimeMillis() - selfSetAt > 2000)
                    app.startActivity(Intent(app, ClipActivity::class.java).putExtra("auto", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } } // a retry destroys the old logcat mid-read; that throw must not take the app down
            if (logcat === p) setAuto(app, false)
        }
        // Allowed or denied, our own line comes back. Silence means logd is holding the request: after a soft restart
        // (system_server restarted, kernel didn't) logd keeps a dead link to the consent service until a full reboot.
        android.util.Log.i("ActivityTaskManager", "CopyCat log reader started")
        thread(isDaemon = true) {
            Thread.sleep(10_000) // fixed wait; also fires if the Allow dialog sits open >10s, and clears on Allow
            if (!heard && logcat === p) error = STUCK
        }
    }

    private const val STUCK = "No Allow prompt? Android's log service is stuck. Power the phone off and on, then try again."

    private fun setAuto(ctx: Context, on: Boolean) {
        auto = on
        remind(ctx)
    }

    fun battery(ctx: Context): JSONObject {
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))!!
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return JSONObject().put("t", "bat").put("v", level).put("c", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }
}

class SyncService : Service() {
    private var started = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        listOf("link", "send").forEach(nm::deleteNotificationChannel) // channels from older builds
        // Android insists a foreground service has a notification; a channel born muted (NONE) keeps it out of sight.
        nm.createNotificationChannel(NotificationChannel("bg", "Background connection", NotificationManager.IMPORTANCE_NONE))
        nm.createNotificationChannel(NotificationChannel("remind", "Turn on auto-send", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel("files", "Files from Mac", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel("ring", "Find my phone", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        startForeground(1, Notification.Builder(this, "bg").setSmallIcon(R.drawable.ic_stat).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (intent?.action == "stop-ring") Link.ring(this, false)
        else if (intent?.getBooleanExtra("app", false) != true) remind(this) // boot / restart: say auto-send needs turning on
        if (!started) {
            started = true
            Link.init(this)
            Tapper.off(this) // in case the app died mid-tap with the accessibility service on
            thread(isDaemon = true, priority = Thread.MIN_PRIORITY) { runCatching { Photos.update(this) } } // tap finds the open photo
            getSystemService(ClipboardManager::class.java).addPrimaryClipChangedListener {} // makes the denial log line happen
            thread(isDaemon = true) { connectLoop() }
            discover()
        }
        return START_STICKY
    }

    private fun connectLoop() {
        val sp = Link.prefs(this)
        while (true) {
            // Not saved: the usual Wi-Fi address stays put for when the hotspot goes off.
            val host = (if (Link.crypto != null) runCatching { hotspotMac() }.getOrNull() else null) ?: sp.getString("host", null)
            if (host != null && Link.crypto != null) runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, PORT), 5000)
                    s.soTimeout = 90_000 // Mac pings every 30s; silence means it slept or left the network
                    Link.attach(s.getOutputStream().bufferedWriter())
                    Link.send(Link.battery(this)) // first valid message is what makes the Mac accept this connection
                    s.getInputStream().bufferedReader().forEachLine { Link.receive(this, it) }
                }
            }.onFailure { if (it is javax.crypto.AEADBadTagException) Link.error = "Key mismatch, pair again over USB" }
            Link.attach(null)
            Thread.sleep(5000)
        }
    }

    /** The Mac's address when it's on this phone's own hotspot, where Android's Bonjour search doesn't look. */
    private fun hotspotMac(): String? {
        // Hotspot interface names on the S24 Ultra (swlan0, or ap_br_swlan0 when bridged); other phones may differ.
        val me = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && (it.name.startsWith("swlan") || it.name.startsWith("ap_br_")) }
            .flatMap { it.inetAddresses.asSequence() }.firstOrNull { it is Inet4Address }?.address ?: return null
        // ponytail: assumes a /24 (what Android hands out) and rescans every few seconds while the Mac is away; back off if it costs battery.
        return firstOpen((1..254).filter { it != me[3].toInt() and 255 }.map { InetAddress.getByAddress(byteArrayOf(me[0], me[1], me[2], it.toByte())) }, PORT)
    }

    /** Bonjour finds the Mac when its IP changes; the last address is kept so a restart doesn't need it. */
    private fun discover() {
        val nsd = getSystemService(NsdManager::class.java)
        nsd.discoverServices("_copycat._tcp", NsdManager.PROTOCOL_DNS_SD, object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION") // the replacement callback API is far more code for the same result
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) {
                        val ip = (r.hostAddresses.firstOrNull { it is Inet4Address } ?: r.hostAddresses.firstOrNull() ?: return).hostAddress
                        Link.prefs(this@SyncService).edit().putString("host", ip).putString("mac", r.serviceName).apply()
                        Link.mac = r.serviceName
                    }
                    override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                })
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, e: Int) {}
            override fun onStopDiscoveryFailed(type: String, e: Int) {}
        })
    }

}

/** Only visible while auto-send is off (after a reboot): tap opens the app, which asks for log access. Gone once on. */
fun remind(ctx: Context) {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (Link.auto) return nm.cancel(2)
    val send = PendingIntent.getActivity(ctx, 0, Intent(ctx, ClipActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    nm.notify(2, Notification.Builder(ctx, "remind").setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("Auto-send off · tap to turn on").setContentText("Then tap Allow")
        .setContentIntent(PendingIntent.getActivity(ctx, 1, Intent(ctx, MainActivity::class.java).putExtra("auto", true), PendingIntent.FLAG_IMMUTABLE))
        .addAction(Notification.Action.Builder(null, "Send clipboard", send).build()).build())
}

/** Invisible: reads the clipboard the moment it gets focus (or takes shared text), sends it, and closes. */
class ClipActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val streams = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        when {
            streams.isNotEmpty() && !Link.connected -> toast("Mac not connected")
            streams.isNotEmpty() -> {
                // Opened here, while the share's read grant is ours; the open stream outlives this activity.
                streams.forEach { u -> contentResolver.openInputStream(u)?.let { Link.sendFile(name(u), it) } }
                toast(if (streams.size == 1) "Sending to Mac" else "Sending ${streams.size} files to Mac")
            }
            else -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::send)
        }
        finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val sensitive = clip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true // passwords
        val text = clip?.getItemAt(0)?.coerceToText(this)?.toString()
        when {
            sensitive -> toast("Password not sent")
            text.isNullOrEmpty() -> toast("Clipboard is empty")
            else -> send(text, clip.getItemAt(0).htmlText)
        }
        finish()
    }

    private fun name(u: Uri) = contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: u.lastPathSegment ?: "file"

    private fun send(text: String, html: String? = null) {
        toast(if (Link.sendClip(text, html)) "Sent to Mac" else "Mac not connected")
    }

    private fun toast(msg: String) { // automatic copies stay silent; only taps get feedback
        if (!intent.getBooleanExtra("auto", false)) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) ctx.startForegroundService(Intent(ctx, SyncService::class.java))
    }
}

class SendTile : TileService() {
    override fun onClick() {
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, Intent(this, ClipActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    }
}

/**
 * Mirrors notifications to the Mac, and runs the action or reply picked there. Incoming and ongoing calls come through
 * as the dialer's own notification, so Answer / Decline / Hang up need no phone permissions of ours.
 * Notification access is granted by "Pair over USB".
 */
class Notifs : NotificationListenerService() {
    private val sent = HashMap<String, String>() // key → last payload, so progress-bar style updates aren't resent

    override fun onListenerConnected() { Link.notifs = this }
    override fun onListenerDisconnected() { Link.notifs = null }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        val call = n.category == Notification.CATEGORY_CALL
        // WhatsApp's ringing notification is flagged as a group summary, so calls skip that check.
        if (sbn.packageName == packageName || !call && n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing && !call) return // music, downloads, nav
        // Only notifications minimised on the phone stay off the Mac. Silent (LOW) ones still go: this phone ranks
        // WhatsApp message notifications LOW, and those are the ones that matter most.
        val rank = Ranking()
        if (currentRanking.getRanking(sbn.key, rank) && rank.importance < NotificationManager.IMPORTANCE_LOW) return
        val x = n.extras
        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
        if (title.isEmpty() && text.isEmpty()) return
        val app = runCatching { packageManager.run { getApplicationLabel(getApplicationInfo(sbn.packageName, 0)).toString() } }
            .getOrDefault(sbn.packageName)
        val actions = JSONArray()
        if (telecom(n)) CALL_BUTTONS.forEach { actions.put(JSONObject().put("l", it).put("r", false)) }
        own(n).forEach { actions.put(JSONObject().put("l", label(n, it)).put("r", !it.remoteInputs.isNullOrEmpty())) }
        val o = JSONObject().put("t", "notif").put("k", sbn.key).put("app", app).put("title", title).put("text", text).put("a", actions)
        val body = o.toString()
        if (!Link.connected || sent[sbn.key] == body) return
        sent[sbn.key] = body
        // The sender's picture (WhatsApp contact photo) if it has one, else the app's icon. macOS shows it on the right.
        val pic = runCatching { n.getLargeIcon()?.loadDrawable(this) ?: packageManager.getApplicationIcon(sbn.packageName) }.getOrNull()
        pic?.let { o.put("img", png(it)) }
        Link.send(o)
    }

    /**
     * Samsung's call screen has no usable Answer on its notification, so for its calls the Mac gets these two instead,
     * run through Android's phone service (ANSWER_PHONE_CALLS, granted by Pair over USB). That service can't touch
     * WhatsApp calls, but WhatsApp's own call notification has working Answer / Decline buttons, so those pass through.
     */
    private val CALL_BUTTONS = listOf("Answer", "Hang up")

    // A call notification built with CallStyle (WhatsApp's) names its own answer/decline/hang-up intents; those work.
    private fun telecom(n: Notification) = n.category == Notification.CATEGORY_CALL && CALL_EXTRAS.keys.none { n.callIntent(it) != null }

    private val CALL_EXTRAS = mapOf(
        Notification.EXTRA_ANSWER_INTENT to "Answer",
        Notification.EXTRA_DECLINE_INTENT to "Decline",
        Notification.EXTRA_HANG_UP_INTENT to "Hang up",
    )

    private fun Notification.callIntent(key: String) = extras.getParcelable(key, PendingIntent::class.java)

    /** WhatsApp labels a video call's answer button "Video"; name call buttons by what they do instead. */
    private fun label(n: Notification, a: Notification.Action) =
        CALL_EXTRAS.entries.firstOrNull { n.callIntent(it.key) == a.actionIntent }?.value ?: a.title.toString()

    /** The notification's own buttons, minus call controls that CALL_BUTTONS already covers. */
    private fun own(n: Notification) = n.actions.orEmpty().let { all ->
        if (!telecom(n)) all.toList()
        else all.filter { it.title.toString().lowercase() !in setOf("decline", "reject", "hang up", "end call") }
    }

    /** 96 px PNG, base64: a few KB per notification. */
    private fun png(d: android.graphics.drawable.Drawable): String {
        val b = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 96, 96)
        d.draw(android.graphics.Canvas(b))
        val out = java.io.ByteArrayOutputStream()
        b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sent.remove(sbn.key) != null) Link.send(JSONObject().put("t", "notif-x").put("k", sbn.key))
    }

    /** Runs action [i] of a notification still on the phone, with [reply] typed into it if it's a reply action. */
    fun act(key: String, i: Int, reply: String?) {
        val n = activeNotifications.firstOrNull { it.key == key }?.notification ?: return
        val call = telecom(n)
        if (call && i < CALL_BUTTONS.size) {
            // endCall declines a ringing call and hangs up an active one; acceptRingingCall does nothing if none rings.
            @Suppress("DEPRECATION")
            runCatching { getSystemService(TelecomManager::class.java).run { if (i == 0) acceptRingingCall() else endCall() } }
                .onFailure { Link.error = "Answering from the Mac needs the phone permission, pair again over USB" }
            return
        }
        val a = own(n).getOrNull(if (call) i - CALL_BUTTONS.size else i) ?: return
        val fill = Intent()
        val inputs = a.remoteInputs
        if (reply != null && inputs != null)
            RemoteInput.addResultsToIntent(inputs, fill, Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, reply) } })
        // Lets an action open its app (e.g. Answer opening the call screen); allowed because we hold SYSTEM_ALERT_WINDOW.
        @Suppress("DEPRECATION")
        val opts = ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
        runCatching { a.actionIntent.send(this, 0, fill, null, null, null, opts) }
    }
}

/** Mac → phone files: chunks go straight into Downloads (MediaStore, no storage permission), then a notification opens it. */
object Inbox {
    private val open = HashMap<Long, Pair<Uri, java.io.OutputStream>>()

    fun receive(ctx: Context, o: JSONObject) {
        val id = o.getLong("id")
        val cr = ctx.contentResolver
        if (o.getInt("i") == 0) {
            val v = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, o.getString("n").substringAfterLast('/'))
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return
            open[id] = uri to (cr.openOutputStream(uri) ?: return)
        }
        val (uri, out) = open[id] ?: return
        out.write(Base64.getDecoder().decode(o.getString("b")))
        if (!o.getBoolean("last")) return
        out.close()
        open.remove(id)
        cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, cr.getType(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.getSystemService(NotificationManager::class.java).notify(id.toInt(), Notification.Builder(ctx, "files")
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("From Mac").setContentText(o.getString("n")).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, id.toInt(), view, PendingIntent.FLAG_IMMUTABLE)).build())
    }
}
