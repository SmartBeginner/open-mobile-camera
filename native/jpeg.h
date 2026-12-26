// Codificador JPEG 4:2:0 a partir de NV12, só com SSE2 (todo PC de 64 bits tem). Um núcleo, sem alocações por quadro.
#pragma once
#include <windows.h>
#include <emmintrin.h>
#include <intrin.h>
#include <stdint.h>
#include <string.h>
#include <vector>

class Jpeg {
    // Tabelas-padrão do JPEG (anexo K), quantização em zigue-zague na qualidade 50.
    static const BYTE* dht(size_t& n) {
        static const BYTE t[] = {
    255,196,0,31,0,0,1,5,1,1,1,1,1,1,0,0,0,0,0,0,0,0,1,2,3,4,5,6,7,8,9,10,
    11,255,196,0,181,16,0,2,1,3,3,2,4,3,5,5,4,4,0,0,1,125,1,2,3,0,4,17,5,18,33,49,
    65,6,19,81,97,7,34,113,20,50,129,145,161,8,35,66,177,193,21,82,209,240,36,51,98,114,130,9,10,22,23,24,
    25,26,37,38,39,40,41,42,52,53,54,55,56,57,58,67,68,69,70,71,72,73,74,83,84,85,86,87,88,89,90,99,
    100,101,102,103,104,105,106,115,116,117,118,119,120,121,122,131,132,133,134,135,136,137,138,146,147,148,149,150,151,152,153,154,
    162,163,164,165,166,167,168,169,170,178,179,180,181,182,183,184,185,186,194,195,196,197,198,199,200,201,202,210,211,212,213,214,
    215,216,217,218,225,226,227,228,229,230,231,232,233,234,241,242,243,244,245,246,247,248,249,250,255,196,0,31,1,0,3,1,
    1,1,1,1,1,1,1,1,0,0,0,0,0,0,1,2,3,4,5,6,7,8,9,10,11,255,196,0,181,17,0,2,
    1,2,4,4,3,4,7,5,4,4,0,1,2,119,0,1,2,3,17,4,5,33,49,6,18,65,81,7,97,113,19,34,
    50,129,8,20,66,145,161,177,193,9,35,51,82,240,21,98,114,209,10,22,36,52,225,37,241,23,24,25,26,38,39,40,
    41,42,53,54,55,56,57,58,67,68,69,70,71,72,73,74,83,84,85,86,87,88,89,90,99,100,101,102,103,104,105,106,
    115,116,117,118,119,120,121,122,130,131,132,133,134,135,136,137,138,146,147,148,149,150,151,152,153,154,162,163,164,165,166,167,
    168,169,170,178,179,180,181,182,183,184,185,186,194,195,196,197,198,199,200,201,202,210,211,212,213,214,215,216,217,218,226,227,
    228,229,230,231,232,233,234,242,243,244,245,246,247,248,249,250};
        n = sizeof t;
        return t;
    }
    static const BYTE* base(int c) {
        static const BYTE q[2][64] = {{
    16,11,12,14,12,10,16,14,13,14,18,17,16,19,24,40,26,24,22,22,24,49,35,37,29,40,58,51,61,60,57,51,
    56,55,64,72,92,78,64,68,87,69,55,56,80,109,81,87,95,98,103,104,103,62,77,113,121,112,100,120,92,101,103,99}, {
    17,18,18,24,21,24,47,26,26,47,99,66,56,66,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,
    99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99,99}};
        return q[c];
    }

    static const BYTE* zigzag() {
        static const BYTE z[64] = {0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};
        return z;
    }

    struct Code { WORD bits; BYTE len; };
    Code huff_[2][2][256] = {};      // [DC/AC][luma/croma]
    alignas(16) float q_[2][64];     // inverso da quantização, já com a escala da transformada
    BYTE dqt_[2][64];
    int quality_ = 0, prev_[3] = {};
    uint64_t acc_ = 0;
    int free_ = 64;
    BYTE* o_ = nullptr;

    void setQuality(int q) {
        if (q == quality_) return;
        quality_ = q;
        const double aan[8] = {1, 1.387039845, 1.306562965, 1.175875602, 1, 0.785694958, 0.541196100, 0.275899379};
        int s = q < 50 ? 5000 / q : 200 - q * 2;
        for (int c = 0; c < 2; c++)
            for (int i = 0; i < 64; i++) {
                int v = (base(c)[i] * s + 50) / 100, n = zigzag()[i];
                dqt_[c][i] = (BYTE)(v < 1 ? 1 : v > 255 ? 255 : v);
                q_[c][n] = (float)(1 / (dqt_[c][i] * aan[n >> 3] * aan[n & 7] * 8 * 2));   // a entrada vai em dobro
            }
    }

    void put(DWORD bits, int len) {
        free_ -= len;
        acc_ |= (uint64_t)bits << free_;       // nunca passa de 31 + 27 bits
        if (free_ > 32) return;
        DWORD w = (DWORD)(acc_ >> 32);
        acc_ <<= 32;
        free_ += 32;
        if ((w & 0x80808080u & ~(w + 0x01010101u)) == 0) { w = _byteswap_ulong(w); memcpy(o_, &w, 4); o_ += 4; }
        else for (int i = 24; i >= 0; i -= 8) { BYTE b = (BYTE)(w >> i); *o_++ = b; if (b == 0xff) *o_++ = 0; }
    }

    static int bitsOf(int v) { unsigned long i; return _BitScanReverse(&i, (DWORD)(v < 0 ? -v : v)) ? (int)i + 1 : 0; }

    static void transpose(__m128i* r) {
        __m128i a0 = _mm_unpacklo_epi16(r[0], r[1]), a1 = _mm_unpackhi_epi16(r[0], r[1]), a2 = _mm_unpacklo_epi16(r[2], r[3]), a3 = _mm_unpackhi_epi16(r[2], r[3]);
        __m128i a4 = _mm_unpacklo_epi16(r[4], r[5]), a5 = _mm_unpackhi_epi16(r[4], r[5]), a6 = _mm_unpacklo_epi16(r[6], r[7]), a7 = _mm_unpackhi_epi16(r[6], r[7]);
        __m128i b0 = _mm_unpacklo_epi32(a0, a2), b1 = _mm_unpackhi_epi32(a0, a2), b2 = _mm_unpacklo_epi32(a1, a3), b3 = _mm_unpackhi_epi32(a1, a3);
        __m128i b4 = _mm_unpacklo_epi32(a4, a6), b5 = _mm_unpackhi_epi32(a4, a6), b6 = _mm_unpacklo_epi32(a5, a7), b7 = _mm_unpackhi_epi32(a5, a7);
        r[0] = _mm_unpacklo_epi64(b0, b4); r[1] = _mm_unpackhi_epi64(b0, b4); r[2] = _mm_unpacklo_epi64(b1, b5); r[3] = _mm_unpackhi_epi64(b1, b5);
        r[4] = _mm_unpacklo_epi64(b2, b6); r[5] = _mm_unpackhi_epi64(b2, b6); r[6] = _mm_unpacklo_epi64(b3, b7); r[7] = _mm_unpackhi_epi64(b3, b7);
    }

    // Transformada AAN em uma direção (Arai, Agui e Nakajima).
    static void dct(__m128i* r) {
        // k = constante * 65536; acima de 0,5 ela vira 1 - resto, para caber em 16 bits com sinal.
        auto mul = [](__m128i a, int k) { __m128i p = _mm_mulhi_epi16(a, _mm_set1_epi16((short)k)); return k > 32767 ? _mm_add_epi16(p, a) : p; };
        __m128i t0 = _mm_add_epi16(r[0], r[7]), t7 = _mm_sub_epi16(r[0], r[7]), t1 = _mm_add_epi16(r[1], r[6]), t6 = _mm_sub_epi16(r[1], r[6]);
        __m128i t2 = _mm_add_epi16(r[2], r[5]), t5 = _mm_sub_epi16(r[2], r[5]), t3 = _mm_add_epi16(r[3], r[4]), t4 = _mm_sub_epi16(r[3], r[4]);
        __m128i a = _mm_add_epi16(t0, t3), d = _mm_sub_epi16(t0, t3), b = _mm_add_epi16(t1, t2), c = _mm_sub_epi16(t1, t2);
        r[0] = _mm_add_epi16(a, b);
        r[4] = _mm_sub_epi16(a, b);
        __m128i z1 = mul(_mm_add_epi16(c, d), 46341);
        r[2] = _mm_add_epi16(d, z1);
        r[6] = _mm_sub_epi16(d, z1);
        a = _mm_add_epi16(t4, t5); b = _mm_add_epi16(t5, t6); c = _mm_add_epi16(t6, t7);
        __m128i z5 = mul(_mm_sub_epi16(a, c), 25080), z2 = _mm_add_epi16(mul(a, 35468), z5);
        __m128i z4 = _mm_add_epi16(_mm_add_epi16(c, mul(c, 20091)), z5), z3 = mul(b, 46341);        // 1,3066 = 1 + 0,3066
        __m128i z11 = _mm_add_epi16(t7, z3), z13 = _mm_sub_epi16(t7, z3);
        r[5] = _mm_add_epi16(z13, z2);
        r[3] = _mm_sub_epi16(z13, z2);
        r[1] = _mm_add_epi16(z11, z4);
        r[7] = _mm_sub_epi16(z11, z4);
    }

    // r = 8 linhas de amostras de 16 bits (0 a 255); comp = 0 (Y), 1 (Cb) ou 2 (Cr).
    void block(__m128i* r, int comp) {
        const int c = comp ? 1 : 0;
        const __m128i k128 = _mm_set1_epi16(128), zero = _mm_setzero_si128();
        for (int i = 0; i < 8; i++) r[i] = _mm_slli_epi16(_mm_sub_epi16(r[i], k128), 1);
        transpose(r); dct(r); transpose(r); dct(r);
        alignas(16) short n[64], z[64];
        for (int i = 0; i < 8; i++) {
            __m128i s = _mm_srai_epi16(r[i], 15);
            __m128i lo = _mm_cvtps_epi32(_mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(r[i], s)), _mm_load_ps(q_[c] + i * 8)));
            __m128i hi = _mm_cvtps_epi32(_mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(r[i], s)), _mm_load_ps(q_[c] + i * 8 + 4)));
            _mm_store_si128((__m128i*)(n + i * 8), _mm_packs_epi32(lo, hi));
        }
        const BYTE* zz = zigzag();
        for (int i = 0; i < 64; i++) z[i] = n[zz[i]];
        uint64_t nz = 0;
        for (int i = 0; i < 4; i++) {
            __m128i e = _mm_packs_epi16(_mm_cmpeq_epi16(_mm_load_si128((__m128i*)(z + i * 16)), zero), _mm_cmpeq_epi16(_mm_load_si128((__m128i*)(z + i * 16 + 8)), zero));
            nz |= (uint64_t)(WORD)~_mm_movemask_epi8(e) << (i * 16);
        }
        int dc = z[0] - prev_[comp], s = bitsOf(dc);
        prev_[comp] = z[0];
        Code h = huff_[0][c][s];
        put(((DWORD)h.bits << s) | ((DWORD)(dc < 0 ? dc - 1 : dc) & ((1u << s) - 1)), h.len + s);
        const Code* ac = huff_[1][c];
        nz &= ~1ull;
        int last = 0;
        while (nz) {
            unsigned long i, up;      // sem _BitScanForward64: também compila em 32 bits
            if (!_BitScanForward(&i, (DWORD)nz)) { _BitScanForward(&up, (DWORD)(nz >> 32)); i = up + 32; }
            nz &= nz - 1;
            int run = (int)i - last - 1, v = z[i];
            last = (int)i;
            for (; run > 15; run -= 16) put(ac[0xf0].bits, ac[0xf0].len);
            s = bitsOf(v);
            h = ac[run << 4 | s];
            put(((DWORD)h.bits << s) | ((DWORD)(v < 0 ? v - 1 : v) & ((1u << s) - 1)), h.len + s);
        }
        if (last < 63) put(ac[0].bits, ac[0].len);
    }

    void header(int w, int h) {
        auto b = [&](std::initializer_list<int> v) { for (int x : v) *o_++ = (BYTE)x; };
        b({0xff, 0xd8, 0xff, 0xe0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1, 0, 1, 0, 0});
        for (int c = 0; c < 2; c++) { b({0xff, 0xdb, 0, 67, c}); memcpy(o_, dqt_[c], 64); o_ += 64; }
        b({0xff, 0xc0, 0, 17, 8, h >> 8, h, w >> 8, w, 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1});
        size_t n;
        const BYTE* t = dht(n);
        memcpy(o_, t, n);
        o_ += n;
        b({0xff, 0xda, 0, 12, 3, 1, 0, 2, 0x11, 3, 0x11, 0, 63, 0});
    }

public:
    Jpeg() {
        size_t n, i = 0;
        const BYTE* t = dht(n);
        while (i < n) {                        // marcador, tamanho e uma ou mais tabelas
            size_t end = i + 2 + (t[i + 2] << 8 | t[i + 3]);
            for (i += 4; i < end;) {
                Code* h = huff_[t[i] >> 4][t[i] & 15];
                const BYTE *count = t + i + 1, *sym = count + 16;
                int code = 0;
                for (int len = 1; len <= 16; len++, code <<= 1)
                    for (int k = 0; k < count[len - 1]; k++) h[*sym++] = {(WORD)code++, (BYTE)len};
                i = sym - t;
            }
        }
    }

    // Espaço que garante qualquer imagem deste tamanho.
    static size_t worst(int w, int h) { return (size_t)((w + 15) & ~15) * ((h + 15) & ~15) * 4 + 4096; }

    // NV12 de faixa total, com largura múltipla de 16.
    void encode(const BYTE* nv12, int w, int h, int quality, std::vector<BYTE>& out) {
        setQuality(quality);
        if (out.size() < worst(w, h)) out.resize(worst(w, h));
        o_ = out.data();
        acc_ = 0;
        free_ = 64;
        memset(prev_, 0, sizeof prev_);
        header(w, h);
        const __m128i zero = _mm_setzero_si128(), even = _mm_set1_epi16(255);
        const BYTE* uv = nv12 + (size_t)w * h;
        for (int y = 0; y < h; y += 16) {
            const BYTE *ly[16], *lc[8];
            for (int i = 0; i < 16; i++) ly[i] = nv12 + (size_t)(y + i < h ? y + i : h - 1) * w;     // repete a última linha
            for (int i = 0; i < 8; i++) lc[i] = uv + (size_t)(y / 2 + i < h / 2 ? y / 2 + i : h / 2 - 1) * w;
            for (int x = 0; x < w; x += 16) {
                __m128i r[8], v[8];
                for (int k = 0; k < 4; k++) {
                    for (int i = 0; i < 8; i++) r[i] = _mm_unpacklo_epi8(_mm_loadl_epi64((const __m128i*)(ly[(k & 2) * 4 + i] + x + (k & 1) * 8)), zero);
                    block(r, 0);
                }
                for (int i = 0; i < 8; i++) {
                    __m128i c = _mm_loadu_si128((const __m128i*)(lc[i] + x));
                    r[i] = _mm_and_si128(c, even);
                    v[i] = _mm_srli_epi16(c, 8);
                }
                block(r, 1);
                block(v, 2);
            }
        }
        int pad = free_ & 7;                                // completa o último byte com 1s
        if (pad) put((1u << pad) - 1, pad);
        for (; free_ < 64; free_ += 8, acc_ <<= 8) {
            BYTE b = (BYTE)(acc_ >> 56);
            *o_++ = b;
            if (b == 0xff) *o_++ = 0;
        }
        *o_++ = 0xff;
        *o_++ = 0xd9;
        size_ = o_ - out.data();
    }
    size_t size() const { return size_; }

private:
    size_t size_ = 0;
};
