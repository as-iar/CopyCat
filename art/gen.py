# One drawing, two outputs: Android vector drawables and the Mac icon SVG. Coordinates are a 108x108 adaptive-icon grid.
HEAD = "M30,50 L32,26 L46,38 Q54,35 62,38 L76,26 L78,50 Q80,76 54,78 Q28,76 30,50 Z"
FACE = [("M45,55 m-3.5,0 a3.5,3.5 0 1,0 7,0 a3.5,3.5 0 1,0 -7,0", "fill"), ("M63,55 m-3.5,0 a3.5,3.5 0 1,0 7,0 a3.5,3.5 0 1,0 -7,0", "fill"),
        ("M51,62 L57,62 L54,66 Z", "fill"), ("M40,64 L29,61 M40,68 L29,70 M68,64 L79,61 M68,68 L79,70", "stroke")]
INK, CREAM, AMBER, PINK = "#1C1915", "#FFFBF2", "#E8A93A", "#DB6596"
# (dx, dy, fill, stroked), the amber copy behind, a hard shadow, then the cat in front
LAYERS = [(-8, -8, AMBER, True), (3, 3, INK, False), (0, 0, CREAM, True)]
G = 'translate(56,58) scale(0.8) translate(-54,-54)'  # shrink into the mask's safe zone, centred

def android():
    v = ['<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">',
         '<group android:translateX="12.8" android:translateY="14.8" android:scaleX="0.8" android:scaleY="0.8">']
    for dx, dy, fill, st in LAYERS:
        v.append(f'<group android:translateX="{dx}" android:translateY="{dy}"><path android:fillColor="{fill}" android:pathData="{HEAD}"'
                 + (f' android:strokeColor="{INK}" android:strokeWidth="3" android:strokeLineJoin="round"' if st else '') + '/></group>')
    for d, kind in FACE:
        v.append(f'<path android:fillColor="{INK}" android:pathData="{d}"/>' if kind == "fill" else
                 f'<path android:strokeColor="{INK}" android:strokeWidth="2" android:strokeLineCap="round" android:pathData="{d}"/>')
    return "\n".join(v + ["</group>", "</vector>"])

def silhouette(color):  # monochrome / notification: the head with the face cut out
    face = " ".join(d for d, k in FACE if k == "fill")
    return (f'<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">'
            f'<group android:translateX="12.8" android:translateY="14.8" android:scaleX="0.8" android:scaleY="0.8">'
            f'<path android:fillColor="{color}" android:fillType="evenOdd" android:pathData="{HEAD} {face}"/></group></vector>')

def mac():
    s = ['<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 1024 1024">',
         f'<rect x="120" y="120" width="804" height="804" rx="180" fill="{INK}"/>',
         f'<rect x="100" y="100" width="804" height="804" rx="180" fill="{PINK}" stroke="{INK}" stroke-width="22"/>',
         f'<g transform="translate(502,512) scale(9.6) translate(-52,-50)">']
    for dx, dy, fill, st in LAYERS:
        s.append(f'<path transform="translate({dx},{dy})" d="{HEAD}" fill="{fill}"' + (f' stroke="{INK}" stroke-width="3" stroke-linejoin="round"' if st else '') + '/>')
    for d, kind in FACE:
        s.append(f'<path d="{d}" fill="{INK}"/>' if kind == "fill" else f'<path d="{d}" stroke="{INK}" stroke-width="2" stroke-linecap="round" fill="none"/>')
    return "\n".join(s + ["</g>", "</svg>"])

res = "../android/app/src/main/res/drawable/"
open(res + "ic_fg.xml", "w").write(android())
open(res + "ic_mono.xml", "w").write(silhouette("#FF000000"))
open(res + "ic_stat.xml", "w").write(silhouette("#FFFFFFFF").replace('android:width="108dp" android:height="108dp"', 'android:width="24dp" android:height="24dp"'))
open("icon.svg", "w").write(mac())
