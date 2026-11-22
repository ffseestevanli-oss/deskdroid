#!/usr/bin/env python3
"""Builds the website's manual page from docs/manual/deskdroid-manual.md.

The same Markdown file is compiled into System Settings › About This Phone
(native/plasma/aboutphone), which shows it in a window, so the website and the
desktop always carry the same manual. Run after editing the manual:

    tools/build-manual.py <gh-pages checkout>/manual.html

Only the Markdown the manual uses is understood: # to ### headings,
paragraphs, - and 1. lists, | tables |, > quotes, ![images](...), [links](...),
**bold**, *italic* and `code`.
"""
import html
import re
import sys
from pathlib import Path

SRC = Path(__file__).resolve().parent.parent / "docs" / "manual" / "deskdroid-manual.md"


def slug(text):
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


def inline(text):
    out = html.escape(text, quote=False)
    out = re.sub(r"`([^`]+)`", r"<code>\1</code>", out)
    out = re.sub(r"!\[([^\]]*)\]\(([^)]+)\)", r'<img src="\2" alt="\1" loading="lazy">', out)
    out = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r'<a href="\2">\1</a>', out)
    out = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", out)
    out = re.sub(r"(?<![*\w])\*([^*]+)\*(?!\*)", r"<i>\1</i>", out)
    return out


def convert(md):
    """Returns (title, intro html, [(chapter title, id, [(sub title, id)], html)])."""
    lines = md.splitlines()
    title = ""
    chapters = []  # [title, id, subs, parts]
    intro = []
    parts = intro
    i = 0

    def para_end(line):
        return (not line.strip() or line.startswith(("#", "- ", "> ", "|", "![")) or re.match(r"\d+\. ", line))

    while i < len(lines):
        line = lines[i]
        if not line.strip():
            i += 1
        elif line.startswith("# "):
            title = line[2:].strip()
            i += 1
        elif line.startswith("## "):
            t = line[3:].strip()
            chapters.append([t, slug(t), [], []])
            parts = chapters[-1][3]
            i += 1
        elif line.startswith("### "):
            t = line[4:].strip()
            cid = (chapters[-1][1] + "-" if chapters else "") + slug(t)
            if chapters:
                chapters[-1][2].append((t, cid))
            parts.append(f'<h3 id="{cid}">{inline(t)}</h3>')
            i += 1
        elif line.startswith("!["):
            m = re.match(r"!\[([^\]]*)\]\(([^)]+)\)", line)
            parts.append(f'<figure><img src="{html.escape(m.group(2))}" alt="{html.escape(m.group(1))}" loading="lazy">'
                         f"<figcaption>{inline(m.group(1))}</figcaption></figure>")
            i += 1
        elif line.startswith("> "):
            quote = []
            while i < len(lines) and lines[i].startswith(">"):
                quote.append(lines[i][1:].strip())
                i += 1
            parts.append(f'<div class="tip">{inline(" ".join(quote))}</div>')
        elif line.startswith("|"):
            rows = []
            while i < len(lines) and lines[i].startswith("|"):
                cells = [c.strip() for c in lines[i].strip().strip("|").split("|")]
                if not all(re.fullmatch(r":?-+:?", c) for c in cells):
                    rows.append(cells)
                i += 1
            head = "".join(f"<th>{inline(c)}</th>" for c in rows[0])
            body = "".join("<tr>" + "".join(f"<td>{inline(c)}</td>" for c in r) + "</tr>" for r in rows[1:])
            parts.append(f'<div class="tbl"><table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table></div>')
        elif line.startswith("- ") or re.match(r"\d+\. ", line):
            ordered = not line.startswith("- ")
            items = []
            while i < len(lines) and (lines[i].startswith("- ") or re.match(r"\d+\. ", lines[i])):
                items.append(re.sub(r"^(- |\d+\. )", "", lines[i]))
                i += 1
                while i < len(lines) and lines[i].startswith("  ") and lines[i].strip():
                    items[-1] += " " + lines[i].strip()
                    i += 1
            tag = "ol" if ordered else "ul"
            parts.append(f"<{tag}>" + "".join(f"<li>{inline(t)}</li>" for t in items) + f"</{tag}>")
        else:
            para = [line.strip()]
            i += 1
            while i < len(lines) and not para_end(lines[i]):
                para.append(lines[i].strip())
                i += 1
            parts.append(f"<p>{inline(' '.join(para))}</p>")
    return title, "\n".join(intro), [(c[0], c[1], c[2], "\n".join(c[3])) for c in chapters]


PAGE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>User Manual · DeskDroid</title>
<meta name="description" content="The DeskDroid user manual: setup, the desktop, gestures, the app drawer and DD Menu, monitors, power profiles, Agora, game controls and troubleshooting.">
<link rel="icon" href="img/logo.png">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Orbitron:wght@600;800&family=Chakra+Petch:wght@400;500;600&family=IBM+Plex+Mono:wght@500&display=swap" rel="stylesheet">
<style>
:root{{
  --bg:#07060b; --bg2:#0e0c15; --card:#13101c; --line:#2a2236;
  --text:#ece8f4; --muted:#a59cb8; --magenta:#990045; --pink:#ff4fd8;
  --r:#FF3B5C; --o:#FF9F1C; --y:#FFE14D; --g:#3DFF8B; --c:#2EC5FF; --v:#8B5CFF;
  --rainbow:linear-gradient(90deg,var(--r),var(--o),var(--y),var(--g),var(--c),var(--v),#FF4FD8);
  --chamfer:polygon(0 0,calc(100% - 18px) 0,100% 18px,100% 100%,18px 100%,0 calc(100% - 18px));
}}
*{{box-sizing:border-box;margin:0;padding:0}}
html{{scroll-behavior:smooth;scroll-padding-top:84px}}
body{{background:var(--bg);color:var(--text);font:400 17px/1.65 "Chakra Petch",system-ui,sans-serif;overflow-x:hidden}}
img{{max-width:100%;height:auto;display:block}}
a{{color:var(--c)}}
h1,h2,h3,.brand{{font-family:Orbitron,"Chakra Petch",sans-serif;letter-spacing:.02em;line-height:1.2}}
.rainbow-line{{height:3px;background:var(--rainbow)}}
.grad{{background:var(--rainbow);-webkit-background-clip:text;background-clip:text;color:transparent}}
nav{{position:sticky;top:0;z-index:20;background:rgba(7,6,11,.86);backdrop-filter:blur(12px);border-bottom:1px solid var(--line)}}
nav .wrap{{max-width:1280px;margin:0 auto;padding:0 24px;display:flex;align-items:center;gap:24px;height:64px}}
.brand{{display:flex;align-items:center;gap:10px;font-weight:800;font-size:18px;text-decoration:none;color:var(--text)}}
.brand img{{width:34px;height:34px}}
.brand span{{color:var(--muted);font-family:"Chakra Petch";font-weight:500;font-size:15px;letter-spacing:0}}
nav .links{{display:flex;gap:22px;margin-left:auto;font-size:15px}}
nav .links a{{text-decoration:none;color:var(--muted)}}
nav .links a:hover{{color:var(--text)}}
.btn{{display:inline-flex;align-items:center;gap:8px;padding:8px 16px;font-size:14px;font-weight:600;text-decoration:none;clip-path:var(--chamfer);background:var(--magenta);color:#fff}}
.btn:hover{{filter:brightness(1.25)}}
.layout{{max-width:1280px;margin:0 auto;padding:0 24px;display:grid;grid-template-columns:270px minmax(0,1fr);gap:56px}}
aside{{position:sticky;top:64px;align-self:start;max-height:calc(100vh - 64px);overflow-y:auto;padding:32px 0 40px;scrollbar-width:thin}}
aside .k{{font-size:12px;letter-spacing:.14em;text-transform:uppercase;color:var(--pink);font-weight:600;margin-bottom:12px}}
aside ol{{list-style:none;counter-reset:ch}}
aside > ol > li{{counter-increment:ch}}
aside a{{display:block;text-decoration:none;color:var(--muted);font-size:15px;padding:5px 10px;border-left:2px solid transparent}}
aside > ol > li > a::before{{content:counter(ch,decimal-leading-zero);font:500 12px "IBM Plex Mono",monospace;color:#5d5270;margin-right:10px}}
aside a:hover{{color:var(--text)}}
aside a.on{{color:var(--text);border-left-color:var(--pink);background:linear-gradient(90deg,rgba(153,0,69,.25),transparent)}}
aside ul{{list-style:none;margin:2px 0 6px 30px}}
aside ul a{{font-size:13.5px;padding:3px 10px}}
main{{padding:48px 0 100px;min-width:0;max-width:820px}}
.hero{{padding-bottom:28px;margin-bottom:12px;border-bottom:1px solid var(--line)}}
.hero .eyebrow{{display:inline-block;font-size:13px;font-weight:600;letter-spacing:.14em;text-transform:uppercase;color:var(--pink);margin-bottom:14px}}
.hero h1{{font-size:clamp(34px,5vw,56px);font-weight:800}}
.hero p{{color:var(--muted);font-size:18.5px;margin-top:16px}}
.hero .meta{{margin-top:18px;display:flex;flex-wrap:wrap;gap:10px}}
.chip{{font-size:13.5px;padding:5px 11px;border:1px solid var(--line);background:var(--bg2);color:var(--muted)}}
section{{padding-top:44px}}
section > h2{{font-size:clamp(24px,3vw,32px);font-weight:800;margin-bottom:16px;display:flex;align-items:baseline;gap:14px}}
section > h2 .n{{font:500 14px "IBM Plex Mono",monospace;color:var(--pink)}}
h3{{font-size:18px;margin:30px 0 10px}}
p{{margin:12px 0}}
main p,main li{{color:#d6d0e2}}
main b{{color:var(--text);font-weight:600}}
ul,ol{{margin:12px 0 12px 22px}}
main li{{margin:6px 0;padding-left:4px}}
main ul li::marker{{color:var(--pink)}}
main ol li::marker{{color:var(--c);font-family:Orbitron;font-size:14px}}
code{{font:500 14px "IBM Plex Mono",monospace;background:var(--bg2);border:1px solid var(--line);padding:1px 6px;color:var(--text);white-space:nowrap}}
.tip{{margin:20px 0;padding:16px 20px;background:var(--card);border-left:3px solid var(--y);clip-path:polygon(0 0,100% 0,100% calc(100% - 14px),calc(100% - 14px) 100%,0 100%);color:#d6d0e2}}
.tbl{{margin:18px 0;overflow-x:auto;border:1px solid var(--line)}}
table{{border-collapse:collapse;width:100%;font-size:15.5px}}
th{{text-align:left;font-family:Orbitron;font-size:12px;letter-spacing:.08em;text-transform:uppercase;color:var(--muted);background:var(--bg2);padding:12px 14px;border-bottom:1px solid var(--line)}}
td{{padding:11px 14px;border-top:1px solid var(--line);vertical-align:top;color:#d6d0e2}}
td:first-child{{color:var(--text);font-weight:500;min-width:150px}}
tr:hover td{{background:rgba(255,255,255,.02)}}
figure{{margin:24px auto;max-width:300px;background:#000;border:3px solid var(--line);border-radius:28px;padding:8px;box-shadow:0 24px 60px rgba(153,0,69,.3)}}
figure img{{border-radius:20px}}
figcaption{{text-align:center;font-size:13px;color:var(--muted);padding:8px 4px 2px}}
footer{{border-top:1px solid var(--line);padding:36px 24px 56px;color:var(--muted);font-size:14px;text-align:center}}
#menu-btn{{display:none}}
@media (max-width:980px){{
  .layout{{grid-template-columns:1fr;gap:0}}
  aside{{position:fixed;inset:64px 0 0 0;max-height:none;background:rgba(7,6,11,.97);z-index:15;padding:24px;display:none}}
  aside.open{{display:block}}
  #menu-btn{{display:inline-flex;margin-left:auto;background:var(--card);box-shadow:inset 0 0 0 1px var(--line)}}
  nav .links{{display:none}}
  nav .btn.get{{display:none}}
}}
</style>
</head>
<body>
<div class="rainbow-line"></div>
<nav>
  <div class="wrap">
    <a class="brand" href="index.html"><img src="img/logo.png" alt="">DeskDroid <span>Manual</span></a>
    <div class="links">
      <a href="index.html">Home</a>
      <a href="index.html#feats">Feats</a>
      <a href="index.html#touch">Touch</a>
      <a href="index.html#games">Games</a>
    </div>
    <a class="btn get" href="https://github.com/ffseestevanli-oss/deskdroid/releases/latest">Get the alpha</a>
    <button class="btn" id="menu-btn" type="button" aria-controls="toc" aria-expanded="false">Contents</button>
  </div>
</nav>
<div class="layout">
  <aside id="toc">
    <div class="k">Contents</div>
    <ol>
{toc}
    </ol>
  </aside>
  <main>
    <header class="hero">
      <span class="eyebrow">User manual</span>
      <h1>{title_html}</h1>
      {intro}
      <div class="meta"><span class="chip">{chapters} chapters</span><span class="chip">Also in System Settings › About This Phone</span></div>
    </header>
{body}
  </main>
</div>
<div class="rainbow-line"></div>
<footer>DeskDroid is free software under GPL-3.0. Not affiliated with KDE, Mozilla, Valve or Discord. · <a href="index.html">Back to the home page</a></footer>
<script>
(function(){{
  var links=[].slice.call(document.querySelectorAll('aside > ol > li > a'));
  var secs=links.map(function(a){{return document.getElementById(a.getAttribute('href').slice(1));}});
  function spy(){{
    var y=window.scrollY+120,cur=0;
    secs.forEach(function(s,i){{if(s&&s.offsetTop<=y)cur=i;}});
    links.forEach(function(a,i){{a.classList.toggle('on',i===cur);}});
  }}
  window.addEventListener('scroll',spy,{{passive:true}});spy();
  var btn=document.getElementById('menu-btn'),toc=document.getElementById('toc');
  btn.addEventListener('click',function(){{var o=toc.classList.toggle('open');btn.setAttribute('aria-expanded',o);}});
  toc.addEventListener('click',function(e){{if(e.target.tagName==='A'){{toc.classList.remove('open');btn.setAttribute('aria-expanded',false);}}}});
}})();
</script>
</body>
</html>
"""


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    title, intro, chapters = convert(SRC.read_text(encoding="utf-8"))
    toc, body = [], []
    for n, (t, cid, subs, content) in enumerate(chapters, 1):
        sub = "".join(f'<li><a href="#{sid}">{inline(st)}</a></li>' for st, sid in subs)
        toc.append(f'      <li><a href="#{cid}">{inline(t)}</a>' + (f"<ul>{sub}</ul>" if sub else "") + "</li>")
        body.append(f'    <section id="{cid}">\n      <h2><span class="n">{n:02d}</span>{inline(t)}</h2>\n{content}\n    </section>')
    words = title.split()
    title_html = html.escape(" ".join(words[:-1])) + f' <span class="grad">{html.escape(words[-1])}</span>' if len(words) > 1 else html.escape(title)
    out = PAGE.format(toc="\n".join(toc), title_html=title_html, intro=intro, chapters=len(chapters), body="\n".join(body))
    Path(sys.argv[1]).write_text(out, encoding="utf-8")
    print(f"{sys.argv[1]}: {len(chapters)} chapters")


if __name__ == "__main__":
    main()
