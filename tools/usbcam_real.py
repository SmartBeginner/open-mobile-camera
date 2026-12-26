"""Liga uma câmera de teste ("OMC Teste") pelo driver real por N segundos, sem usar o OMC aberto."""
import faulthandler, subprocess, sys, time
secs = float(sys.argv[1]) if len(sys.argv) > 1 else 30
faulthandler.dump_traceback_later(secs + 25, exit=True)
import ctypes, os
import numpy as np
root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
dll = ctypes.CDLL(os.path.join(root, "native", "out", "test", "omc-media.dll"))
exe = os.path.join(os.environ["ProgramFiles"], "USBip", "usbip.exe")
dll.cc_pub_open()
dll.cc_usb_limit(int(sys.argv[2]) if len(sys.argv) > 2 else 3840)
port = str(dll.cc_usb_start())
r = subprocess.run([exe, "--tcp-port", port, "attach", "-r", "127.0.0.1", "-b", "1-1", "--once", "--terse"], capture_output=True, text=True, timeout=15)
print("porta", port, "conexao", r.stdout.strip(), r.stderr.strip(), flush=True)
imgs = []
for k in range(30):
    a = np.zeros((1080, 1920, 4), np.uint8)
    for i, c in enumerate([(255, 255, 255), (220, 30, 30), (30, 200, 40), (30, 40, 220)]):
        a[:, i * 480:(i + 1) * 480, :3] = c[::-1]
    a[:135, k * 64:k * 64 + 64, :3] = 255
    a[:135, :, 3] = 0
    imgs.append(a)
t = time.perf_counter()
end, k = t + secs, 0
while t < end:
    dll.cc_pub_bgra(imgs[k % 30].ctypes.data_as(ctypes.c_void_p), 7680, 1920, 1080)
    k += 1
    t += 1 / 30
    time.sleep(max(0, t - time.perf_counter()))
if r.returncode == 0:
    subprocess.run([exe, "detach", "-p", r.stdout.strip()], timeout=15)
dll.cc_usb_stop()
subprocess.run([exe, "--tcp-port", port, "attach", "-r", "127.0.0.1", "-b", "1-1", "--stop"], capture_output=True, timeout=15)
