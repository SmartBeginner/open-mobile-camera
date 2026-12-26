// Mede cada etapa do vídeo, em ms por quadro (1 núcleo): bench.exe arquivo.h264
#include <winsock2.h>
#include "../native/media.cpp"
#include "../native/usbcam.cpp"
#include <algorithm>
static double agora() { LARGE_INTEGER q, c; QueryPerformanceFrequency(&q); QueryPerformanceCounter(&c); return c.QuadPart * 1000.0 / q.QuadPart; }
static double cpu() { FILETIME a, b, k, u; GetProcessTimes(GetCurrentProcess(), &a, &b, &k, &u); return ((((uint64_t)k.dwHighDateTime << 32) | k.dwLowDateTime) + (((uint64_t)u.dwHighDateTime << 32) | u.dwLowDateTime)) / 1e4; }
template <class F> static void medir(const char* n, int k, F f) {
    double t = agora(), c = cpu(); for (int i = 0; i < k; i++) f(i);
    printf("%-34s %7.2f ms   processador %7.2f ms\n", n, (agora() - t) / k, (cpu() - c) / k); fflush(stdout);
}
int main(int argc, char** argv) {
    FILE* f; if (argc < 2 || fopen_s(&f, argv[1], "rb")) return 1;
    std::vector<BYTE> d; BYTE tmp[65536]; size_t n; while ((n = fread(tmp, 1, sizeof tmp, f)) > 0) d.insert(d.end(), tmp, tmp + n); fclose(f);
    std::vector<size_t> au; for (size_t i = 0; i + 4 < d.size(); i++) if (!d[i] && !d[i + 1] && d[i + 2] == 1 && (d[i + 3] & 31) == 9) au.push_back(i && !d[i - 1] ? i - 1 : i);
    au.push_back(d.size());
    int hr, w = 0, h = 0, quadros = (int)au.size() - 1; Decoder* dec = nullptr; std::vector<BYTE> ref;
    for (int gpu = 1; gpu >= 0; gpu--) {
        if (dec) cc_dec_free(dec);
        dec = cc_dec_create(0, gpu, &hr); int saiu = 0;
        medir(cc_dec_gpu(dec) ? "decodificar (placa de video)" : "decodificar (processador)", quadros, [&](int i) { int r = cc_dec_push(dec, &d[au[i]], (int)(au[i + 1] - au[i]), i * 333333ll); if (r > 0) saiu += r; else if (r < 0) printf("erro %x\n", r); });
        cc_dec_size(dec, &w, &h); printf("   %d de %d quadros, %dx%d", saiu, quadros, w, h);
        if (gpu) ref = dec->frame; else printf(", imagem %s", ref == dec->frame ? "identica" : "DIFERENTE");
        printf("\n");
    }
    cc_pub_open();
    medir("publicar", 100, [&](int) { cc_pub_decoded(dec); });
    std::vector<BYTE> o(1920 * 1080 * 4);
    for (int s = 1; s <= 3; s++) { char t[40]; sprintf_s(t, "previa 1/%d", s); medir(t, 60, [&](int) { cc_dec_bgra(dec, o.data(), w / s * 4, w / s, h / s, s); }); }
    FrameSource src; Bytes nv(1920 * 1080 * 3 / 2), out; Jpeg j;
    for (int H : {1080, 720, 480}) {
        int W = H == 480 ? 640 : H * 16 / 9; printf("-- webcam %dx%d\n", W, H);
        medir("redimensionar", 40, [&](int) { src.fill(nv.data(), W, W, H); });
        std::vector<BYTE> c = nv;
        medir("cores BT.601", 40, [&](int) { toBt601(nv.data(), W, H, true); });
        nv = c; toBt601(nv.data(), W, H, true);
        medir("JPEG", 40, [&](int) { out.resize(Jpeg::worst(W, H)); j.encode(nv.data(), W, H, 85, out); });
        printf("   %zu KB, hr %x\n", j.size() / 1024, 0);
        if (argc > 2) { char t[300]; for (int k = 0; k < 2; k++) { sprintf_s(t, "%s\\%d.%s", argv[2], H, k ? "jpg" : "nv12"); fopen_s(&f, t, "wb"); if (k) fwrite(out.data(), 1, j.size(), f); else { fwrite(c.data(), 1, W * H * 3 / 2, f); } fclose(f); } sprintf_s(t, "%s\\%d.601", argv[2], H); fopen_s(&f, t, "wb"); fwrite(nv.data(), 1, W * H * 3 / 2, f); fclose(f); }
    }
    cc_dec_bgra(dec, o.data(), w * 4, w, h, 1);
    if (argc > 2) { char t[300]; sprintf_s(t, "%s\\previa.bgra", argv[2]); fopen_s(&f, t, "wb"); fwrite(o.data(), 1, o.size(), f); fclose(f); }
    cc_dec_free(dec);
}
