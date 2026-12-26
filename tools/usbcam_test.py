"""Faz o papel do driver USB/IP e testa a webcam USB do OMC (cópia isolada em native/out/test)."""
import ctypes, faulthandler, io, os, socket, struct, sys, threading, time
import numpy as np
from PIL import Image

sys.stdout.reconfigure(encoding="utf8", line_buffering=True)
faulthandler.dump_traceback_later(55, exit=True)      # nunca fica preso
root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
dll = ctypes.CDLL(os.path.join(root, "native", "out", "test", "omc-media.dll"))
fails = []


def check(name, ok, info=""):
    print(("ok    " if ok else "FALHA ") + name, info)
    if not ok:
        fails.append(name)


class Producer(threading.Thread):
    """Publica quadros de cores conhecidas, com uma faixa que muda a cada quadro."""
    def __init__(self, w, h, fps):
        super().__init__(daemon=True)
        self.fps, self.live = fps, True
        self.imgs = []
        for k in range(8):
            a = np.zeros((h, w, 4), np.uint8)
            for i, c in enumerate([(255, 255, 255), (220, 30, 30), (30, 200, 40), (30, 40, 220)]):   # RGB
                a[:, i * w // 4:(i + 1) * w // 4, :3] = c[::-1]
            a[: h // 8, :, :3] = k * 30
            self.imgs.append(a)
        self.w, self.h = w, h

    def run(self):
        t, k = time.perf_counter(), 0
        while self.live:
            a = self.imgs[k % 8]
            dll.cc_pub_bgra(a.ctypes.data_as(ctypes.c_void_p), self.w * 4, self.w, self.h)
            k += 1
            t += 1 / self.fps
            time.sleep(max(0, t - time.perf_counter()))


class Host:
    def __init__(self, port):
        self.s = socket.create_connection(("127.0.0.1", port), 5)
        self.s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.s.settimeout(5)
        self.seq = 0

    def read(self, n):
        b = bytearray()
        while len(b) < n:
            c = self.s.recv(min(1 << 20, n - len(b)))
            if not c:
                raise EOFError
            b += c
        return bytes(b)

    def imp(self, bus=b"1-1"):
        self.s.sendall(struct.pack(">HHI", 0x111, 0x8003, 0) + bus.ljust(32, b"\0"))
        _, code, st = struct.unpack(">HHI", self.read(8))
        return st, self.read(312) if st == 0 else b""

    def submit(self, ep, dir, n, setup=b"\0" * 8, data=b""):
        self.seq += 1
        self.s.sendall(struct.pack(">5I", 1, self.seq, 0x10001, dir, ep) + struct.pack(">IiiiI", 0, n, 0, -1, 0) + setup + data)
        return self.seq

    def reply(self):
        h = self.read(48)
        cmd, seq = struct.unpack(">2I", h[:8])
        st, n = struct.unpack(">iI", h[20:28])
        return cmd, seq, st, self.read(n) if cmd == 3 and seq not in self.outs and n else b""

    outs = set()

    def ctl(self, t, r, v, i, n=0, data=b""):
        d = t >> 7
        q = self.submit(0, d, n if d else len(data), struct.pack("<BBHHH", t, r, v, i, n if d else len(data)), data)
        if not d:
            self.outs = {q}
        while True:
            cmd, seq, st, b = self.reply()
            if seq == q:
                return st, b

    def start(self, fmt, frame, interval):
        c = bytearray(34)
        c[0], c[2], c[3] = 1, fmt, frame
        c[4:8] = struct.pack("<I", interval)
        assert self.ctl(0x21, 1, 0x100, 1, data=bytes(c))[0] == 0
        for r in (0x82, 0x83, 0x81):
            st, p = self.ctl(0xA1, r, 0x100, 1, 34)
            assert st == 0 and len(p) == 34
        assert self.ctl(0x21, 1, 0x200, 1, data=p)[0] == 0
        assert self.ctl(1, 11, 0, 1)[0] == 0          # o Windows faz isto antes de pedir os quadros
        return p

    def frames(self, seconds, urb, depth=4):
        """Remonta quadros como o driver de webcam: por blocos de 64 KB, encerrados por leitura curta."""
        for _ in range(depth):
            self.submit(1, 1, urb)
        out, cur, pay, fid, bad = [], b"", b"", None, 0
        end = time.perf_counter() + seconds
        parts, plen = [], 0
        while time.perf_counter() < end:
            _, _, st, b = self.reply()
            self.submit(1, 1, urb)
            parts.append(b)
            plen += len(b)
            if len(b) == urb and plen < 65536:
                continue
            pay = b"".join(parts)
            parts, plen = [], 0
            if not pay:
                continue
            if pay[0] != 2 or not pay[1] & 0x80:
                bad += 1
                continue
            if fid is not None and pay[1] & 1 != fid and cur:
                bad += 1
                cur = b""
            fid = pay[1] & 1
            cur += pay[2:]
            if pay[1] & 2:
                out.append((time.perf_counter(), cur))
                cur = b""
        return out, bad

    def stop(self):
        return self.ctl(2, 1, 0, 0x81)[0]


def colours(rgb):
    h, w, _ = rgb.shape
    return [tuple(int(v) for v in rgb[h * 3 // 4 - 8:h * 3 // 4 + 8, w * (2 * i + 1) // 8 - 8:w * (2 * i + 1) // 8 + 8].reshape(-1, 3).mean(0)) for i in range(4)]


WANT = [(255, 255, 255), (220, 30, 30), (30, 200, 40), (30, 40, 220)]


def near(got):
    return max(abs(a - b) for g, w in zip(got, WANT) for a, b in zip(g, w)) <= 8


def state():
    v = [ctypes.c_int() for _ in range(4)]
    return dll.cc_usb_state(*map(ctypes.byref, v)), [x.value for x in v]


dll.cc_usb_limit(3840)
port = dll.cc_usb_start()
check("servidor aberto", port > 0, port)
s = socket.create_connection(("127.0.0.1", port))
s.sendall(struct.pack(">HHI", 0x111, 0x8005, 0))
time.sleep(0.3)
d = s.recv(4096)
check("lista de dispositivos", len(d) == 8 + 4 + 312 + 8 and d[11] == 1, len(d))
h = Host(port)
check("dispositivo inexistente recusado", h.imp(b"9-9")[0] == 4)
h = Host(port)
st, rec = h.imp()
check("conectou", st == 0 and struct.unpack(">3H", rec[300:306]) == (0x1D6B, 0x0102, 0x0100), rec[300:].hex())
time.sleep(0.1)
check("segunda conexão recusada", Host(port).imp()[0] == 2)

dev = h.ctl(0x80, 6, 0x100, 0, 18)[1]
cfg9 = h.ctl(0x80, 6, 0x200, 0, 9)[1]
total = struct.unpack("<H", cfg9[2:4])[0]
cfg = h.ctl(0x80, 6, 0x200, 0, total)[1]
check("descritores", len(dev) == 18 and len(cfg9) == 9 and len(cfg) == total, total)
i, modes, fmt, vs, ok = 0, {}, 0, 0, True
while i < len(cfg):
    n = cfg[i]
    ok &= n >= 3
    x = cfg[i:i + n]
    ok &= len(x) == n
    if x[1] == 0x24 and x[2] == 1 and n == 15:
        vs = i
        ok &= struct.unpack("<H", x[4:6])[0] == len(cfg) - i - 7
    if vs and x[1] == 0x24 and x[2] in (4, 6):
        fmt, count = x[3], x[4]
    if vs and x[1] == 0x24 and x[2] in (5, 7):
        ok &= n == 26 + 4 * x[25]
        modes[fmt, x[3]] = struct.unpack("<HH", x[5:9]) + ([struct.unpack("<I", x[26 + 4 * j:30 + 4 * j])[0] for j in range(x[25])],)
        ok &= x[3] <= count
    i += n
check("estrutura dos descritores", ok and i == len(cfg) and len(modes) == 9, modes)
check("nome", h.ctl(0x80, 6, 0x302, 0x409, 255)[1][2:].decode("utf-16le") == "OMC Teste")
check("pedidos desconhecidos recusados", h.ctl(0x80, 6, 0x600, 0, 10)[0] == -32 and h.ctl(0x80, 6, 0x3EE, 0, 18)[0] == -32)
check("configurar", h.ctl(0, 9, 1, 0)[0] == 0 and h.ctl(0x80, 8, 0, 0, 1)[1] == b"\1")
check("modo inválido recusado", h.ctl(0x21, 1, 0x200, 1, data=bytes([1, 0, 9, 9]) + bytes(30))[0] == -32)

dll.cc_pub_open()
p = h.start(1, 2, 333333)
f, bad = h.frames(1, 65536)
im = np.asarray(Image.open(io.BytesIO(f[-1][1])).convert("RGB"))
check("sem celular mostra a imagem de espera", im.shape == (720, 1280, 3) and 5 < im[100, 100].mean() < 40, f"{len(f)} quadros")
h.stop()

full = "--longo" in sys.argv
prod = Producer(3840, 2160, 30) if "--4k" in sys.argv else Producer(1920, 1080, 30)
prod.start()
for (fm, fr), (w, hh, ivs) in modes.items():
    if "--4k" in sys.argv and w < 1920:
        continue
    for iv in ivs:
        h.start(fm, fr, iv)
        c0, t0 = time.process_time(), time.perf_counter()
        f, bad = h.frames(3 if full else 1.5, 65536)
        cpu = (time.process_time() - c0) / (time.perf_counter() - t0) * 100
        h.stop()
        want = 1e7 / iv
        fps = (len(f) - 1) / (f[-1][0] - f[0][0]) if len(f) > 2 else 0
        data = f[-1][1]
        if fm == 1:
            img = np.asarray(Image.open(io.BytesIO(data)).convert("RGB"))
        else:
            a = np.frombuffer(data, np.uint8).reshape(hh, w, 2).astype(float)
            y, u, v = (a[:, :, 0] - 16) * 255 / 219, a[:, 0::2, 1].repeat(2, 1) - 128, a[:, 1::2, 1].repeat(2, 1) - 128
            u, v = u * 255 / 224, v * 255 / 224
            img = np.stack([y + 1.402 * v, y - 0.344136 * u - 0.714136 * v, y + 1.772 * u], 2).clip(0, 255)
        uniq = len({hash(x[1]) for x in f})
        good = img.shape[:2] == (hh, w) and bad == 0
        if w * 9 == hh * 16:
            good &= near(colours(img))
        slow = fps < want * 0.95
        check(f"{'MJPEG' if fm == 1 else 'YUY2 '} {w}x{hh} {want:.0f} fps", good and not (slow and w <= 1920), f"{fps:.1f} fps, {len(data) // 1024} KB, erros {bad}, CPU {cpu:.0f}%, cores {colours(img) if not good else 'certas'}" + (" (abaixo do pedido)" if slow else ""))

h.start(1, 1, 333333)
f, bad = h.frames(1.5, 16384, 8)
check("pedidos de 16 KB", len(f) > 35 and bad == 0 and Image.open(io.BytesIO(f[-1][1])).size == (1920, 1080), len(f))
check("estado: em uso", state()[0] == 3, state())
h.stop()
while True:                       # respostas atrasadas dos pedidos anteriores
    h.s.settimeout(0.3)
    try:
        h.reply()
    except socket.timeout:
        break
h.s.settimeout(5)
q = h.submit(1, 1, 65536)
h.seq += 1
h.s.sendall(struct.pack(">6I", 2, h.seq, 0x10001, 0, 0, q) + bytes(24))
r = h.reply()
check("cancelar pedido pendente", r[0] == 4 and r[2] == -104, r)
check("estado: parada", state()[0] == 1)
h.start(1, 2, 333333)
h.submit(1, 1, 65536)
h.s.close()
time.sleep(0.5)
check("desconexão no meio do vídeo", state()[0] == 0, state())
h = Host(port)
check("reconectou", h.imp()[0] == 0)
h.ctl(0, 9, 1, 0)
h.start(1, 2, 333333)
f, bad = h.frames(1, 65536)
check("vídeo após reconectar", len(f) > 20 and bad == 0, len(f))
t = time.perf_counter()
dll.cc_usb_stop()
check("parar", time.perf_counter() - t < 2 and state()[0] == 0)
for lim, want in ((640, [640]), (1280, [640, 960, 1280]), (1920, [640, 960, 1280, 1920]), (2560, [640, 960, 1280, 1920, 2560])):
    dll.cc_usb_limit(lim)
    h = Host(dll.cc_usb_start())
    h.imp()
    c = h.ctl(0x80, 6, 0x200, 0, 1024)[1]
    i, got = 0, []
    while i < len(c):
        if c[i + 1:i + 3] == b"\x24\x07":
            got.append(struct.unpack("<H", c[i + 5:i + 7])[0])
        i += c[i]
    st, p = h.ctl(0xA1, 0x87, 0x100, 1, 34)
    big = h.ctl(0x21, 1, 0x200, 1, data=bytes([1, 0, 1, len(got) + 1]) + bytes(30))[0]
    check(f"limite {lim}", sorted(set(got)) == want and len(c) == struct.unpack("<H", c[2:4])[0] and p[3] == 1 and big == -32, got)
    h.s.close()
    dll.cc_usb_stop()
prod.live = False
print("\nTudo certo" if not fails else "\nFalhas: " + ", ".join(fails))
sys.exit(bool(fails))
