// Leitor dos quadros publicados pelo app, usado pela webcam DirectShow e pela webcam USB.
#pragma once
#include "shared.h"
#include <stdlib.h>
#include <string.h>
#include <vector>

// ---- Leitura e redimensionamento ----

class FrameSource {
    HANDLE map_ = nullptr;
    const BYTE* mem_ = nullptr;
    DWORD retry_ = 0;
    std::vector<BYTE> scaled_;
    std::vector<int> xs_, xf_;

    const CcHeader* open() {
        if (!mem_) {
            DWORD now = GetTickCount();
            if (retry_ && now - retry_ < 500) return nullptr;
            retry_ = now | 1;
            map_ = OpenFileMappingW(FILE_MAP_READ, FALSE, CC_MAP_NAME);
            if (map_) mem_ = (const BYTE*)MapViewOfFile(map_, FILE_MAP_READ, 0, 0, CC_MAP_SIZE);
            if (!mem_) close();
        }
        const CcHeader* h = (const CcHeader*)mem_;
        return h && h->magic == CC_MAGIC ? h : nullptr;
    }

    // Bilinear em ponto fixo; comps = 1 (luma) ou 2 (croma intercalado).
    void scale(const BYTE* s, int sw, int sh, BYTE* d, int stride, int dw, int dh, int comps) {
        if (sw == dw && sh == dh) {
            for (int y = 0; y < dh; y++) memcpy(d + y * stride, s + y * sw * comps, dw * comps);
            return;
        }
        xs_.resize(dw);
        xf_.resize(dw);
        for (int x = 0; x < dw; x++) {
            int p = (int)(((2 * x + 1) * (int64_t)sw * 128) / dw) - 128;
            if (p < 0) p = 0;
            int i = p >> 8;
            xf_[x] = i >= sw - 1 ? 0 : p & 255;
            xs_[x] = (i >= sw - 1 ? sw - 1 : i) * comps;
        }
        for (int y = 0; y < dh; y++) {
            int p = (int)(((2 * y + 1) * (int64_t)sh * 128) / dh) - 128;
            if (p < 0) p = 0;
            int i = p >> 8, fy = p & 255;
            if (i >= sh - 1) { i = sh - 1; fy = 0; }
            const BYTE* a = s + i * sw * comps;
            const BYTE* b = fy ? a + sw * comps : a;
            BYTE* o = d + y * stride;
            for (int x = 0; x < dw; x++) {
                int k = xs_[x], fx = xf_[x], n = fx ? k + comps : k;
                for (int c = 0; c < comps; c++) {
                    int t = a[k + c] * (256 - fx) + a[n + c] * fx;
                    int u = b[k + c] * (256 - fx) + b[n + c] * fx;
                    *o++ = (BYTE)((t * (256 - fy) + u * fy + 32768) >> 16);
                }
            }
        }
    }

public:
    ~FrameSource() { close(); }

    void close() {
        if (mem_) UnmapViewOfFile(mem_);
        if (map_) CloseHandle(map_);
        mem_ = nullptr;
        map_ = nullptr;
    }

    LONG seq() {
        const CcHeader* h = open();
        return h ? h->seq : 0;
    }

    // Preenche um quadro NV12 (stride = passo da linha), com barras pretas se a proporção diferir.
    void fill(BYTE* out, int stride, int w, int h) {
        BYTE* uv = out + (size_t)stride * h;
        const CcHeader* hd = open();
        bool live = hd && hd->latest >= 0 && GetTickCount() - (DWORD)hd->tick < 3000;
        if (!live) {
            if (hd && hd->latest >= 0) close();   // o app pode ter reiniciado
            blank(out, uv, stride, w, h);
            return;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            LONG slot = hd->latest, seq = hd->seq;
            if (slot < 0 || slot >= (LONG)CC_SLOTS) break;
            int sw = hd->w[slot], sh = hd->h[slot];
            if (sw < 2 || sh < 2 || (uint64_t)sw * sh * 3 / 2 > CC_SLOT) break;
            const BYTE* s = mem_ + CC_DATA + (size_t)CC_SLOT * slot;
            int dw = w, dh = h;
            if ((int64_t)sw * h > (int64_t)sh * w) dh = (int)((int64_t)w * sh / sw) & ~1;
            else dw = (int)((int64_t)h * sw / sh) & ~1;
            if (abs(dw - w) <= 4) dw = w;
            if (abs(dh - h) <= 4) dh = h;
            int ox = ((w - dw) / 2) & ~1, oy = ((h - dh) / 2) & ~1;
            if (dw != w || dh != h) {
                for (int y = 0; y < h; y++) memset(out + (size_t)y * stride, 16, w);
                for (int y = 0; y < h / 2; y++) memset(uv + (size_t)y * stride, 128, w);
            }
            scale(s, sw, sh, out + (size_t)oy * stride + ox, stride, dw, dh, 1);
            scale(s + (size_t)sw * sh, sw / 2, sh / 2, uv + (size_t)(oy / 2) * stride + ox, stride, dw / 2, dh / 2, 2);
            // Com 3 posições, só há risco se o escritor deu quase a volta inteira.
            if ((LONG)(hd->seq - seq) < (LONG)CC_SLOTS - 1) return;
        }
    }

    // Sem o app aberto: fundo escuro com o desenho de um celular.
    static void blank(BYTE* y, BYTE* uv, int stride, int w, int h) {
        for (int i = 0; i < h; i++) memset(y + (size_t)i * stride, 30, w);
        for (int i = 0; i < h / 2; i++) memset(uv + (size_t)i * stride, 128, w);
        int u = (w < h ? w : h) / 40, cx = w / 2, cy = h / 2;
        for (int j = -8 * u; j < 8 * u; j++)
            for (int i = -5 * u; i < 5 * u; i++) {
                bool border = abs(i) > 4 * u || abs(j) > 7 * u;
                bool lens = i * i + j * j < 4 * u * u;
                if (border || lens) y[(size_t)(cy + j) * stride + cx + i] = lens ? 170 : 90;
            }
    }
};
