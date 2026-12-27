# CopyCat

Clipboard sync (plain + HTML), notification mirroring, calls, Find Device and phone battery between a Mac and an
Android phone on the same Wi-Fi. The phone app needs Android 14 or later.

<img src="screenshots/mac.png" alt="CopyCat menu on the Mac" height="480"> <img src="screenshots/phone.png" alt="CopyCat on the phone" height="480">

```
 Mac (menu bar app)                          Phone (foreground service)
 NWListener :47820, Bonjour _copycat._tcp  ◄── TCP, found via NSD (last IP cached)
 polls NSPasteboard every 0.5s  ── clip ──►  setPrimaryClip
 setString                      ◄── clip ──  notification tap / tile / share
 ping every 30s                 ── ping ──►
 menu bar "82%"              ◄── bat ───
```

Every line on the wire is `base64(AES-256-GCM(json))`. The key is made on the Mac and handed to the
phone over USB once ("Pair over USB"), so nothing on the Wi-Fi can read or inject clips. Clips marked
as passwords (macOS `ConcealedType`, Android `EXTRA_IS_SENSITIVE`) are not sent.

On the phone's own hotspot Bonjour doesn't reach the Mac, so the phone tries port 47820 on each hotspot address instead.

## Build

```sh
mac/build.sh install                       # → /Applications/CopyCat.app; click Allow on the local-network prompt
cd android && ./gradlew installRelease     # JDK 17; phone plugged in with USB debugging on (~1.5 MB)
```

Then open CopyCat on the phone once, and click **Pair over USB** in the Mac menu bar.

## Phone → Mac: auto-send

Android only lets the focused app read the clipboard. CopyCat uses the KDE Connect trick: every copy
makes ClipboardService log "Denying clipboard access to com.aswin.copycat"; with `READ_LOGS` (granted
by Pair over USB) the app sees that and flashes an invisible activity that reads the clip and closes.

Android 13+ only grants log access one run at a time, so after each reboot the notification says
"Auto-send off · tap to turn on": tap it, then tap **Allow one-time access**. Until then, the
notification's "Send clipboard" button, the "Clip to Mac" tile, and Share → Send to Mac all work.

## Mac → phone: share menu

Right-click a file → Share → **CopyCat** (`mac/Share`, a share extension inside the app) sends it straight to the phone's
Downloads, no device picker. Folders go as a zip. Away from the phone's Wi-Fi, files wait until it's back (the queue is
lost if CopyCat quits). Not in the menu? System Settings → General → Login Items & Extensions → Sharing.

Finder toolbar: hold ⌘ and drag CopyCat from Applications into the toolbar. Click it to send the selected files (nothing
selected: it asks), or drop files on it. The first click asks to let CopyCat control Finder; that's how it reads the selection.

## Notifications, calls, Find Device

- Notifications: the phone's notifications show on the Mac with their buttons and reply box; closing one on
  either side closes it on the other. Channels set to Silent on the phone aren't mirrored. Pair over USB grants
  notification access (Android hides that toggle for sideloaded apps).
- Calls: an incoming call arrives as the dialer's notification, so Answer / Decline / Hang up are its buttons.
  Set CopyCat to "Alerts" in macOS Settings → Notifications so call banners stay until you click. Dial from the
  Mac's "Call from phone" box (needs CALL_PHONE, granted by Pair over USB). Emergency numbers open the phone's
  dialer instead of calling, Android's own rule for third-party apps.
- Find Device: "Ring phone" on the Mac plays the alarm sound at full volume (through silent mode) until Stop on
  either side; the old alarm volume comes back after. "Ring Mac" on the phone does the reverse.
