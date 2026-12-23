"""DeskDroid Sober's pass over the generated files (sober.sh): the colours some
generators write as literals (Party's tinted near-blacks, magentas, the
splash's rainbow, the close button's reds) become Graphite's, and Party's names
become Sober's. Text files and .svgz (gzipped SVG) only."""
import gzip, os, re, sys

HEX = {
    # near-blacks with Party's violet tint -> Graphite's neutral greys
    "07070D": "141416", "0A0A12": "18181A", "0B0B14": "18181B", "0C0C16": "1A1A1D", "0D0D16": "1C1C1F",
    "0F0F1A": "1D1D20", "10101B": "1F1F22", "11111C": "1F1F22", "12121E": "232326", "14141F": "232326",
    "14142A": "24282E", "16162A": "26262A", "161624": "262629", "18182A": "28282C", "1A0F22": "2A3340",
    "1A0D14": "2A2324", "1E1E2E": "2E2E33", "22223A": "303036", "262638": "2E2E33", "2A2A3D": "36363C",
    "2E2E44": "3A3A40", "30304A": "3C3C42", "34344C": "404046", "3A3A52": "46464D", "4A4A66": "5A5A62",
    "8A8AA6": "8A8A92", "A6A6C0": "9A9AA2", "C9C9DC": "C8C8CD", "F2F2F7": "E8E8EA",
    # magentas -> steel blue
    "990045": "3E5675", "B8105A": "4A6588", "FF4D94": "8FA9C9", "3A1028": "2A3340", "3A1D40": "34404F",
    "2A1030": "232A33", "5A1A48": "4A5A70", "5A0A30": "33455C", "F0C4D8": "D0DAE6", "FF8FB8": "B7C8DC",
    "FF2E8A": "5F7EA3", "B08AC0": "A0B0C4",
    # the splash's rainbow -> light steel to the accent
    "FF3B5C": "B7C8DC", "FF9F1C": "A6BBD3", "FFE14D": "97AFCB", "3DFF8B": "8FA9C9", "2EC5FF": "7F9BBE",
    "8B5CFF": "6F8DB2", "FF4FD8": "5F7EA3",
    # the close button's and the terminal's brighter colours -> Graphite's muted ones
    "FF6B82": "D98585", "FF8A9C": "E29A9A", "B3203D": "A65454", "7A1F33": "5A3434", "F2C4CC": "E6CCCC",
    "2A0F18": "2A2020", "7DFFB0": "9FC29F", "FFEB85": "D6BD88", "7AD8FF": "A9BFD9", "9CF5EF": "A3C7C7",
    "5EE7E0": "7FA7A7",
}
# The same colours as KDE writes them (r,g,b), for .colors and Konsole files.
RGB = {",".join(str(int(k[i:i + 2], 16)) for i in (0, 2, 4)): ",".join(str(int(v[i:i + 2], 16)) for i in (0, 2, 4))
       for k, v in HEX.items()}
NAMES = [
    ("org.deskdroid.ddparty.glass", "org.deskdroid.sober.glass"), ("dd-party-glass", "sober-glass"),
    ("DDPartyGlass", "SoberGlass"), ("DD Party Glass", "DeskDroid Sober"), ("DD-Party", "DD-Sober"),
    ("ColorScheme=DDParty", "ColorScheme=SoberGlass"),
    ("DeskDroid's party look: chamfered, rainbow-coded icons", "DeskDroid Sober: chamfered icons in one steel-blue accent"),
    ("Name=DD Party", "Name=DeskDroid Sober"),
]
hexre = re.compile(r"#(" + "|".join(HEX) + r")\b", re.I)
rgbre = re.compile(r"(?<![\d,])(" + "|".join(re.escape(k) for k in RGB) + r")(?![\d,])")


def fix(t):
    t = hexre.sub(lambda m: "#" + HEX[m.group(1).upper()], t)
    t = rgbre.sub(lambda m: RGB[m.group(1)], t)
    for a, b in NAMES:
        t = t.replace(a, b)
    return t


for root, _, files in os.walk(sys.argv[1]):
    for f in files:
        p = os.path.join(root, f)
        if os.path.islink(p):
            continue
        if f.endswith(".svgz"):
            t = gzip.decompress(open(p, "rb").read()).decode()
            open(p, "wb").write(gzip.compress(fix(t).encode(), mtime=0))
        elif f.endswith((".svg", ".colors", ".colorscheme", ".profile", ".json", ".desktop", ".qml", ".theme",
                         "rc", "defaults", ".js")) or f in ("colors", "plasmarc"):
            t = open(p, encoding="utf-8").read()
            n = fix(t)
            if n != t:
                open(p, "w", encoding="utf-8").write(n)
