"""Gera os ícones a partir dos SVGs em marca/ (usa o Edge para desenhar): pc/omc.ico e PNGs."""
import os, subprocess, tempfile
from PIL import Image
raiz = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
edge = r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"

def desenhar(svg):
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as t:
        html, png = os.path.join(t, "i.html"), os.path.join(t, "i.png")
        corpo = open(os.path.join(raiz, "marca", svg), encoding="utf8").read()
        open(html, "w", encoding="utf8").write("<style>body{margin:0}svg{display:block;width:1024px;height:1024px}</style>" + corpo)
        subprocess.run([edge, "--headless=new", "--disable-gpu", "--user-data-dir=" + os.path.join(t, "p"), "--hide-scrollbars",
                        "--default-background-color=00000000", "--window-size=1024,1200", "--screenshot=" + png, "file:///" + html.replace("\\", "/")],
                       check=True, capture_output=True, timeout=40)
        return Image.open(png).convert("RGBA").crop((0, 0, 1024, 1024))

grande, pequeno = desenhar("omc.svg"), desenhar("omc-pequeno.svg")
quadros = [(pequeno if n <= 32 else grande).resize((n, n), Image.LANCZOS) for n in (256, 128, 64, 48, 40, 32, 24, 20, 16)]
quadros[0].save(os.path.join(raiz, "pc", "omc.ico"), sizes=[q.size for q in quadros], append_images=quadros[1:])
grande.resize((512, 512), Image.LANCZOS).save(os.path.join(raiz, "marca", "omc-512.png"), optimize=True)
