package com.aswin.copycat

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pair(intent)
        Link.init(this)
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        startForegroundService(Intent(this, SyncService::class.java).putExtra("app", true)) // "app": no reminder, we're about to ask
        Link.watch(this) // first launch after a reboot: Android shows "Allow one-time access"
        // After an update or force-stop the system can be slow to reconnect the notification listener.
        runCatching { android.service.notification.NotificationListenerService.requestRebind(android.content.ComponentName(this, Notifs::class.java)) }
        setContent { CatTheme { App() } }
    }

    override fun onNewIntent(intent: Intent) { // "Auto-send off · tap to turn on" while the app is already open
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("auto", false)) Link.watch(this, retry = true)
    }

    /** The Mac runs `am start -n …/.Pair --es key <hex> --es host <ip>` over USB; only adb can reach that alias. */
    private fun pair(i: Intent) {
        if (i.component?.className?.endsWith(".Pair") != true) return
        val key = i.getStringExtra("key")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return
        Link.prefs(this).edit().putString("key", key).putString("host", i.getStringExtra("host")).apply()
        Toast.makeText(this, "Paired with your Mac", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun App() {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }

    Column(
        Modifier.fillMaxSize().grain().systemBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Tag("CopyCat", Modifier.padding(top = 8.dp), bg = P.accent, fg = INK, size = 22)

        Column(Modifier.fillMaxWidth().card(22.dp).padding(18.dp)) {
            Label("Your Mac")
            Text(
                Link.mac ?: if (Link.paired) "Searching…" else "Not paired",
                color = P.text, fontFamily = Display, fontSize = 30.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    Link.connected -> Chip("Linked", P.greenBg, P.green)
                    Link.paired -> Chip("Offline", P.redBg, P.red)
                    else -> Chip("Unpaired", P.chip, P.muted)
                }
                if (Link.auto) Chip("Auto-send", P.greenBg, P.green)
                else Chip("Manual", P.chip, P.muted, Modifier.clickable { Link.watch(ctx, retry = true) })
            }
            Link.error?.let { Spacer(Modifier.height(10.dp)); Text(it, color = P.red, fontSize = 14.sp) }
        }

        val last = Link.last
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).card(22.dp).padding(18.dp)) {
            Label(last?.let { "${if (it.fromMac) "From Mac" else "To Mac"} · ${ago(it.time, now)}" } ?: "Last clip")
            Spacer(Modifier.height(8.dp))
            Text(
                last?.text ?: "Nothing yet. Copy something on either side.",
                Modifier.verticalScroll(rememberScrollState()),
                color = if (last == null) P.muted else P.text, fontFamily = FontFamily.Monospace, fontSize = 15.sp,
            )
        }

        Text(
            if (Link.auto) "Copies go to your Mac by themselves until the phone restarts."
            else "Auto-send is off. Tap MANUAL, then Allow, to turn it on. Needed once after every restart.",
            color = P.muted, fontSize = 14.sp,
        )
        Spacer(Modifier.weight(1f))

        if (Link.phoneRinging) BigButton("STOP RINGING", P.chip, P.text) { Link.ring(ctx, false) }
        else BigButton(if (Link.macRinging) "STOP RINGING MAC" else "RING MAC", P.chip, P.text) {
            if (Link.connected || Link.macRinging) Link.ringMac(!Link.macRinging)
            else Toast.makeText(ctx, "Mac not connected", Toast.LENGTH_SHORT).show()
        }

        Box(
            Modifier.fillMaxWidth().height(60.dp).chunky(P.accent, P.line, P.shadow, 16.dp).clickable {
                val item = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)
                val text = item?.coerceToText(ctx)?.toString()
                val msg = when {
                    text.isNullOrEmpty() -> "Clipboard is empty"
                    Link.sendClip(text, item.htmlText) -> "Sent to Mac"
                    else -> "Mac not connected"
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            },
            contentAlignment = Alignment.Center,
        ) { Text("SEND CLIPBOARD", color = INK, fontFamily = Display, fontSize = 18.sp, letterSpacing = 2.sp) }
    }
}

@Composable
private fun BigButton(text: String, bg: Color, fg: Color, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(52.dp).chunky(bg, P.line, P.shadow, 16.dp).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = fg, fontFamily = Display, fontSize = 16.sp, letterSpacing = 2.sp) }
}

@Composable
private fun Chip(text: String, bg: Color, fg: Color, m: Modifier = Modifier) {
    Text(
        text.uppercase(), m.chunky(bg, P.line, P.shadow, 10.dp, 2.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        color = fg, fontFamily = Display, fontSize = 12.sp, letterSpacing = 1.5.sp,
    )
}

fun ago(t: Long, now: Long): String {
    val m = (now - t) / 60_000
    return when {
        m < 1 -> "just now"
        m < 60 -> "${m}m ago"
        else -> "${m / 60}h ago"
    }
}
