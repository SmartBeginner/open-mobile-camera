package com.blue3dge.omc;

import static android.opengl.GLES20.*;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLUtils;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Processa cada quadro na GPU e desenha no codificador e na prévia. Tudo roda na thread de GL. */
final class GlPipeline {
    /** Cópia numérica dos ajustes, para não interpretar texto a cada quadro. */
    static final class Params {
        int rotation;
        boolean mirror, fit, autoFrame;
        float dzoom = 1, panX, panY;
        int filter;
        float amount, brightness, contrast = 1, saturation = 1, gamma = 1, temperature, tint;
        float sharpness, vignette, grain, smooth;
        int sticker, faceFx;
        String bg = "off", bgKey = "ai";
        float bgBlur, chroma, edge;
        int bgColor;
        String text = "", textPos = "bl";
        boolean clock;
        float textSize = 0.04f;
    }

    private static final class Program {
        final int id;
        private final Map<String, Integer> loc = new HashMap<>();

        Program(String fragment) {
            int v = shader(GL_VERTEX_SHADER, Shaders.VERTEX), f = shader(GL_FRAGMENT_SHADER, fragment);
            id = glCreateProgram();
            glAttachShader(id, v);
            glAttachShader(id, f);
            glBindAttribLocation(id, 0, "aPos");
            glLinkProgram(id);
            int[] ok = new int[1];
            glGetProgramiv(id, GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new RuntimeException("Link: " + glGetProgramInfoLog(id));
            glDeleteShader(v);
            glDeleteShader(f);
        }

        private static int shader(int type, String src) {
            int s = glCreateShader(type);
            glShaderSource(s, src);
            glCompileShader(s);
            int[] ok = new int[1];
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) throw new RuntimeException("Shader: " + glGetShaderInfoLog(s));
            return s;
        }

        int u(String name) {
            Integer l = loc.get(name);
            if (l == null) loc.put(name, l = glGetUniformLocation(id, name));
            return l;
        }
    }

    private static final class Target {
        final int tex, fbo, w, h;

        Target(int w, int h) {
            this.w = w;
            this.h = h;
            tex = newTexture(GL_TEXTURE_2D);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
            int[] f = new int[1];
            glGenFramebuffers(1, f, 0);
            fbo = f[0];
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new RuntimeException("FBO " + w + "x" + h);
        }

        void free() {
            glDeleteFramebuffers(1, new int[]{fbo}, 0);
            glDeleteTextures(1, new int[]{tex}, 0);
        }
    }

    private EGLDisplay dpy;
    private EGLContext ctx;
    private EGLConfig cfg;
    private EGLSurface base, encSurf, prevSurf;
    private int prevW, prevH;

    final SurfaceTexture camTex;
    private final int oes;
    private final FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final Program camera, copy, blur, background;
    private final Map<Integer, Program> effects = new HashMap<>();
    private Target src, comp, out, blurA, blurB, small;
    private int w = 1280, h = 720;
    private int camW = 1920, camH = 1080, sensorOrientation = 90;
    private boolean front;
    private final float[] st = new float[16];

    private final FaceAi ai = new FaceAi();
    private volatile FaceAi.Result pending;
    private List<FaceAi.FaceInfo> faces = new ArrayList<>();
    private long facesAt, lastAi;
    private int maskTex, bgTex, stickerTex, stickerId, textTex;
    private float bgAspect = 1;
    private Bitmap bgBitmap;
    private boolean bgDirty, haveMask;
    private String textKey = "";
    private int textW, textH;
    private ByteBuffer pixels;

    // Enquadramento automático: centro e escala atuais, suavizados.
    private float afX, afY, afS = 1, tgX, tgY, tgS = 1;
    private long lastFrameNs;
    private float[] crop = {0, 0, 1, 1, 1};

    GlPipeline() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new RuntimeException("eglInitialize");
        int[] attr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] cs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0) || n[0] == 0) throw new RuntimeException("eglChooseConfig");
        cfg = cs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        base = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        makeCurrent(base);
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, quad);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glDisable(GL_DEPTH_TEST);
        camera = new Program(Shaders.CAMERA);
        copy = new Program(Shaders.COPY);
        blur = new Program(Shaders.BLUR);
        background = new Program(Shaders.BACKGROUND);
        oes = newTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
        camTex = new SurfaceTexture(oes);
        maskTex = newTexture(GL_TEXTURE_2D);
        bgTex = newTexture(GL_TEXTURE_2D);
        stickerTex = newTexture(GL_TEXTURE_2D);
        textTex = newTexture(GL_TEXTURE_2D);
    }

    private static int newTexture(int target) {
        int[] t = new int[1];
        glGenTextures(1, t, 0);
        glBindTexture(target, t[0]);
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return t[0];
    }

    private void makeCurrent(EGLSurface s) {
        if (!EGL14.eglMakeCurrent(dpy, s, s, ctx)) throw new RuntimeException("eglMakeCurrent " + EGL14.eglGetError());
    }

    private EGLSurface window(Surface s) {
        EGLSurface e = EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
        return e == EGL14.EGL_NO_SURFACE ? null : e;
    }

    private void drop(EGLSurface s) {
        makeCurrent(base);
        if (s != null) EGL14.eglDestroySurface(dpy, s);
    }

    void setEncoder(Surface s) {
        drop(encSurf);
        encSurf = s == null ? null : window(s);
    }

    void setPreview(Surface s, int pw, int ph) {
        drop(prevSurf);
        prevSurf = s == null ? null : window(s);
        prevW = pw;
        prevH = ph;
        if (prevSurf != null) {
            makeCurrent(prevSurf);
            EGL14.eglSwapInterval(dpy, 0);
            makeCurrent(base);
        }
    }

    void setCamera(int width, int height, int orientation, boolean isFront) {
        camW = width;
        camH = height;
        sensorOrientation = orientation;
        front = isFront;
        camTex.setDefaultBufferSize(width, height);
        faces = new ArrayList<>();
        haveMask = false;
        tgX = tgY = afX = afY = 0;
        tgS = afS = 1;
    }

    void setOutput(int width, int height) {
        if (src != null && w == width && h == height) return;
        w = width;
        h = height;
        makeCurrent(base);
        for (Target t : new Target[]{src, comp, out, blurA, blurB, small}) if (t != null) t.free();
        src = new Target(w, h);
        comp = new Target(w, h);
        out = new Target(w, h);
        float q = 270f / Math.min(w, h);
        blurA = new Target(Math.round(w * q), Math.round(h * q));
        blurB = new Target(blurA.w, blurA.h);
        float k = 384f / Math.max(w, h);
        small = new Target(Math.round(w * k), Math.round(h * k));
        pixels = ByteBuffer.allocateDirect(small.w * small.h * 4).order(ByteOrder.nativeOrder());
        haveMask = false;
        textKey = "";
    }

    void setBackgroundImage(Bitmap b) {
        bgBitmap = b;
        bgDirty = true;
    }

    /** Descarta o quadro da câmera sem desenhar (limite de fps). */
    long latch() {
        makeCurrent(base);
        camTex.updateTexImage();
        camTex.getTransformMatrix(st);
        return camTex.getTimestamp();
    }

    private void use(Program p, Target t) {
        glBindFramebuffer(GL_FRAMEBUFFER, t.fbo);
        glViewport(0, 0, t.w, t.h);
        glUseProgram(p.id);
        full(p, false);
    }

    private static void full(Program p, boolean flip) {
        rect(p, 0.5f, 0.5f, 1, 1, 0, 1, flip);
    }

    private static void rect(Program p, float cx, float cy, float rw, float rh, float roll, float aspect, boolean flip) {
        glUniform4f(p.u("uRect"), cx, cy, rw, rh);
        glUniform1f(p.u("uRoll"), roll);
        glUniform1f(p.u("uAspect"), aspect);
        glUniform1f(p.u("uFlip"), flip ? 1 : 0);
    }

    private static void bind(int unit, int target, int tex) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(target, tex);
    }

    private static void draw() {
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    /** Desenha o último quadro obtido por {@link #latch()}. */
    void render(Params p, long tsNs) {
        makeCurrent(base);
        glDisable(GL_BLEND);
        takeAiResult();
        drawCamera(p, tsNs);
        boolean aiMask = !p.bg.equals("off") && p.bgKey.equals("ai");
        boolean wantFaces = p.autoFrame || p.sticker > 0 || p.faceFx > 0;
        if (!aiMask) haveMask = false;
        if (!wantFaces || System.nanoTime() - facesAt > 700_000_000L) faces = new ArrayList<>();
        if ((aiMask || wantFaces) && ai.idle() && System.nanoTime() - lastAi > 30_000_000L) runAi(wantFaces, aiMask);

        Target cur = src;
        if (!p.bg.equals("off") && (haveMask || !aiMask)) {
            drawBackground(p);
            cur = comp;
        }
        drawEffect(p, cur);
        drawOverlays(p);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        if (encSurf != null) {
            makeCurrent(encSurf);
            present(0, 0, w, h);
            EGLExt.eglPresentationTimeANDROID(dpy, encSurf, tsNs);
            if (!EGL14.eglSwapBuffers(dpy, encSurf)) Log.w("OMC", "swap do codificador falhou");
        }
        if (prevSurf != null && prevW > 0 && prevH > 0) {
            makeCurrent(prevSurf);
            glClearColor(0, 0, 0, 1);
            glClear(GL_COLOR_BUFFER_BIT);
            float s = Math.min((float) prevW / w, (float) prevH / h);
            int vw = Math.round(w * s), vh = Math.round(h * s);
            present((prevW - vw) / 2, (prevH - vh) / 2, vw, vh);
            EGL14.eglSwapBuffers(dpy, prevSurf);
        }
        makeCurrent(base);
    }

    private void present(int x, int y, int vw, int vh) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glDisable(GL_BLEND);
        glViewport(x, y, vw, vh);
        glUseProgram(copy.id);
        full(copy, false);
        bind(0, GL_TEXTURE_2D, out.tex);
        glUniform1i(copy.u("uTex"), 0);
        draw();
    }

    private void drawCamera(Params p, long tsNs) {
        // A matriz do SurfaceTexture já deixa a imagem em pé na posição natural do aparelho.
        boolean swap = sensorOrientation % 180 != 0;
        float nw = swap ? camH : camW, nh = swap ? camW : camH;
        boolean turned = p.rotation % 180 != 0;
        float ra = turned ? nh / nw : nw / nh, oa = (float) w / h;
        float sx = 1, sy = 1;
        if ((oa > ra) != p.fit) sy = ra / oa;
        else sx = oa / ra;

        float dt = Math.min(0.2f, Math.max(0, (tsNs - lastFrameNs) / 1e9f));
        lastFrameNs = tsNs;
        if (p.autoFrame) {
            if (System.nanoTime() - facesAt > 2_500_000_000L) {
                tgX = tgY = 0;
                tgS = 1;
            }
            float k = 1 - (float) Math.exp(-dt / 0.6f);
            afX += (tgX - afX) * k;
            afY += (tgY - afY) * k;
            afS += (tgS - afS) * k;
        } else {
            afX = afY = tgX = tgY = 0;
            afS = tgS = 1;
        }
        float cw = sx * afS / p.dzoom, ch = sy * afS / p.dzoom;
        float mx = Math.max(0, (1 - cw) / 2), my = Math.max(0, (1 - ch) / 2);
        float cx = p.autoFrame ? clamp(afX, mx) : p.panX * mx;
        float cy = p.autoFrame ? clamp(afY, my) : p.panY * my;
        // A câmera frontal chega espelhada; por padrão enviamos a imagem real.
        float mirror = front != p.mirror ? -1 : 1;
        if (!p.autoFrame) cx *= mirror;
        crop = new float[]{cx, cy, cw, ch, mirror};

        use(camera, src);
        bind(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
        glUniform1i(camera.u("uTex"), 0);
        glUniformMatrix4fv(camera.u("uSt"), 1, false, st, 0);
        glUniform4f(camera.u("uCrop"), cx, cy, cw, ch);
        double a = Math.toRadians(p.rotation);
        glUniform2f(camera.u("uRot"), Math.round(Math.cos(a)), Math.round(Math.sin(a)));
        glUniform1f(camera.u("uMirror"), mirror);
        draw();
    }

    private static float clamp(float v, float m) {
        return Math.max(-m, Math.min(m, v));
    }

    private void runAi(boolean wantFaces, boolean wantMask) {
        lastAi = System.nanoTime();
        glBindFramebuffer(GL_FRAMEBUFFER, small.fbo);
        glViewport(0, 0, small.w, small.h);
        glUseProgram(copy.id);
        full(copy, true);
        bind(0, GL_TEXTURE_2D, src.tex);
        glUniform1i(copy.u("uTex"), 0);
        draw();
        pixels.rewind();
        glReadPixels(0, 0, small.w, small.h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        pixels.rewind();
        Bitmap b = Bitmap.createBitmap(small.w, small.h, Bitmap.Config.ARGB_8888);
        b.copyPixelsFromBuffer(pixels);
        ai.submit(b, wantFaces, wantMask, crop.clone(), r -> pending = r);
    }

    private void takeAiResult() {
        FaceAi.Result r = pending;
        if (r == null) return;
        pending = null;
        if (!r.faces.isEmpty()) {
            facesAt = System.nanoTime();
            smoothFaces(r.faces);
            FaceAi.FaceInfo f = r.faces.get(0);
            float[] c = r.crop;
            float scale = f.radius * c[3];
            tgS = Math.max(0.3f, Math.min(1, scale / 0.17f));
            tgX = (f.cx - 0.5f) * c[4] * c[2] + c[0];
            tgY = (0.5f - f.cy) * c[3] + c[1] - tgS * 0.06f;
        }
        if (r.mask != null) {
            bind(0, GL_TEXTURE_2D, maskTex);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, r.maskW, r.maskH, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, r.mask);
            haveMask = true;
        }
    }

    /** Média com a detecção anterior quando o rosto quase não se mexeu, para o acessório não tremer. */
    private void smoothFaces(List<FaceAi.FaceInfo> now) {
        for (FaceAi.FaceInfo f : now) {
            for (FaceAi.FaceInfo o : faces) {
                double d = Math.hypot(f.cx - o.cx, f.cy - o.cy) / Math.max(0.01, f.radius);
                if (d > 0.5) continue;
                float k = (float) Math.min(1, 0.35 + d * 4);
                f.cx = o.cx + (f.cx - o.cx) * k;
                f.cy = o.cy + (f.cy - o.cy) * k;
                f.radius = o.radius + (f.radius - o.radius) * k;
                f.lx = o.lx + (f.lx - o.lx) * k;
                f.ly = o.ly + (f.ly - o.ly) * k;
                f.rx = o.rx + (f.rx - o.rx) * k;
                f.ry = o.ry + (f.ry - o.ry) * k;
                f.eyeDist = o.eyeDist + (f.eyeDist - o.eyeDist) * k;
                f.roll = o.roll + (f.roll - o.roll) * k;
                break;
            }
        }
        faces = now;
    }

    private void drawBackground(Params p) {
        boolean color = p.bg.equals("color");
        float ux = 1, uy = 1;
        int bg = blurA.tex;
        if (p.bg.equals("image")) {
            if (bgDirty) {
                bgDirty = false;
                if (bgBitmap != null) {
                    bind(0, GL_TEXTURE_2D, bgTex);
                    GLUtils.texImage2D(GL_TEXTURE_2D, 0, bgBitmap, 0);
                    bgAspect = (float) bgBitmap.getWidth() / bgBitmap.getHeight();
                }
            }
            if (bgBitmap == null) color = true;
            else {
                float oa = (float) w / h;
                if (oa > bgAspect) uy = bgAspect / oa;
                else ux = oa / bgAspect;
                uy = -uy;
                bg = bgTex;
            }
        } else if (!color) {
            glUseProgram(copy.id);
            use(copy, blurA);
            bind(0, GL_TEXTURE_2D, src.tex);
            glUniform1i(copy.u("uTex"), 0);
            draw();
            int passes = 1 + Math.round(p.bgBlur * 4);
            for (int i = 0; i < passes; i++) {
                float s = 0.6f + p.bgBlur * (1 + i * 0.7f);
                blurPass(blurA, blurB, s / blurA.w, 0);
                blurPass(blurB, blurA, 0, s / blurA.h);
            }
        }
        use(background, comp);
        bind(0, GL_TEXTURE_2D, src.tex);
        bind(1, GL_TEXTURE_2D, bg);
        bind(2, GL_TEXTURE_2D, maskTex);
        glUniform1i(background.u("uTex"), 0);
        glUniform1i(background.u("uBg"), 1);
        glUniform1i(background.u("uMask"), 2);
        glUniform4f(background.u("uBgCrop"), ux, uy, 0, 0);
        glUniform3f(background.u("uColor"), Color.red(p.bgColor) / 255f, Color.green(p.bgColor) / 255f, Color.blue(p.bgColor) / 255f);
        glUniform1f(background.u("uKey"), p.bgKey.equals("green") ? 1 : p.bgKey.equals("blue") ? 2 : 0);
        glUniform1f(background.u("uMode"), color ? 1 : 0);
        glUniform1f(background.u("uEdge"), 0.02f + p.edge * 0.46f);
        glUniform1f(background.u("uTol"), p.chroma);
        draw();
    }

    private void blurPass(Target from, Target to, float dx, float dy) {
        use(blur, to);
        bind(0, GL_TEXTURE_2D, from.tex);
        glUniform1i(blur.u("uTex"), 0);
        glUniform2f(blur.u("uDir"), dx, dy);
        draw();
    }

    private void drawEffect(Params p, Target from) {
        Program e = effects.get(p.filter);
        if (e == null) effects.put(p.filter, e = new Program(Shaders.effect(p.filter)));
        use(e, out);
        bind(0, GL_TEXTURE_2D, from.tex);
        glUniform1i(e.u("uTex"), 0);
        glUniform2f(e.u("uPx"), 1f / w, 1f / h);
        glUniform1f(e.u("uTime"), (System.currentTimeMillis() % 100000) / 1000f);
        glUniform1f(e.u("uAmt"), p.amount);
        glUniform4f(e.u("uAdj"), p.brightness, p.contrast, p.saturation, p.temperature);
        glUniform4f(e.u("uAdj2"), p.sharpness, p.vignette, p.grain, p.smooth);
        glUniform2f(e.u("uAdj3"), p.gamma, p.tint);
        int n = Math.min(3, faces.size());
        float[] f = new float[12];
        for (int i = 0; i < n; i++) {
            FaceAi.FaceInfo a = faces.get(i);
            f[i * 4] = a.cx;
            f[i * 4 + 1] = 1 - a.cy;
            f[i * 4 + 2] = a.radius;
            f[i * 4 + 3] = a.roll;
        }
        glUniform4fv(e.u("uFace"), 3, f, 0);
        if (n > 0) {
            FaceAi.FaceInfo a = faces.get(0);
            glUniform4f(e.u("uEyes"), a.lx, 1 - a.ly, a.rx, 1 - a.ry);
        }
        glUniform1f(e.u("uFaces"), n);
        glUniform1f(e.u("uFaceFx"), p.faceFx);
        draw();
    }

    private void drawOverlays(Params p) {
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glBindFramebuffer(GL_FRAMEBUFFER, out.fbo);
        glViewport(0, 0, w, h);
        glUseProgram(copy.id);
        glUniform1i(copy.u("uTex"), 0);
        float asp = (float) w / h;
        if (p.sticker > 0 && !faces.isEmpty()) {
            if (stickerId != p.sticker) {
                stickerId = p.sticker;
                Bitmap b = Stickers.draw(stickerId);
                bind(0, GL_TEXTURE_2D, stickerTex);
                GLUtils.texImage2D(GL_TEXTURE_2D, 0, b, 0);
                b.recycle();
            }
            bind(0, GL_TEXTURE_2D, stickerTex);
            float[] pl = Stickers.PLACE[stickerId];
            for (FaceAi.FaceInfo f : faces) {
                float c = (float) Math.cos(f.roll), s = (float) Math.sin(f.roll), e = f.eyeDist;
                float x = (f.lx + f.rx) / 2 * asp + (pl[0] * c - pl[1] * s) * e;
                float y = (f.ly + f.ry) / 2 + (pl[0] * s + pl[1] * c) * e;
                rect(copy, x / asp, 1 - y, pl[2] * e, pl[2] * e, -f.roll, asp, true);
                draw();
            }
        }
        String t = p.text;
        if (p.clock) {
            String now = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(new Date());
            t = t.isEmpty() ? now : t + "  " + now;
        }
        if (!t.isEmpty()) {
            drawTextTexture(t, Math.max(12, Math.round(p.textSize * h)));
            float tw = (float) textW / h, th = (float) textH / h, m = 0.03f;
            float x = p.textPos.endsWith("l") ? m + tw / 2 : asp - m - tw / 2;
            float y = p.textPos.startsWith("t") ? 1 - m - th / 2 : m + th / 2;
            bind(0, GL_TEXTURE_2D, textTex);
            rect(copy, x / asp, y, tw, th, 0, asp, true);
            draw();
        }
        glDisable(GL_BLEND);
    }

    private void drawTextTexture(String t, int px) {
        String key = px + "|" + t;
        if (key.equals(textKey)) return;
        textKey = key;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        p.setTextSize(px);
        int maxW = Math.round(w - 0.06f * h);
        float tw = p.measureText(t);
        if (tw + px > maxW) p.setTextSize(px * (maxW - px) / tw);
        Paint.FontMetrics fm = p.getFontMetrics();
        int pad = px / 3;
        textW = Math.max(1, (int) Math.ceil(p.measureText(t)) + pad * 2);
        textH = Math.max(1, (int) Math.ceil(fm.descent - fm.ascent) + pad);
        Bitmap b = Bitmap.createBitmap(textW, textH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(Color.argb(120, 0, 0, 0));
        c.drawRoundRect(0, 0, textW, textH, pad, pad, bg);
        p.setColor(Color.WHITE);
        c.drawText(t, pad, pad / 2f - fm.ascent, p);
        bind(0, GL_TEXTURE_2D, textTex);
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, b, 0);
        b.recycle();
    }
}
