package com.blue3dge.omc;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Valores atuais e lista de ajustes suportados pela câmera escolhida. */
final class Settings {
    static final String CAM = "Câmera", LENS = "Lente", COLOR = "Cor", FX = "Filtros", FACE = "Rosto",
            BG = "Fundo", TEXT = "Texto", AUDIO = "Áudio", SYS = "Sistema";

    private static final int[][] SIZES = {{3840, 2160}, {2560, 1440}, {1920, 1080}, {1440, 1080}, {1280, 720},
            {960, 540}, {848, 480}, {640, 480}, {640, 360}};
    private static final int[] RATES = {60, 50, 30, 25, 24, 20, 15, 10};

    final SharedPreferences prefs;
    private final CameraManager cm;
    private volatile Map<String, Control> controls = new LinkedHashMap<>();
    /** Características da câmera (ou lente física) selecionada. */
    volatile CameraCharacteristics chars;

    Settings(Context ctx) {
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        rebuild();
    }

    List<Control> list() {
        return new ArrayList<>(controls.values());
    }

    Control control(String key) {
        return controls.get(key);
    }

    String get(String key) {
        Control c = controls.get(key);
        if (c == null) return "";
        return c.sanitize(prefs.getString(key, c.def));
    }

    float num(String key) {
        try {
            return Float.parseFloat(get(key));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    boolean on(String key) {
        return get(key).equals("1");
    }

    /** Grava e devolve o valor normalizado, ou null se o ajuste não existe. */
    String put(String key, String value) {
        Control c = controls.get(key);
        if (c == null) return null;
        String v = c.sanitize(value);
        prefs.edit().putString(key, v).apply();
        return v;
    }

    void reset() {
        SharedPreferences.Editor e = prefs.edit();
        for (Control c : controls.values()) if (!c.key.equals("camera")) e.remove(c.key);
        e.apply();
    }

    boolean visible(Control c) {
        if (c.dep.isEmpty()) return true;
        boolean neg = c.dep.contains("!=");
        String[] p = c.dep.split(neg ? "!=" : "=", 2);
        if (controls.get(p[0]) == null) return false;
        String cur = get(p[0]);
        boolean hit = false;
        for (String s : p[1].split("\\|")) hit |= s.equals(cur);
        return hit != neg;
    }

    JSONArray json() throws JSONException {
        JSONArray a = new JSONArray();
        for (Control c : controls.values()) a.put(c.json(get(c.key)));
        return a;
    }

    /** Id lógico a abrir; o valor "0/2" significa lente física 2 da câmera lógica 0. */
    String cameraId() {
        return get("camera").split("/")[0];
    }

    String physicalId() {
        String[] p = get("camera").split("/");
        return p.length > 1 ? p[1] : null;
    }

    Size outputSize() {
        String[] p = get("resolution").split("x");
        int w = Integer.parseInt(p[0]), h = Integer.parseInt(p[1]);
        return get("aspect").equals("portrait") ? new Size(h, w) : new Size(w, h);
    }

    private static boolean has(int[] arr, int v) {
        if (arr != null) for (int a : arr) if (a == v) return true;
        return false;
    }

    static boolean has(CameraCharacteristics c, CameraCharacteristics.Key<int[]> k, int v) {
        return c != null && has(c.get(k), v);
    }

    private static String lensLabel(CameraCharacteristics c) {
        Integer f = c.get(CameraCharacteristics.LENS_FACING);
        String s = f == null ? "Câmera" : f == CameraMetadata.LENS_FACING_FRONT ? "Frontal"
                : f == CameraMetadata.LENS_FACING_BACK ? "Traseira" : "Externa";
        float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (fl != null && fl.length > 0 && sz != null && sz.getWidth() > 0) {
            double eq = fl[0] * 43.27 / Math.hypot(sz.getWidth(), sz.getHeight());
            s += String.format(Locale.ROOT, " %d mm", Math.round(eq));
            if (eq < 20) s += " (ultra-wide)";
            else if (eq > 45) s += " (tele)";
        }
        return s;
    }

    /** Refaz a lista de ajustes. Chamar ao trocar de câmera, pois os limites mudam. */
    void rebuild() {
        Map<String, Control> m = new LinkedHashMap<>();
        Control cam = Control.choice(CAM, "camera", "Câmera", "");
        String firstBack = null;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                if (!has(c, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue;
                boolean multi = Build.VERSION.SDK_INT >= 28 && c.getPhysicalCameraIds().size() > 1;
                cam.opt(id, multi ? lensLabel(c) + " · automática" : lensLabel(c));
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                if (firstBack == null && f != null && f == CameraMetadata.LENS_FACING_BACK) firstBack = id;
                if (multi) {
                    for (String pid : c.getPhysicalCameraIds()) {
                        CameraCharacteristics pc = cm.getCameraCharacteristics(pid);
                        if (pc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) != null)
                            cam.opt(id + "/" + pid, lensLabel(pc) + " · só esta lente");
                    }
                }
            }
        } catch (CameraAccessException | IllegalArgumentException ignored) {
            // Lista parcial ainda é utilizável.
        }
        if (!cam.options.isEmpty()) cam.def = firstBack != null ? firstBack : cam.options.get(0)[0];
        add(m, cam);

        String sel = cam.sanitize(prefs.getString("camera", cam.def));
        CameraCharacteristics c = null;
        try {
            if (!sel.isEmpty()) {
                String[] p = sel.split("/");
                c = cm.getCameraCharacteristics(p[p.length - 1]);
            }
        } catch (CameraAccessException | IllegalArgumentException ignored) {
            // Sem características: ficam só os ajustes genéricos.
        }
        boolean physical = sel.contains("/");

        StreamConfigurationMap map = c == null ? null : c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Control res = Control.choice(CAM, "resolution", "Resolução", "1280x720");
        int maxW = 1920, maxH = 1080;
        if (map != null) {
            maxW = maxH = 0;
            Size[] outs = map.getOutputSizes(SurfaceTexture.class);
            if (outs == null) outs = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (outs != null) for (Size s : outs) {
                maxW = Math.max(maxW, s.getWidth());
                maxH = Math.max(maxH, s.getHeight());
            }
        }
        for (int[] s : SIZES) {
            if (s[0] > maxW || s[1] > maxH) continue;
            String name = s[1] == 2160 ? "4K (3840×2160)" : s[1] + "p (" + s[0] + "×" + s[1] + ")";
            res.opt(s[0] + "x" + s[1], name);
            if (s[0] == 1920) res.def = "1920x1080";
        }
        if (res.options.isEmpty()) res.opt("1280x720", "720p (1280×720)");
        res.def = res.sanitize(res.def).isEmpty() ? res.options.get(0)[0] : res.def;
        boolean defListed = false;
        for (String[] o : res.options) defListed |= o[0].equals(res.def);
        if (!defListed) res.def = res.options.get(0)[0];
        add(m, res);

        int maxFps = 30;
        Range<Integer>[] ranges = c == null ? null : c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges != null) for (Range<Integer> r : ranges) maxFps = Math.max(maxFps, r.getUpper());
        Control fps = Control.choice(CAM, "fps", "Quadros por segundo", "30");
        for (int r : RATES) if (r <= maxFps) fps.opt("" + r, r + " fps");
        add(m, fps);
        add(m, Control.choice(CAM, "fpsmode", "Com pouca luz", "fixed", "fixed", "Manter o fps", "variable", "Reduzir o fps e clarear"));
        add(m, Control.range(CAM, "bitrate", "Bit-rate", 0.5, 60, 0.5, 8, "Mbps"));
        add(m, Control.toggle(CAM, "autobitrate", "Reduzir o bit-rate se a rede engasgar", true));
        add(m, Control.choice(CAM, "codec", "Codec", "h264", "h264", "H.264 (compatível)", "hevc", "H.265/HEVC (menos dados)"));
        add(m, Control.choice(CAM, "aspect", "Formato", "landscape", "landscape", "Paisagem", "portrait", "Retrato"));
        add(m, Control.choice(CAM, "rotation", "Rotação", "auto", "auto", "Automática", "0", "0°", "90", "90°", "180", "180°", "270", "270°"));
        add(m, Control.choice(CAM, "fit", "Encaixe", "fill", "fill", "Preencher (corta)", "fit", "Ajustar (barras)"));
        add(m, Control.toggle(CAM, "mirror", "Espelhar", false));

        if (c != null && !physical) {
            float lo = 1, hi = 1;
            Range<Float> zr = Build.VERSION.SDK_INT >= 30 ? c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
            Float mz = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            if (zr != null) {
                lo = zr.getLower();
                hi = zr.getUpper();
            } else if (mz != null) hi = mz;
            if (hi > lo) add(m, Control.range(LENS, "zoom", "Zoom", lo, Math.min(hi, 20), 0.05, 1, "×"));
        }
        add(m, Control.toggle(LENS, "autoframe", "Enquadramento automático (segue o rosto)", false));
        add(m, Control.range(LENS, "dzoom", "Recorte digital", 1, 5, 0.05, 1, "×"));
        add(m, Control.range(LENS, "panx", "Mover na horizontal", -100, 100, 1, 0, "%").dep("autoframe=0"));
        add(m, Control.range(LENS, "pany", "Mover na vertical", -100, 100, 1, 0, "%").dep("autoframe=0"));

        if (c != null) {
            Float minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            boolean manual = has(c, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
            Control af = Control.choice(LENS, "focus", "Foco", "continuous");
            if (has(c, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                af.opt("continuous", "Contínuo");
            if (has(c, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CameraMetadata.CONTROL_AF_MODE_AUTO))
                af.opt("locked", "Travado");
            if (minFocus != null && minFocus > 0
                    && has(c, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CameraMetadata.CONTROL_AF_MODE_OFF))
                af.opt("manual", "Manual");
            if (!af.options.isEmpty()) {
                af.def = af.options.get(0)[0];
                add(m, af);
                add(m, Control.range(LENS, "focusdist", "Distância do foco (0 = longe)", 0, 100, 1, 20, "%").dep("focus=manual"));
                add(m, Control.of(LENS, "refocus", "Focar agora", "button", "").dep("focus=locked"));
            }
            if (Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)))
                add(m, Control.toggle(LENS, "torch", "Lanterna", false));

            Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            boolean manualExp = manual && iso != null && exp != null;
            if (manualExp)
                add(m, Control.choice(LENS, "expo", "Exposição", "auto", "auto", "Automática", "manual", "Manual"));
            Range<Integer> ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            if (ev != null && ev.getUpper() > ev.getLower()) {
                double st = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) == null ? 1
                        : c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP).doubleValue();
                Control e = Control.range(LENS, "ev", "Compensação de exposição", ev.getLower() * st, ev.getUpper() * st, st, 0, "EV");
                add(m, manualExp ? e.dep("expo=auto") : e);
            }
            Control ael = Control.toggle(LENS, "aelock", "Travar exposição", false);
            add(m, manualExp ? ael.dep("expo=auto") : ael);
            if (manualExp) {
                add(m, Control.range(LENS, "iso", "ISO", iso.getLower(), iso.getUpper(), 10, Math.min(400, iso.getUpper()), "").dep("expo=manual"));
                Control sh = Control.choice(LENS, "shutter", "Obturador", "60").dep("expo=manual");
                for (int d : new int[]{15, 24, 30, 50, 60, 100, 120, 200, 250, 500, 1000, 2000, 4000, 8000}) {
                    long ns = 1_000_000_000L / d;
                    if (exp.contains(ns)) sh.opt("" + d, "1/" + d + " s");
                }
                add(m, sh);
            }
            Control band = Control.choice(LENS, "banding", "Anticintilação", "auto");
            int[] bm = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES);
            if (has(bm, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)) band.opt("auto", "Automática");
            if (has(bm, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ)) band.opt("60", "60 Hz (Brasil)");
            if (has(bm, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ)) band.opt("50", "50 Hz");
            if (band.options.size() > 1) {
                band.def = band.options.get(0)[0];
                add(m, band);
            }
            boolean vs = has(c, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            boolean ois = has(c, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
            if (vs || ois) {
                Control st = Control.choice(LENS, "stab", "Estabilização", "off", "off", "Desligada");
                if (ois) st.opt("optical", "Óptica");
                if (vs) st.opt("video", "Eletrônica (mais atraso)");
                add(m, st);
            }
        }

        if (c != null) {
            Control wb = Control.choice(COLOR, "wb", "Balanço de branco", "1");
            int[] am = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
            String[] names = {null, "Automático", "Incandescente", "Fluorescente", "Fluorescente quente", "Luz do dia", "Nublado", "Crepúsculo", "Sombra"};
            if (am != null) for (int a : am) if (a > 0 && a < names.length) wb.opt("" + a, names[a]);
            if (wb.options.size() > 1) add(m, wb);
            add(m, Control.toggle(COLOR, "wblock", "Travar balanço de branco", false));
        }
        add(m, Control.range(COLOR, "brightness", "Brilho", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "contrast", "Contraste", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "saturation", "Saturação", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "gamma", "Sombras (gama)", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "temperature", "Temperatura", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "tint", "Matiz (verde–magenta)", -100, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "sharpness", "Nitidez", 0, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "vignette", "Vinheta", 0, 100, 1, 0, ""));
        add(m, Control.range(COLOR, "grain", "Granulação", 0, 100, 1, 0, ""));

        Control f = Control.choice(FX, "filter", "Filtro", "0");
        for (int i = 0; i < Shaders.FILTERS.length; i++) f.opt("" + i, Shaders.FILTERS[i]);
        add(m, f);
        add(m, Control.range(FX, "amount", "Intensidade", 0, 100, 1, 100, "%").dep("filter!=0"));

        add(m, Control.range(FACE, "smooth", "Suavizar a pele", 0, 100, 1, 0, "%"));
        Control st = Control.choice(FACE, "sticker", "Acessório", "0");
        for (int i = 0; i < Stickers.NAMES.length; i++) st.opt("" + i, Stickers.NAMES[i]);
        add(m, st);
        add(m, Control.choice(FACE, "facefx", "Efeito no rosto", "0", "0", "Nenhum", "1", "Borrar (anônimo)",
                "2", "Olhos grandes", "3", "Cabeção", "4", "Rosto fino"));

        add(m, Control.choice(BG, "bg", "Fundo", "off", "off", "Original", "blur", "Desfocar", "color", "Cor sólida", "image", "Imagem"));
        add(m, Control.choice(BG, "bgkey", "Recorte da pessoa", "ai", "ai", "Inteligência artificial", "green", "Tela verde", "blue", "Tela azul").dep("bg!=off"));
        add(m, Control.range(BG, "bgblur", "Força do desfoque", 5, 100, 1, 50, "%").dep("bg=blur"));
        add(m, Control.of(BG, "bgcolor", "Cor", "color", "#00B140").dep("bg=color"));
        add(m, Control.of(BG, "bgimage", "Escolher imagem", "image", "").dep("bg=image"));
        add(m, Control.range(BG, "chroma", "Tolerância da cor", 5, 100, 1, 40, "%").dep("bgkey=green|blue"));
        add(m, Control.range(BG, "edge", "Suavidade da borda", 0, 100, 1, 35, "%").dep("bg!=off"));

        add(m, Control.of(TEXT, "text", "Texto na imagem", "text", ""));
        add(m, Control.toggle(TEXT, "clock", "Mostrar data e hora", false));
        add(m, Control.choice(TEXT, "textpos", "Posição", "bl", "tl", "Alto, esquerda", "tr", "Alto, direita", "bl", "Baixo, esquerda", "br", "Baixo, direita"));
        add(m, Control.range(TEXT, "textsize", "Tamanho", 2, 12, 0.5, 4, "%"));

        add(m, Control.toggle(AUDIO, "mic", "Enviar o microfone", false));
        add(m, Control.toggle(AUDIO, "ns", "Reduzir ruído e eco", true).dep("mic=1"));
        add(m, Control.range(AUDIO, "gain", "Ganho", 0, 300, 5, 100, "%").dep("mic=1"));

        add(m, Control.toggle(SYS, "dim", "Escurecer a tela do celular", false));
        add(m, Control.of(SYS, "forget", "Esquecer os PCs autorizados", "button", ""));
        add(m, Control.of(SYS, "reset", "Restaurar padrões", "button", ""));

        chars = c;
        controls = m;
    }

    private static void add(Map<String, Control> m, Control c) {
        m.put(c.key, c);
    }

    /** Menor tamanho de captura que cobre o pedido, preferindo a mesma proporção. */
    Size captureSize(Size out) {
        int w = Math.max(out.getWidth(), out.getHeight()), h = Math.min(out.getWidth(), out.getHeight());
        StreamConfigurationMap map = chars == null ? null : chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
        if (sizes == null || sizes.length == 0) return new Size(w, h);
        long wantNs = 1_000_000_000L / Math.max(1, (long) num("fps"));
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            double area = (double) s.getWidth() * s.getHeight() / ((double) w * h);
            double ratio = Math.abs((double) s.getWidth() / s.getHeight() - (double) w / h);
            boolean covers = s.getWidth() >= w && s.getHeight() >= h;
            double score = ratio * 4 + (covers ? area : 10 + 1 / area);
            long dur = map.getOutputMinFrameDuration(SurfaceTexture.class, s);
            if (dur > wantNs * 1.05) score += 5;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /** Recorte do sensor para zoom em aparelhos anteriores ao Android 11. */
    static Rect cropFor(CameraCharacteristics c, float zoom) {
        Rect a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (a == null) return null;
        int w = (int) (a.width() / zoom), h = (int) (a.height() / zoom);
        int x = (a.width() - w) / 2, y = (a.height() - h) / 2;
        return new Rect(x, y, x + w, y + h);
    }
}
