package com.blue3dge.omc;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Servidor TCP usado tanto pelo Wi-Fi quanto pelo USB (via "adb forward").
 * Mensagem: tipo u8, flags u8, reservado u16, tamanho i32, pts i64 (µs), dados. Big-endian.
 */
final class Server {
    static final int PORT = 4848, DISCOVERY_PORT = 4849;
    static final int JSON = 1, VIDEO_CONFIG = 2, VIDEO = 3, AUDIO = 4, IMAGE = 7;
    private static final int MAX_QUEUE = 12, MAX_CLIENTS = 4;

    /** Pedido de conexão de um PC ainda não autorizado. */
    static final class Approval {
        final String name, address;
        private final Client client;

        Approval(String name, String address, Client client) {
            this.name = name;
            this.address = address;
            this.client = client;
        }

        void answer(boolean ok) {
            client.answer(ok);
        }
    }

    interface Ui {
        void onApproval(Approval a);

        void onClientsChanged();
    }

    private final Engine engine;
    private final Context ctx;
    private final SharedPreferences trusted;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Muda a cada início/parada; threads de uma época antiga se encerram. */
    private volatile int epoch;
    private boolean run;
    private volatile ServerSocket socket;
    private volatile DatagramSocket udp;
    private WifiManager.MulticastLock lock;
    private volatile Ui ui;
    private volatile Approval waiting;

    Server(Context ctx, Engine engine) {
        this.ctx = ctx;
        this.engine = engine;
        trusted = ctx.getSharedPreferences("trusted", Context.MODE_PRIVATE);
    }

    static String deviceName() {
        String m = Build.MODEL, b = Build.MANUFACTURER;
        String n = m.toLowerCase().startsWith(b.toLowerCase()) ? m : b + " " + m;
        return n.substring(0, 1).toUpperCase() + n.substring(1);
    }

    static List<String> addresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.getName().startsWith("rmnet") || ni.getName().startsWith("ccmni")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
            }
        } catch (IOException ignored) {
            // Sem rede: a lista vazia já informa isso na tela.
        }
        return out;
    }

    synchronized void start() {
        if (run) return;
        run = true;
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            lock = wm.createMulticastLock("omc");
            lock.setReferenceCounted(false);
            lock.acquire();
        }
        int e = ++epoch;
        new Thread(() -> accept(e), "accept").start();
        new Thread(() -> discovery(e), "discovery").start();
    }

    synchronized void stop() {
        if (!run) return;
        run = false;
        epoch++;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
            // Encerrando.
        }
        if (udp != null) udp.close();
        if (lock != null) lock.release();
        for (Client c : clients) c.close();
    }

    void setUi(Ui u) {
        ui = u;
        Approval a = waiting;
        if (u != null && a != null) main.post(() -> u.onApproval(a));
    }

    void forgetAll() {
        trusted.edit().clear().apply();
    }

    int streaming() {
        int n = 0;
        for (Client c : clients) if (c.ready) n++;
        return n;
    }

    String clientNames() {
        StringBuilder s = new StringBuilder();
        for (Client c : clients) if (c.ready) s.append(s.length() > 0 ? ", " : "").append(c.name);
        return s.toString();
    }

    private void accept(int my) {
        while (epoch == my) {
            try (ServerSocket ss = new ServerSocket()) {
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(PORT));
                socket = ss;
                if (epoch != my) return;
                while (epoch == my) {
                    Socket s = ss.accept();
                    if (clients.size() >= MAX_CLIENTS) {
                        s.close();
                        continue;
                    }
                    Client c = new Client(s);
                    clients.add(c);
                    c.start();
                }
            } catch (IOException e) {
                if (epoch != my) return;
                Log.w("OMC", "servidor", e);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    /** Responde à busca feita pelo PC na rede local. */
    private void discovery(int my) {
        byte[] buf = new byte[64];
        while (epoch == my) {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress(DISCOVERY_PORT));
                udp = ds;
                if (epoch != my) return;
                while (epoch == my) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    if (!new String(buf, 0, p.getLength(), StandardCharsets.US_ASCII).equals("OMC?")) continue;
                    byte[] r = new JSONObject().put("app", "omc").put("name", deviceName()).put("port", PORT)
                            .toString().getBytes(StandardCharsets.UTF_8);
                    ds.send(new DatagramPacket(r, r.length, p.getSocketAddress()));
                }
            } catch (IOException | JSONException e) {
                if (epoch != my) return;
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    void json(JSONObject o) {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        for (Client c : clients) if (c.ready) c.send(new Msg(JSON, 0, 0, b));
    }

    void videoConfig(byte[] csd, boolean hevc) {
        for (Client c : clients) if (c.ready) c.config(csd, hevc);
    }

    /** Devolve quantos clientes precisaram descartar quadros. */
    int video(byte[] data, boolean key, long pts) {
        int dropped = 0;
        for (Client c : clients) if (c.ready && !c.video(new Msg(VIDEO, key ? 1 : 0, pts, data))) dropped++;
        return dropped;
    }

    void audio(byte[] data, long pts) {
        for (Client c : clients) if (c.ready) c.audio(new Msg(AUDIO, 0, pts, data));
    }

    private static final class Msg {
        final int type, flags;
        final long pts;
        final byte[] data;

        Msg(int type, int flags, long pts, byte[] data) {
            this.type = type;
            this.flags = flags;
            this.pts = pts;
            this.data = data;
        }
    }

    private final class Client {
        private final Socket sock;
        private final ArrayDeque<Msg> queue = new ArrayDeque<>();
        private int videoQueued, audioQueued;
        private boolean needKey = true;
        private volatile boolean closed;
        volatile boolean ready;
        String name = "PC", id = "";

        Client(Socket s) {
            sock = s;
        }

        void start() {
            new Thread(this::read, "client-in").start();
            new Thread(this::write, "client-out").start();
        }

        void send(Msg m) {
            synchronized (queue) {
                queue.add(m);
                queue.notify();
            }
        }

        void json(String t, String k, String v) {
            try {
                JSONObject o = new JSONObject().put("t", t);
                if (k != null) o.put(k, v);
                send(new Msg(JSON, 0, 0, o.toString().getBytes(StandardCharsets.UTF_8)));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        void config(byte[] csd, boolean hevc) {
            synchronized (queue) {
                purgeVideo();
                needKey = true;
                queue.add(new Msg(VIDEO_CONFIG, hevc ? 1 : 0, 0, csd));
                queue.notify();
            }
        }

        private void purgeVideo() {
            queue.removeIf(m -> m.type == VIDEO);
            videoQueued = 0;
        }

        boolean video(Msg m) {
            synchronized (queue) {
                boolean key = (m.flags & 1) != 0;
                boolean ok = true;
                if (videoQueued >= MAX_QUEUE) {
                    // Rede lenta: joga fora o atraso e recomeça em um quadro-chave.
                    purgeVideo();
                    needKey = true;
                    ok = false;
                }
                if (needKey && !key) return ok;
                needKey = false;
                queue.add(m);
                videoQueued++;
                queue.notify();
                return ok;
            }
        }

        void audio(Msg m) {
            synchronized (queue) {
                if (audioQueued > 15) return;
                audioQueued++;
                queue.add(m);
                queue.notify();
            }
        }

        private void write() {
            try {
                sock.setTcpNoDelay(true);
                sock.setSendBufferSize(192 * 1024);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream(), 32768));
                while (!closed) {
                    Msg m;
                    synchronized (queue) {
                        while (queue.isEmpty() && !closed) queue.wait();
                        m = queue.poll();
                        if (m == null) break;
                        if (m.type == VIDEO) videoQueued--;
                        if (m.type == AUDIO) audioQueued--;
                    }
                    out.writeByte(m.type);
                    out.writeByte(m.flags);
                    out.writeShort(0);
                    out.writeInt(m.data.length);
                    out.writeLong(m.pts);
                    out.write(m.data);
                    out.flush();
                    if (m == farewell) break;
                }
            } catch (IOException | InterruptedException ignored) {
                // Conexão encerrada pelo outro lado.
            } finally {
                close();
            }
        }

        private void read() {
            try {
                DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
                sock.setSoTimeout(10000);
                while (!closed) {
                    int type = in.readUnsignedByte();
                    in.skipBytes(3);
                    int len = in.readInt();
                    in.readLong();
                    if (len < 0 || len > (ready && type == IMAGE ? 16 << 20 : ready ? 65536 : 1024))
                        throw new IOException("Tamanho inválido");
                    byte[] d = new byte[len];
                    in.readFully(d);
                    if (type == IMAGE && ready) image(d);
                    else if (type == JSON) command(new JSONObject(new String(d, StandardCharsets.UTF_8)));
                }
            } catch (IOException | JSONException e) {
                Log.i("OMC", "cliente saiu: " + e.getMessage());
            } finally {
                close();
            }
        }

        private void image(byte[] d) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(d, 0, d.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return;
            engine.saveBackground(d);
        }

        private void command(JSONObject o) throws JSONException, IOException {
            String t = o.optString("t");
            if (t.equals("ping")) {
                json("pong", "ts", o.optString("ts"));
                return;
            }
            if (!ready) {
                if (!t.equals("hello") || !id.isEmpty()) return;
                id = o.getString("id");
                if (!id.matches("[0-9a-f]{32}")) throw new IOException("Identificação inválida");
                name = o.optString("name", "PC").replaceAll("\\p{Cntrl}", "");
                if (name.length() > 40) name = name.substring(0, 40);
                if (trusted.contains(id)) {
                    answer(true);
                    return;
                }
                synchronized (Server.this) {
                    if (waiting != null) {
                        reject("busy");
                        return;
                    }
                    String ip = sock.getInetAddress().isLoopbackAddress() ? "USB" : sock.getInetAddress().getHostAddress();
                    waiting = new Approval(name, ip, this);
                }
                json("pending", null, null);
                Approval a = waiting;
                main.post(() -> {
                    Ui u = ui;
                    if (u != null) u.onApproval(a);
                });
                return;
            }
            if (t.equals("set")) engine.set(o.getString("k"), o.getString("v"));
            else if (t.equals("key")) engine.requestKey();
        }

        private volatile Msg farewell;

        private void reject(String why) {
            Msg m = new Msg(JSON, 0, 0, ("{\"t\":\"" + why + "\"}").getBytes(StandardCharsets.UTF_8));
            farewell = m;
            send(m);
        }

        void answer(boolean ok) {
            synchronized (Server.this) {
                if (waiting != null && waiting.client == this) waiting = null;
            }
            if (closed) return;
            if (!ok) {
                reject("denied");
                return;
            }
            trusted.edit().putString(id, name).apply();
            json("welcome", "name", deviceName());
            ready = true;
            engine.onClient(true);
            notifyUi();
        }

        void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            synchronized (queue) {
                queue.notifyAll();
            }
            try {
                sock.close();
            } catch (IOException ignored) {
                // Já fechado.
            }
            clients.remove(this);
            synchronized (Server.this) {
                if (waiting != null && waiting.client == this) waiting = null;
            }
            if (ready) engine.onClient(false);
            notifyUi();
        }

        private void notifyUi() {
            main.post(() -> {
                Ui u = ui;
                if (u != null) u.onClientsChanged();
            });
        }
    }
}
