package com.blue3dge.omc;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.OrientationEventListener;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Junta câmera, GPU, codificador, microfone e servidor. O estado só é tocado na thread "gl". */
final class Engine {
    interface Ui {
        void onSchema();

        void onValue(String key, String value);

        void onMessage(String text);
    }

    @SuppressLint("StaticFieldLeak") // Guarda apenas o contexto do aplicativo.
    private static Engine instance;

    static synchronized Engine get(Context c) {
        if (instance == null) instance = new Engine(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    final Settings settings;
    final Server server;
    private final CameraManager cm;
    private final HandlerThread thread = new HandlerThread("gl");
    private final Handler gl;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Ui ui;

    private GlPipeline pipe;
    private GlPipeline.Params params = new GlPipeline.Params();
    private Surface camSurface;
    private boolean started, preview, opening;
    private int generation;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest.Builder request;
    private Encoder encoder;
    private Mic mic;
    private Size output = new Size(1280, 720), capture = new Size(1280, 720);
    private byte[] csd;
    private boolean csdHevc;
    private int gravity;
    private double due;
    private int targetBps, currentBps;
    private long lastCongestion;
    private int frames;
    private final AtomicInteger sentBytes = new AtomicInteger(), drops = new AtomicInteger();
    private long statsAt;
    private final PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private final OrientationEventListener orientation;

    private Engine(Context c) {
        ctx = c;
        settings = new Settings(c);
        server = new Server(c, this);
        cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        thread.start();
        gl = new Handler(thread.getLooper());
        wake = ((PowerManager) c.getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "omc:stream");
        wake.setReferenceCounted(false);
        WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "omc");
            wifi.setReferenceCounted(false);
        }
        orientation = new OrientationEventListener(c) {
            @Override
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                // Folga de 15° além da metade para não ficar alternando na diagonal.
                int diff = Math.abs(((deg - gravity + 540) % 360) - 180);
                if (diff < 60) return;
                int g = ((deg + 45) / 90 * 90) % 360;
                gl.post(() -> {
                    gravity = g;
                    loadParams();
                });
            }
        };
        gl.post(() -> {
            try {
                pipe = new GlPipeline();
                pipe.camTex.setOnFrameAvailableListener(t -> onFrame(), gl);
                camSurface = new Surface(pipe.camTex);
                File f = bgFile();
                if (f.exists()) pipe.setBackgroundImage(decode(f));
            } catch (RuntimeException e) {
                Log.e("OMC", "GL", e);
                message("Falha ao iniciar a GPU: " + e.getMessage());
            }
            loadParams();
        });
    }

    void setUi(Ui u) {
        ui = u;
    }

    private void message(String s) {
        main.post(() -> {
            Ui u = ui;
            if (u != null) u.onMessage(s);
        });
        try {
            server.json(new JSONObject().put("t", "msg").put("text", s));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Ciclo de vida ----

    void start() {
        server.start();
        gl.post(() -> {
            started = true;
            settings.rebuild(); // A lista de câmeras pode estar vazia antes da permissão.
            loadParams();
            pushSchema();
            refresh();
        });
        orientation.enable();
    }

    void stop() {
        server.stop();
        orientation.disable();
        gl.post(() -> {
            started = false;
            refresh();
        });
    }

    void setPreview(Surface s, int w, int h) {
        gl.post(() -> {
            if (pipe == null) return;
            pipe.setPreview(s, w, h);
            preview = s != null;
            refresh();
        });
    }

    /** A superfície deixa de existir ao retornar, então espera a GPU largá-la. */
    void clearPreview() {
        CountDownLatch l = new CountDownLatch(1);
        gl.post(() -> {
            if (pipe != null) pipe.setPreview(null, 0, 0);
            preview = false;
            refresh();
            l.countDown();
        });
        try {
            if (!l.await(3, TimeUnit.SECONDS)) Log.w("OMC", "prévia não liberada a tempo");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void onClient(boolean joined) {
        gl.post(() -> {
            if (joined) {
                pushSchema();
                byte[] c = csd;
                if (encoder != null && c != null) {
                    server.videoConfig(c, csdHevc);
                    encoder.requestKey();
                }
            }
            refresh();
        });
    }

    void requestKey() {
        gl.post(() -> {
            if (encoder != null) encoder.requestKey();
        });
    }

    private void refresh() {
        int n = server.streaming();
        boolean want = started && pipe != null && (preview || n > 0)
                && ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (n > 0 && started) {
            wake.acquire(12 * 3600_000L);
            if (wifi != null) wifi.acquire();
        } else {
            if (wake.isHeld()) wake.release();
            if (wifi != null && wifi.isHeld()) wifi.release();
        }
        if (!want) {
            closeCamera();
            closeEncoder();
            updateMic();
            return;
        }
        if (device == null && !opening) openCamera();
        if (n > 0 && encoder == null) openEncoder();
        if (n == 0) closeEncoder();
        updateMic();
    }

    private final Runnable reopen = this::refresh;

    /** Fecha já e reabre em seguida: várias mudanças juntas (um perfil, por exemplo) viram uma só reabertura. */
    private void restart() {
        closeCamera();
        closeEncoder();
        gl.removeCallbacks(reopen);
        gl.postDelayed(reopen, 200);
    }

    // ---- Câmera ----

    @SuppressLint("MissingPermission") // refresh() confere a permissão.
    private void openCamera() {
        String id = settings.cameraId();
        CameraCharacteristics c = settings.chars;
        if (id.isEmpty() || c == null) {
            message("Nenhuma câmera encontrada.");
            return;
        }
        output = settings.outputSize();
        capture = settings.captureSize(output);
        Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        pipe.setOutput(output.getWidth(), output.getHeight());
        pipe.setCamera(capture.getWidth(), capture.getHeight(), so == null ? 90 : so,
                facing != null && facing == CameraMetadata.LENS_FACING_FRONT);
        due = 0;
        opening = true;
        final int gen = ++generation;
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (gen != generation) {
                        d.close();
                        return;
                    }
                    opening = false;
                    device = d;
                    openSession(d, gen);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    lost(gen, "Outro aplicativo está usando a câmera.");
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    if (error == ERROR_MAX_CAMERAS_IN_USE && gen == generation) {
                        // O sistema ainda está soltando a câmera anterior.
                        closeCamera();
                        gl.removeCallbacks(reopen);
                        gl.postDelayed(reopen, 500);
                        return;
                    }
                    lost(gen, "Erro " + error + " na câmera; tentando de novo.");
                }
            }, gl);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            lost(gen, "Não foi possível abrir a câmera: " + e.getMessage());
        }
    }

    private void lost(int gen, String why) {
        if (gen != generation) return;
        message(why);
        closeCamera();
        gl.postDelayed(this::refresh, 2500);
    }

    private void openSession(CameraDevice d, int gen) {
        try {
            request = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            request.addTarget(camSurface);
            fillRequest();
            CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != generation) return;
                    session = s;
                    submit();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    lost(gen, "A câmera recusou esta combinação de resolução e fps.");
                }
            };
            String phys = settings.physicalId();
            if (Build.VERSION.SDK_INT >= 28) {
                OutputConfiguration oc = new OutputConfiguration(camSurface);
                if (phys != null) oc.setPhysicalCameraId(phys);
                SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        Collections.singletonList(oc), gl::post, cb);
                sc.setSessionParameters(request.build());
                d.createCaptureSession(sc);
            } else {
                d.createCaptureSession(Collections.singletonList(camSurface), cb, gl);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            lost(gen, "Falha ao configurar a câmera: " + e.getMessage());
        }
    }

    private void closeCamera() {
        generation++;
        opening = false;
        session = null;
        request = null;
        if (device != null) device.close();
        device = null;
    }

    private void submit() {
        if (session == null || request == null) return;
        try {
            session.setRepeatingRequest(request.build(), null, gl);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("OMC", "pedido recusado", e);
        }
    }

    private void updateRequest() {
        if (request == null) return;
        fillRequest();
        submit();
    }

    private static boolean has(CameraCharacteristics c, CameraCharacteristics.Key<int[]> k, int v) {
        return Settings.has(c, k, v);
    }

    private void fillRequest() {
        CameraCharacteristics c = settings.chars;
        CaptureRequest.Builder r = request;
        r.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        int fps = Math.max(1, (int) settings.num("fps"));

        if (settings.get("expo").equals("manual")) {
            long ns = 1_000_000_000L / Math.max(1, (long) settings.num("shutter"));
            r.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            r.set(CaptureRequest.SENSOR_SENSITIVITY, (int) settings.num("iso"));
            r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns);
            r.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(ns, 1_000_000_000L / fps));
        } else {
            r.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            Range<Integer> fr = fpsRange(c, fps);
            if (fr != null) r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr);
            Rational st = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (settings.control("ev") != null && st != null && st.doubleValue() > 0)
                r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (int) Math.round(settings.num("ev") / st.doubleValue()));
            if (Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)))
                r.set(CaptureRequest.CONTROL_AE_LOCK, settings.on("aelock"));
        }
        String band = settings.get("banding");
        if (!band.isEmpty()) r.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                band.equals("60") ? CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
                        : band.equals("50") ? CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                        : CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO);

        switch (settings.get("focus")) {
            case "continuous":
                r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                break;
            case "locked":
                r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
                break;
            case "manual":
                Float min = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
                r.set(CaptureRequest.LENS_FOCUS_DISTANCE, settings.num("focusdist") / 100f * (min == null ? 0 : min));
                break;
            default:
                break;
        }

        if (settings.control("wb") != null) r.set(CaptureRequest.CONTROL_AWB_MODE, (int) settings.num("wb"));
        if (Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))
            r.set(CaptureRequest.CONTROL_AWB_LOCK, settings.on("wblock"));
        r.set(CaptureRequest.FLASH_MODE, settings.on("torch") ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);

        String stab = settings.get("stab");
        if (has(c, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON))
            r.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stab.equals("video")
                    ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        if (has(c, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
            r.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, stab.equals("optical")
                    ? CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON : CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF);

        if (settings.control("zoom") != null) {
            float z = settings.num("zoom");
            if (Build.VERSION.SDK_INT >= 30 && c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
                r.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
            } else {
                Rect crop = Settings.cropFor(c, Math.max(1, z));
                if (crop != null) r.set(CaptureRequest.SCALER_CROP_REGION, crop);
            }
        }
    }

    private Range<Integer> fpsRange(CameraCharacteristics c, int fps) {
        Range<Integer>[] all = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (all == null) return null;
        boolean fixed = !settings.get("fpsmode").equals("variable");
        Range<Integer> best = null;
        int bestScore = Integer.MAX_VALUE;
        for (Range<Integer> r : all) {
            int up = r.getUpper(), lo = r.getLower();
            int score = up < fps ? 100000 + (fps - up) * 100 : (up - fps) * 1000;
            score += fixed ? Math.max(0, up - lo) : lo;
            if (score < bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best;
    }

    private void triggerFocus() {
        if (session == null || request == null) return;
        try {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(request.build(), null, gl);
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w("OMC", "foco", e);
        }
    }

    // ---- Quadros ----

    private void onFrame() {
        try {
            long ts = pipe.latch();
            if (device == null) return;
            double interval = 1e9 / Math.max(1, settingsFps);
            if (due == 0 || Math.abs(ts - due) > 1e9) due = ts;
            if (ts + 2_500_000L < due) return;
            due = Math.max(due + interval, ts - interval);
            pipe.render(params, ts);
            frames++;
        } catch (RuntimeException e) {
            Log.e("OMC", "quadro", e);
        }
        long now = System.nanoTime();
        if (now - statsAt > 2_000_000_000L) stats(now);
    }

    private double settingsFps = 30;

    private void stats(long now) {
        double dt = (now - statsAt) / 1e9;
        statsAt = now;
        int f = frames, b = sentBytes.getAndSet(0), d = drops.getAndSet(0);
        frames = 0;
        if (dt > 10 || server.streaming() == 0) return;
        if (encoder != null && currentBps < targetBps && now - lastCongestion > 5_000_000_000L) {
            currentBps = Math.min(targetBps, (int) (currentBps * 1.2));
            encoder.setBitrate(currentBps);
        }
        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        try {
            JSONObject o = new JSONObject().put("t", "stats").put("fps", Math.round(f / dt * 10) / 10.0)
                    .put("kbps", Math.round(b * 8 / dt / 1000)).put("target", currentBps / 1000).put("drops", d)
                    .put("w", output.getWidth()).put("h", output.getHeight())
                    .put("sensor", capture.getWidth() + "×" + capture.getHeight());
            if (bat != null) {
                int scale = Math.max(1, bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
                o.put("battery", bat.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale);
                o.put("charging", bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
                o.put("temp", bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            }
            server.json(o);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void openEncoder() {
        output = settings.outputSize();
        pipe.setOutput(output.getWidth(), output.getHeight());
        targetBps = currentBps = (int) (settings.num("bitrate") * 1_000_000);
        boolean hevc = settings.get("codec").equals("hevc");
        try {
            try {
                encoder = create(hevc);
            } catch (IOException e) {
                // isSizeSupported() nega 1080 em chips que o aceitam, então só ajustamos se a configuração falhar.
                Size a = new Size(output.getWidth() & ~15, output.getHeight() & ~15);
                if (a.equals(output)) throw e;
                Log.w("OMC", "tamanho exato recusado, tentando " + a, e);
                output = a;
                pipe.setOutput(a.getWidth(), a.getHeight());
                encoder = create(hevc);
            }
        } catch (IOException e) {
            Log.w("OMC", "codificador", e);
            if (hevc) {
                message("Este celular não codifica H.265 nesta resolução; usando H.264.");
                set("codec", "h264");
            } else if (!settings.get("resolution").equals("1280x720")) {
                message("Resolução não suportada pelo codificador; usando 720p.");
                set("resolution", "1280x720");
            } else {
                message("Falha no codificador de vídeo: " + e.getMessage());
            }
            return;
        }
        csdHevc = hevc;
        pipe.setEncoder(encoder.surface);
    }

    private Encoder create(boolean hevc) throws IOException {
        csd = null;
        Encoder[] self = new Encoder[1];
        self[0] = new Encoder(hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC,
                output.getWidth(), output.getHeight(), (int) settings.num("fps"), currentBps, new Encoder.Sink() {
            @Override
            public void onConfig(byte[] data) {
                csd = data;
                server.videoConfig(data, hevc);
            }

            @Override
            public void onFrame(byte[] data, boolean key, long pts) {
                sentBytes.addAndGet(data.length);
                if (server.video(data, key, pts) > 0) {
                    drops.incrementAndGet();
                    gl.post(Engine.this::congested);
                }
            }

            @Override
            public void onError() {
                gl.postDelayed(() -> {
                    if (encoder == self[0]) restart();
                }, 500);
            }
        });
        return self[0];
    }

    private void congested() {
        lastCongestion = System.nanoTime();
        if (encoder == null) return;
        if (settings.on("autobitrate")) {
            currentBps = Math.max(500_000, (int) (currentBps * 0.7));
            encoder.setBitrate(currentBps);
        }
        encoder.requestKey();
    }

    private void closeEncoder() {
        if (encoder == null) return;
        pipe.setEncoder(null);
        encoder.release();
        encoder = null;
        csd = null;
    }

    private boolean micVoice;

    private void updateMic() {
        boolean want = started && server.streaming() > 0 && settings.on("mic")
                && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean voice = settings.on("ns");
        if (mic != null && (!want || voice != micVoice)) {
            mic.stop();
            mic = null;
        }
        if (want && mic == null) {
            micVoice = voice;
            mic = new Mic(voice, (d, peak) -> server.audio(d, System.nanoTime() / 1000));
        }
        if (mic != null) mic.gain = settings.num("gain") / 100f;
    }

    // ---- Ajustes ----

    /** Ponto único de mudança: vale para a tela do celular e para o PC. */
    void set(String key, String value) {
        gl.post(() -> apply(key, value));
    }

    private void apply(String key, String value) {
        switch (key) {
            case "reset":
                settings.reset();
                settings.rebuild();
                loadParams();
                pushSchema();
                restart();
                return;
            case "forget":
                server.forgetAll();
                message("PCs autorizados apagados.");
                return;
            case "refocus":
                triggerFocus();
                return;
            default:
                break;
        }
        String old = settings.get(key);
        String v = settings.put(key, value);
        if (v == null) return;
        if (!v.equals(old)) {
            if (key.equals("camera")) {
                settings.rebuild();
                loadParams();
                pushSchema();
                restart();
            } else if (key.equals("resolution") || key.equals("fps") || key.equals("aspect")) {
                loadParams();
                restart();
            } else if (key.equals("codec")) {
                closeEncoder();
                refresh();
            } else if (key.equals("bitrate")) {
                targetBps = currentBps = (int) (settings.num("bitrate") * 1_000_000);
                if (encoder != null) encoder.setBitrate(currentBps);
            } else if (Settings.AUDIO.equals(settings.control(key).group)) {
                updateMic();
            } else {
                loadParams();
                updateRequest();
                if (key.equals("focus") && v.equals("locked")) triggerFocus();
            }
        }
        main.post(() -> {
            Ui u = ui;
            if (u != null) u.onValue(key, v);
        });
        try {
            server.json(new JSONObject().put("t", "val").put("k", key).put("v", v));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void pushSchema() {
        main.post(() -> {
            Ui u = ui;
            if (u != null) u.onSchema();
        });
        try {
            server.json(new JSONObject().put("t", "schema").put("controls", settings.json()));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private float pct(String k) {
        return settings.num(k) / 100f;
    }

    private void loadParams() {
        GlPipeline.Params p = new GlPipeline.Params();
        String rot = settings.get("rotation");
        p.rotation = rot.equals("auto") ? gravity : (int) settings.num("rotation");
        p.mirror = settings.on("mirror");
        p.fit = settings.get("fit").equals("fit");
        p.autoFrame = settings.on("autoframe");
        p.dzoom = Math.max(1, settings.num("dzoom"));
        p.panX = pct("panx");
        p.panY = pct("pany");
        p.filter = (int) settings.num("filter");
        p.amount = pct("amount");
        p.brightness = pct("brightness") * 0.4f;
        p.contrast = (float) Math.pow(2.2, pct("contrast"));
        p.saturation = 1 + pct("saturation") * (settings.num("saturation") > 0 ? 1.2f : 1);
        p.gamma = (float) Math.pow(2, -pct("gamma"));
        p.temperature = pct("temperature");
        p.tint = pct("tint");
        p.sharpness = pct("sharpness");
        p.vignette = pct("vignette");
        p.grain = pct("grain");
        p.smooth = pct("smooth");
        p.sticker = (int) settings.num("sticker");
        p.faceFx = (int) settings.num("facefx");
        p.bg = settings.get("bg");
        p.bgKey = settings.get("bgkey");
        p.bgBlur = pct("bgblur");
        p.chroma = pct("chroma");
        p.edge = pct("edge");
        String color = settings.get("bgcolor");
        p.bgColor = color.isEmpty() ? Color.BLACK : Color.parseColor(color);
        p.text = settings.get("text");
        p.clock = settings.on("clock");
        p.textPos = settings.get("textpos");
        p.textSize = pct("textsize");
        settingsFps = Math.max(1, settings.num("fps"));
        params = p;
    }

    // ---- Imagem de fundo ----

    private File bgFile() {
        return new File(ctx.getFilesDir(), "background");
    }

    private static Bitmap decode(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        o.inSampleSize = 1;
        while (Math.max(o.outWidth, o.outHeight) / o.inSampleSize > 2560) o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    void saveBackground(byte[] data) {
        try (FileOutputStream f = new FileOutputStream(bgFile())) {
            f.write(data);
        } catch (IOException e) {
            message("Não foi possível salvar a imagem de fundo.");
            return;
        }
        Bitmap b = decode(bgFile());
        if (b == null) {
            message("Formato de imagem não reconhecido.");
            return;
        }
        gl.post(() -> {
            if (pipe != null) pipe.setBackgroundImage(b);
            apply("bg", "image");
        });
    }

    List<Control> controls() {
        return settings.list();
    }
}
