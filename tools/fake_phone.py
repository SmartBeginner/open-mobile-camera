"""Celular simulado: fala o mesmo protocolo do app Android, com vídeo gerado pelo ffmpeg.
Uso: python fake_phone.py [--size 1920x1080] [--fps 30] [--codec h264|hevc] [--deny] [--drop-after N] [--imagem ARQUIVO]"""
import argparse, json, math, socket, struct, subprocess, threading, time
ap = argparse.ArgumentParser()
ap.add_argument("--size", default="1920x1080"); ap.add_argument("--fps", type=int, default=30)
ap.add_argument("--codec", default="h264"); ap.add_argument("--port", type=int, default=4848)
ap.add_argument("--discovery", action="store_true", help="responde na rede; o firewall pode perguntar")
ap.add_argument("--deny", action="store_true"); ap.add_argument("--drop-after", type=float, default=0)
ap.add_argument("--video", help="mostra os primeiros segundos deste vídeo")
ap.add_argument("--imagem", help="mostra esta imagem em vez do padrão de teste")
A = ap.parse_args()
R = lambda g, k, l, a, b, s, d, u="", dep="": dict(group=g, key=k, label=l, type="range", min=a, max=b, step=s, **{"def": str(d)}, unit=u, dep=dep, value=str(d))
C = lambda g, k, l, d, o, dep="": dict(group=g, key=k, label=l, type="choice", **{"def": d}, unit="", dep=dep, value=d, options=[list(x) for x in o])
T = lambda g, k, l, d=0: dict(group=g, key=k, label=l, type="toggle", **{"def": str(d)}, unit="", dep="", value=str(d))
O = lambda g, k, l, t, d="", dep="": dict(group=g, key=k, label=l, type=t, **{"def": d}, unit="", dep=dep, value=d)
SCHEMA = [C("Câmera", "camera", "Câmera", "0", [("0", "Traseira 26 mm · automática"), ("0/2", "Traseira 13 mm (ultra-wide) · só esta lente"), ("1", "Frontal 25 mm")]),
  C("Câmera", "resolution", "Resolução", "1920x1080", [("3840x2160", "4K (3840×2160)"), ("1920x1080", "1080p (1920×1080)"), ("1280x720", "720p (1280×720)")]),
  C("Câmera", "fps", "Quadros por segundo", "30", [("60", "60 fps"), ("30", "30 fps"), ("24", "24 fps")]),
  R("Câmera", "bitrate", "Bit-rate", .5, 60, .5, 8, "Mbps"), T("Câmera", "autobitrate", "Reduzir o bit-rate se a rede engasgar", 1),
  C("Câmera", "codec", "Codec", "h264", [("h264", "H.264 (compatível)"), ("hevc", "H.265/HEVC (menos dados)")]), T("Câmera", "mirror", "Espelhar"),
  R("Lente", "zoom", "Zoom", .6, 10, .05, 1, "×"), T("Lente", "autoframe", "Enquadramento automático (segue o rosto)"), R("Lente", "dzoom", "Recorte digital", 1, 5, .05, 1, "×"),
  R("Lente", "panx", "Mover na horizontal", -100, 100, 1, 0, "%", "autoframe=0"), R("Lente", "pany", "Mover na vertical", -100, 100, 1, 0, "%", "autoframe=0"),
  C("Lente", "expo", "Exposição", "auto", [("auto", "Automática"), ("manual", "Manual")]), R("Lente", "iso", "ISO", 50, 3200, 10, 400, "", "expo=manual"),
  R("Cor", "brightness", "Brilho", -100, 100, 1, 0), R("Cor", "contrast", "Contraste", -100, 100, 1, 0), C("Filtros", "filter", "Filtro", "0", [("0", "Nenhum"), ("1", "Preto e branco")]),
  R("Rosto", "smooth", "Suavizar a pele", 0, 100, 1, 0, "%"), C("Fundo", "bg", "Fundo", "off", [("off", "Original"), ("color", "Cor sólida"), ("image", "Imagem")]),
  O("Fundo", "bgcolor", "Cor", "color", "#00B140", "bg=color"), O("Fundo", "bgimage", "Escolher imagem", "image", "", "bg=image"),
  O("Texto", "text", "Texto na imagem", "text"), T("Áudio", "mic", "Enviar o microfone", 1), O("Sistema", "reset", "Restaurar padrões", "button")]

def make():
    fonte = ["-ss", "20", "-i", A.video, "-an", "-vf", f"scale={A.size.replace('x', ':')},fps={A.fps}"] if A.video else ["-loop", "1", "-framerate", str(A.fps), "-i", A.imagem] if A.imagem else ["-f", "lavfi", "-i", f"testsrc2=size={A.size}:rate={A.fps}"]
    enc = ["libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-x264-params", f"aud=1:keyint={A.fps*2}:bframes=0:repeat-headers=1:sliced-threads=0:rc-lookahead=0"] if A.codec == "h264" else \
          ["libx265", "-preset", "ultrafast", "-tune", "zerolatency", "-x265-params", f"aud=1:keyint={A.fps*2}:bframes=0:repeat-headers=1:log-level=error"]
    raw = subprocess.run(["ffmpeg", "-v", "error", *fonte, "-t", "4", "-pix_fmt", "yuv420p", "-b:v", "8M", "-c:v", *enc, "-f", A.codec, "-"], stdout=subprocess.PIPE, check=True).stdout
    # Separa as NALs e junta por delimitador de quadro (AUD).
    pos, i = [], raw.find(b"\0\0\1")
    while i >= 0: pos.append(i); i = raw.find(b"\0\0\1", i + 3)
    nals = [raw[p + 3:(pos[k + 1] if k + 1 < len(pos) else len(raw))].rstrip(b"\0") for k, p in enumerate(pos)]
    kind = (lambda n: n[0] & 31) if A.codec == "h264" else (lambda n: (n[0] >> 1) & 63)
    aud, params, keys = (9, (7, 8), (5,)) if A.codec == "h264" else (35, (32, 33, 34), (19, 20, 21))
    csd, frames = b"", []
    for n in nals:
        t = kind(n)
        if t == aud: frames.append([b"", False]); continue
        if t in params:
            if len(frames) == 1: csd += b"\0\0\0\1" + n
            continue
        frames[-1][0] += b"\0\0\0\1" + n; frames[-1][1] |= t in keys
    return csd, frames

CSD, FRAMES = make()
print(f"pronto: {len(FRAMES)} quadros, {sum(k for _, k in FRAMES)} chaves, csd {len(CSD)} bytes", flush=True)

def serve(s):
    lock, live, start = threading.Lock(), [True], time.time()
    def send(t, data, flags=0, pts=0):
        with lock: s.sendall(struct.pack(">BBHiq", t, flags, 0, len(data), pts) + data)
    J = lambda **o: send(1, json.dumps(o).encode())
    def video():
        n, t0 = 0, time.perf_counter()
        send(2, CSD, int(A.codec == "hevc"))
        try:
            while live[0]:
                d, k = FRAMES[n % len(FRAMES)]
                send(3, d, int(k), n * 1000000 // A.fps)
                if n % A.fps == 0: J(t="stats", fps=A.fps, battery=81, temp=33.5, drops=0)
                n += 1
                if A.drop_after and time.time() - start > A.drop_after: s.shutdown(socket.SHUT_RDWR); return
                time.sleep(max(0, t0 + n / A.fps - time.perf_counter()))
        except OSError: pass
    def audio():
        n, t0 = 0, time.perf_counter()
        try:
            while live[0]:
                send(4, b"".join(struct.pack("<h", int(6000 * math.sin(2 * math.pi * 440 * (n * 960 + i) / 48000))) for i in range(960)))
                n += 1; time.sleep(max(0, t0 + n * .02 - time.perf_counter()))
        except OSError: pass
    f = s.makefile("rb")
    try:
        while True:
            h = f.read(16)
            if len(h) < 16: break
            t, _, _, ln, _ = struct.unpack(">BBHiq", h); d = f.read(ln)
            if t == 7: print("imagem", len(d), flush=True); continue
            o = json.loads(d)
            if o["t"] == "ping": J(t="pong", ts=o["ts"])
            elif o["t"] == "hello":
                print("hello", len(o["id"]), flush=True); J(t="pending"); time.sleep(.5)
                if A.deny: J(t="denied"); break
                J(t="welcome", name="Celular simulado"); J(t="schema", controls=SCHEMA)
                threading.Thread(target=video, daemon=True).start(); threading.Thread(target=audio, daemon=True).start()
            elif o["t"] == "set":
                print("set", o["k"], o["v"], flush=True)
                for c in SCHEMA:
                    if c["key"] == o["k"]: c["value"] = o["v"]
                J(t="val", k=o["k"], v=o["v"])
            else: print(o, flush=True)
    except OSError: pass
    live[0] = False; print("saiu", flush=True)

def discovery():
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.bind(("", 4849))
    while True:
        d, a = u.recvfrom(64)
        if d == b"OMC?": u.sendto(json.dumps(dict(app="omc", name="Celular simulado", port=A.port)).encode(), a)
if A.discovery: threading.Thread(target=discovery, daemon=True).start()
srv = socket.create_server(("127.0.0.1", A.port))
while True: threading.Thread(target=serve, args=(srv.accept()[0],), daemon=True).start()
