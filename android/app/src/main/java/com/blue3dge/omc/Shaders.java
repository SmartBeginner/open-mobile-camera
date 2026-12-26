package com.blue3dge.omc;

/** Shaders GLSL ES 1.00. Textura e posição usam origem embaixo, à esquerda. */
final class Shaders {
    private Shaders() {
    }

    static final String[] FILTERS = {"Nenhum", "Preto e branco", "Noir", "Sépia", "Vívido", "Quente", "Frio",
            "Vintage", "Cinema", "Sonho", "Duotom", "Negativo", "Pôster", "Desenho", "Esboço", "Quadrinhos",
            "Pixel", "Térmico", "Visão noturna", "Glitch", "VHS", "Relevo", "Olho de peixe", "Redemoinho",
            "Caleidoscópio", "Espelho duplo", "Neon", "Arco-íris"};

    static final String VERTEX = """
            attribute vec2 aPos;
            varying vec2 vUv;
            uniform vec4 uRect;
            uniform float uRoll;
            uniform float uAspect;
            uniform float uFlip;
            void main() {
                vUv = vec2(aPos.x, uFlip > 0.5 ? 1.0 - aPos.y : aPos.y);
                vec2 p = (aPos - 0.5) * uRect.zw;
                float c = cos(uRoll), s = sin(uRoll);
                p = vec2(p.x * c - p.y * s, p.x * s + p.y * c);
                p.x /= uAspect;
                gl_Position = vec4((uRect.xy + p) * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    /** Câmera -> quadro de saída: espelho, recorte, rotação e matriz do SurfaceTexture. */
    static final String CAMERA = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vUv;
            uniform samplerExternalOES uTex;
            uniform mat4 uSt;
            uniform vec4 uCrop;
            uniform vec2 uRot;
            uniform float uMirror;
            void main() {
                vec2 p = vUv - 0.5;
                p.x *= uMirror;
                p = p * uCrop.zw + uCrop.xy;
                vec2 q = vec2(p.x * uRot.x - p.y * uRot.y, p.x * uRot.y + p.y * uRot.x) + 0.5;
                if (abs(p.x) > 0.5 || abs(p.y) > 0.5) gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                else gl_FragColor = vec4(texture2D(uTex, (uSt * vec4(q, 0.0, 1.0)).xy).rgb, 1.0);
            }
            """;

    static final String COPY = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            void main() { gl_FragColor = texture2D(uTex, vUv); }
            """;

    static final String BLUR = """
            precision highp float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uDir;
            void main() {
                vec4 c = texture2D(uTex, vUv) * 0.1964826;
                c += (texture2D(uTex, vUv + uDir * 1.4117647) + texture2D(uTex, vUv - uDir * 1.4117647)) * 0.2969069;
                c += (texture2D(uTex, vUv + uDir * 3.2941176) + texture2D(uTex, vUv - uDir * 3.2941176)) * 0.0944704;
                c += (texture2D(uTex, vUv + uDir * 5.1764706) + texture2D(uTex, vUv - uDir * 5.1764706)) * 0.0103814;
                gl_FragColor = c;
            }
            """;

    /** Troca o fundo. uKey: 0 = máscara da IA, 1 = verde, 2 = azul. uMode: 0 = textura, 1 = cor. */
    static final String BACKGROUND = """
            precision highp float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform sampler2D uBg;
            uniform sampler2D uMask;
            uniform vec4 uBgCrop;
            uniform vec3 uColor;
            uniform float uKey;
            uniform float uMode;
            uniform float uEdge;
            uniform float uTol;
            void main() {
                vec3 c = texture2D(uTex, vUv).rgb;
                float m;
                if (uKey < 0.5) {
                    m = texture2D(uMask, vec2(vUv.x, 1.0 - vUv.y)).r;
                    m = smoothstep(0.5 - uEdge, 0.5 + uEdge, m);
                } else {
                    float k = uKey < 1.5 ? c.g - max(c.r, c.b) : c.b - max(c.r, c.g);
                    float t = 0.45 * (1.0 - uTol) + 0.02;
                    m = 1.0 - smoothstep(t, t + 0.02 + uEdge * 0.5, k);
                    if (uKey < 1.5) c.g = min(c.g, max(c.r, c.b) + t);
                    else c.b = min(c.b, max(c.r, c.g) + t);
                }
                vec3 b = uMode < 0.5 ? texture2D(uBg, (vUv - 0.5) * uBgCrop.xy + 0.5).rgb : uColor;
                gl_FragColor = vec4(mix(b, c, m), 1.0);
            }
            """;

    /** Efeitos finais. O número do filtro entra como #define F para compilar só o trecho usado. */
    private static final String EFFECT = """
            precision highp float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uPx;
            uniform float uTime;
            uniform float uAmt;
            uniform vec4 uAdj;
            uniform vec4 uAdj2;
            uniform vec2 uAdj3;
            uniform vec4 uFace[3];
            uniform vec4 uEyes;
            uniform float uFaces;
            uniform float uFaceFx;

            float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
            float rnd(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
            vec3 tx(vec2 p) { return texture2D(uTex, clamp(p, 0.0, 1.0)).rgb; }
            float lt(vec2 p) { return luma(tx(p)); }

            // Amplia (k > 0) ou reduz (k < 0) em torno de um ponto.
            vec2 bulge(vec2 p, vec2 c, vec2 r, float k) {
                vec2 d = (p - c) / r;
                float l = length(d);
                if (l >= 1.0) return p;
                float s = 1.0 - k * (1.0 - l * l) * (1.0 - l * l);
                return c + (p - c) * s;
            }

            vec2 warp(vec2 p) {
                float asp = uPx.y / uPx.x;
                if (uFaceFx > 1.5 && uFaces > 0.5) {
                    float r = uFace[0].z;
                    if (uFaceFx < 2.5) {
                        vec2 er = vec2(r * 0.42 / asp, r * 0.42);
                        p = bulge(p, uEyes.xy, er, 0.45);
                        p = bulge(p, uEyes.zw, er, 0.45);
                    } else if (uFaceFx < 3.5) {
                        p = bulge(p, uFace[0].xy, vec2(r * 2.0 / asp, r * 2.0), 0.5);
                    } else {
                        vec2 d = (p - uFace[0].xy) / vec2(r * 1.7 / asp, r * 1.7);
                        float l = length(d);
                        if (l < 1.0) p.x = uFace[0].x + (p.x - uFace[0].x) * (1.0 + 0.45 * (1.0 - l * l) * (1.0 - l * l));
                    }
                }
            #if F == 22
                vec2 q = (p - 0.5) * vec2(asp, 1.0);
                float r2 = length(q) / length(vec2(asp, 1.0) * 0.5);
                p = 0.5 + (p - 0.5) * mix(1.0, 0.45 + 0.55 * r2 * r2, uAmt);
            #elif F == 23
                vec2 q = (p - 0.5) * vec2(asp, 1.0);
                float a = uAmt * 3.0 * pow(max(0.0, 1.0 - length(q) / 0.6), 2.0);
                q = vec2(q.x * cos(a) - q.y * sin(a), q.x * sin(a) + q.y * cos(a));
                p = q / vec2(asp, 1.0) + 0.5;
            #elif F == 24
                vec2 q = (p - 0.5) * vec2(asp, 1.0);
                float n = 6.2831853 / 6.0;
                float a = abs(mod(atan(q.y, q.x) + n * 0.5, n) - n * 0.5);
                p = mix(p, length(q) * vec2(cos(a), sin(a)) / vec2(asp, 1.0) + 0.5, step(0.01, uAmt));
            #elif F == 25
                p.x = mix(p.x, p.x < 0.5 ? p.x : 1.0 - p.x, step(0.01, uAmt));
            #elif F == 16
                vec2 g = vec2(mix(1.0, 24.0, uAmt)) * uPx * max(1.0, 0.0013 / uPx.y);
                p = (floor(p / g) + 0.5) * g;
            #elif F == 19
                float t = floor(uTime * 9.0);
                float band = floor(p.y * 18.0);
                float on = step(0.80, rnd(vec2(band, t)));
                p.x += on * (rnd(vec2(t, band)) - 0.5) * 0.14 * uAmt;
            #elif F == 20
                p.x += (sin(p.y * 90.0 + uTime * 6.0) * 0.0012 + (rnd(vec2(floor(p.y * 240.0), floor(uTime * 20.0))) - 0.5) * 0.004) * uAmt;
            #endif
                return p;
            }

            float edge(vec2 p) {
                vec2 e = max(uPx, vec2(uPx.x / uPx.y, 1.0) * 0.0009);
                float a = lt(p + vec2(-e.x, -e.y)), b = lt(p + vec2(0.0, -e.y)), c = lt(p + vec2(e.x, -e.y));
                float d = lt(p + vec2(-e.x, 0.0)), f = lt(p + vec2(e.x, 0.0));
                float g = lt(p + vec2(-e.x, e.y)), h = lt(p + vec2(0.0, e.y)), i = lt(p + vec2(e.x, e.y));
                float gx = c + 2.0 * f + i - a - 2.0 * d - g;
                float gy = g + 2.0 * h + i - a - 2.0 * b - c;
                return sqrt(gx * gx + gy * gy);
            }

            vec3 hue(float h) { return clamp(abs(mod(h * 6.0 + vec3(0.0, 4.0, 2.0), 6.0) - 3.0) - 1.0, 0.0, 1.0); }

            // Suaviza preservando bordas: amostras parecidas com o centro pesam mais.
            vec3 smoothSkin(vec2 p, vec3 c, float k) {
                vec3 sum = c;
                float w = 1.0;
                vec2 r = vec2(uPx.x / uPx.y, 1.0) * 0.0085;
                for (int i = 0; i < 16; i++) {
                    float a = float(i) * 2.3999632;
                    vec3 s = tx(p + vec2(cos(a), sin(a)) * r * sqrt((float(i) + 0.5) / 16.0));
                    vec3 d = s - c;
                    float g = exp(-dot(d, d) * 90.0);
                    sum += s * g;
                    w += g;
                }
                float skin = smoothstep(0.02, 0.12, c.r - c.b) * smoothstep(0.12, 0.3, c.r);
                return mix(c, sum / w, k * mix(0.25, 1.0, skin));
            }

            vec3 look(vec2 p, vec3 c) {
                float l = luma(c);
            #if F == 1
                return vec3(l);
            #elif F == 2
                return vec3(smoothstep(0.12, 0.85, l)) * (1.0 - 0.6 * smoothstep(0.3, 0.8, length(p - 0.5)));
            #elif F == 3
                return vec3(l) * vec3(1.12, 0.92, 0.68) + vec3(0.04, 0.02, 0.0);
            #elif F == 4
                c = mix(vec3(l), c, 1.55);
                return mix(c, c * c * (3.0 - 2.0 * c), 0.45);
            #elif F == 5
                return c * vec3(1.12, 1.02, 0.84) + vec3(0.02, 0.01, 0.0);
            #elif F == 6
                return c * vec3(0.86, 1.0, 1.14) + vec3(0.0, 0.01, 0.03);
            #elif F == 7
                c = mix(vec3(l), c, 0.7) * vec3(1.05, 0.98, 0.82);
                return c * 0.85 + vec3(0.09, 0.07, 0.08);
            #elif F == 8
                c = mix(c, c * c * (3.0 - 2.0 * c), 0.5);
                return c + mix(vec3(-0.05, 0.02, 0.07), vec3(0.08, 0.02, -0.07), smoothstep(0.2, 0.8, l));
            #elif F == 9
                vec3 g = vec3(0.0);
                for (int i = 0; i < 12; i++) {
                    float a = float(i) * 2.3999632;
                    g += tx(p + vec2(cos(a) * uPx.x / uPx.y, sin(a)) * 0.03 * sqrt((float(i) + 0.5) / 12.0));
                }
                g /= 12.0;
                return 1.0 - (1.0 - c * 0.85) * (1.0 - g * g * 0.8);
            #elif F == 10
                return mix(vec3(0.13, 0.05, 0.38), vec3(1.0, 0.72, 0.35), smoothstep(0.05, 0.9, l));
            #elif F == 11
                return 1.0 - c;
            #elif F == 12
                return floor(c * 5.0 + 0.5) / 5.0;
            #elif F == 13
                vec3 s = smoothSkin(p, c, 1.0);
                float q = (floor(luma(s) * 6.0) + 0.5) / 6.0;
                s = mix(vec3(q), s * (q / max(luma(s), 0.03)), 1.25);
                return s * (1.0 - smoothstep(0.25, 0.6, edge(p)));
            #elif F == 14
                return vec3(1.0 - smoothstep(0.05, 0.55, edge(p))) * vec3(0.98, 0.97, 0.94);
            #elif F == 15
                vec2 q = p / vec2(uPx.x / uPx.y, 1.0) * 110.0;
                q = vec2(q.x - q.y, q.x + q.y) * 0.7071;
                float dotv = length(fract(q) - 0.5);
                vec3 s = floor(c * 4.0 + 0.5) / 4.0;
                s *= mix(0.62, 1.0, smoothstep(0.0, 0.08, dotv - (1.0 - l) * 0.55));
                return s * (1.0 - smoothstep(0.3, 0.6, edge(p)));
            #elif F == 17
                vec3 a = mix(vec3(0.0, 0.0, 0.3), vec3(0.6, 0.0, 0.6), smoothstep(0.0, 0.3, l));
                a = mix(a, vec3(1.0, 0.3, 0.0), smoothstep(0.3, 0.6, l));
                a = mix(a, vec3(1.0, 0.9, 0.2), smoothstep(0.6, 0.85, l));
                return mix(a, vec3(1.0), smoothstep(0.85, 1.0, l));
            #elif F == 18
                float n = rnd(p + fract(uTime)) * 0.18;
                float scan = 0.88 + 0.12 * sin(p.y * 700.0);
                return vec3(0.12, 1.0, 0.25) * (pow(l, 0.6) * 1.1 + n) * scan * (1.0 - 0.7 * smoothstep(0.35, 0.75, length(p - 0.5)));
            #elif F == 19
                float s = 0.006 + 0.012 * step(0.85, rnd(vec2(floor(uTime * 7.0), 3.0)));
                return vec3(tx(p + vec2(s, 0.0)).r, c.g, tx(p - vec2(s, 0.0)).b);
            #elif F == 20
                vec3 s = vec3(tx(p + vec2(0.004, 0.0)).r, c.g, tx(p - vec2(0.004, 0.0)).b);
                s = mix(vec3(luma(s)), s, 0.75) + (rnd(p + fract(uTime)) - 0.5) * 0.12;
                return s * (0.92 + 0.08 * sin(p.y * 1100.0)) + vec3(0.03, 0.0, 0.05);
            #elif F == 21
                vec2 e = max(uPx, vec2(uPx.x / uPx.y, 1.0) * 0.001);
                return vec3(0.5 + (lt(p + e) - lt(p - e)) * 2.0);
            #elif F == 26
                float e = smoothstep(0.1, 0.7, edge(p));
                return c * 0.12 + hue(fract(p.x * 0.5 + p.y * 0.3 + uTime * 0.05)) * e * 1.3;
            #elif F == 27
                return mix(c, vec3(l) * 0.35 + hue(fract(p.x * 0.6 + p.y * 0.4 + uTime * 0.08)) * (0.25 + l * 0.75), 0.6);
            #else
                return c;
            #endif
            }

            void main() {
                float asp = uPx.y / uPx.x;
                vec2 p = warp(vUv);
                if (uFaceFx > 0.5 && uFaceFx < 1.5) {
                    for (int i = 0; i < 3; i++) {
                        if (float(i) >= uFaces) break;
                        vec2 d = (vUv - uFace[i].xy) * vec2(asp, 1.0) / (uFace[i].z * 1.35);
                        if (length(d) < 1.0) {
                            vec2 g = vec2(1.0 / asp, 1.0) * uFace[i].z * 0.3;
                            p = (floor(vUv / g) + 0.5) * g;
                        }
                    }
                }
                vec3 c = tx(p);
                if (uAdj2.w > 0.0) c = smoothSkin(p, c, uAdj2.w);
                if (uAdj2.x > 0.0) {
                    vec2 e = uPx * 1.2;
                    vec3 n = (tx(p + vec2(e.x, 0.0)) + tx(p - vec2(e.x, 0.0)) + tx(p + vec2(0.0, e.y)) + tx(p - vec2(0.0, e.y))) * 0.25;
                    c += (tx(p) - n) * uAdj2.x * 2.5;
                }
            #if F != 0
                c = mix(c, clamp(look(p, clamp(c, 0.0, 1.0)), 0.0, 1.0), uAmt);
            #endif
                c += vec3(uAdj.w * 0.12 + uAdj3.y * 0.06, -uAdj3.y * 0.08, -uAdj.w * 0.12 + uAdj3.y * 0.06);
                c = pow(clamp(c, 0.0, 1.0), vec3(uAdj3.x));
                c = (c - 0.5) * uAdj.y + 0.5 + uAdj.x;
                c = mix(vec3(luma(c)), c, uAdj.z);
                c *= 1.0 - uAdj2.y * smoothstep(0.3, 0.8, length(vUv - 0.5));
                c += (rnd(vUv + fract(uTime)) - 0.5) * uAdj2.z * 0.25;
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
            """;

    static String effect(int filter) {
        return "#define F " + filter + "\n" + EFFECT;
    }
}
