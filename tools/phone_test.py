"""Testa um celular real com o OMC aberto: aplica ajustes, mede fps/bit-rate e salva quadros.
Uso: python phone_test.py HOST PORTA PASTA "rotulo:chave=valor,chave=valor" ...   ("schema" lista os ajustes)"""
import json, os, socket, struct, subprocess, sys, threading, time
host, port, out, cases = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4:]
cid = json.load(open(os.path.join(os.environ["LOCALAPPDATA"], "OMC", "config.json"), encoding="utf8"))["Id"]
s = socket.create_connection((host, port), 5); f = s.makefile("rb"); lk = threading.Lock()
def send(**o):
    d = json.dumps(o).encode()
    with lk: s.sendall(struct.pack(">BBHiq", 1, 0, 0, len(d), 0) + d)
st = dict(csd=b"", hevc=0, buf=[], n=0, by=0, au=0, schema=None, stats={}, msgs=[], rtt=0, ready=threading.Event(), pts=[])
def rx():
    while True:
        h = f.read(16)
        if len(h) < 16: st["msgs"].append("CONEXAO CAIU"); return
        t, fl, _, n, pts = struct.unpack(">BBHiq", h); d = f.read(n)
        if t == 2: st.update(csd=d, hevc=fl, buf=[])
        elif t == 3:
            st["n"] += 1; st["by"] += n; st["pts"].append(pts)
            if fl & 1: st["buf"] = []
            st["buf"].append(d)
        elif t == 4: st["au"] += n
        elif t == 1:
            o = json.loads(d)
            if o["t"] == "schema": st["schema"] = o["controls"]; st["ready"].set()
            elif o["t"] == "stats": st["stats"] = o
            elif o["t"] == "msg": st["msgs"].append(o["text"])
            elif o["t"] == "pong": st["rtt"] = (time.perf_counter() - float(o["ts"])) * 1000
            elif o["t"] in ("pending", "denied", "busy"): st["msgs"].append(o["t"])
threading.Thread(target=rx, daemon=True).start()
send(t="hello", id=cid, name="Teste")
def ping():
    while True:
        try: send(t="ping", ts=str(time.perf_counter()))
        except OSError: return
        time.sleep(1)
threading.Thread(target=ping, daemon=True).start()
if not st["ready"].wait(20): sys.exit("sem resposta: " + str(st["msgs"]))
for c in cases:
    if c == "schema":
        for k in st["schema"]: print(f'{k["group"]:9}{k["key"]:12}{k["value"]:12}', [o[0] + "=" + o[1] for o in k["options"]] if k["type"] == "choice" and len(k["options"]) < 12 else (k.get("min"), k.get("max")) if k["type"] == "range" else k["type"])
        continue
    label, _, kv = c.partition(":")
    st["msgs"].clear()
    for p in filter(None, kv.split(",")): send(t="set", k=p.split("=")[0], v=p.split("=")[1])
    time.sleep(float(os.environ.get("ESPERA", 2.2))); st.update(n=0, by=0, au=0); st["pts"].clear(); t0 = time.time(); time.sleep(float(os.environ.get("MEDIDA", 3)))
    dt = time.time() - t0; gaps = [(b - a) / 1000 for a, b in zip(st["pts"], st["pts"][1:])]
    data, hevc = st["csd"] + b"".join(st["buf"]), st["hevc"]
    png = os.path.join(out, label + ".png")
    if os.path.exists(png): os.remove(png)
    r = subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "hevc" if hevc else "h264", "-i", "-", "-update", "1", png], input=data, capture_output=True)
    size = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=width,height", "-of", "csv=p=0:s=x", png], capture_output=True, text=True).stdout.strip()
    print(f'{label:14} {size:10} {"hevc" if hevc else "h264"} {1000*len(gaps)/max(1,sum(gaps)):5.1f} fps  maior intervalo {max(gaps, default=0):4.0f} ms  {st["by"]*8/dt/1e6:5.1f} Mbps  som {st["au"]/dt/96000:.2f}  ping {st["rtt"]:.0f} ms  {st["stats"].get("sensor","")}  {st["msgs"] or ""}', flush=True)
send(t="set", k="mic", v="0")
time.sleep(.2)
