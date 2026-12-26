// Webcam USB (UVC 1.1) servida por USB/IP só neste PC. O driver usbip-win2 a conecta a uma porta USB
// virtual e o Windows usa o driver de webcam que já tem, então todos os programas a enxergam.
#include <winsock2.h>
#include <ws2tcpip.h>
#include "frames.h"
#include <iphlpapi.h>
#include <ppl.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <stdarg.h>
#include <stdio.h>
#include <string>
#include <thread>
#define API extern "C" __declspec(dllexport)
using Microsoft::WRL::ComPtr;

namespace {

typedef std::vector<BYTE> Bytes;

#ifdef OMC_TEST   // registro dos pedidos do Windows: OMC_LOG=arquivo
void trace(const char* f, ...) {
    static FILE* out = [] { char p[260]; size_t n; FILE* o = nullptr; if (!getenv_s(&n, p, "OMC_LOG") && n) fopen_s(&o, p, "w"); return o; }();
    if (!out) return;
    va_list a;
    va_start(a, f);
    fprintf(out, "%6lu ", GetTickCount() % 1000000);
    vfprintf(out, f, a);
    fputc('\n', out);
    fflush(out);
    va_end(a);
}
#else
inline void trace(const char*, ...) {}
#endif

// ---- Modos ----

struct Mode { int w, h, maxFps; };
const Mode SIZES[] = {{1920, 1080, 60}, {1280, 720, 60}, {640, 480, 60}, {640, 360, 60}, {960, 540, 60}, {2560, 1440, 30}, {3840, 2160, 30}};
std::vector<Mode> MJPEG(SIZES, SIZES + 5);   // só até a resolução do celular; muda apenas com a webcam desconectada
const Mode YUY2[] = {{640, 480, 30}, {640, 360, 30}};
const BYTE EP_IN = 0x81;
const DWORD PAYLOAD = 64 * 1024, HEADER = 2, CLOCK = 48000000, CONTROL = 34;
const char BUSID[] = "1-1";

struct Setting {
    BYTE format = 1, frame = 1;       // 1 = MJPEG, 2 = YUY2
    DWORD interval = 333333;          // em 100 ns

    const Mode& mode() const { return format == 2 ? YUY2[frame - 1] : MJPEG[frame - 1]; }
    DWORD bytes() const { return mode().w * mode().h * 2; }
};

bool valid(int format, int frame) {
    return frame >= 1 && ((format == 1 && frame <= (int)MJPEG.size()) || (format == 2 && frame <= _countof(YUY2)));
}

void p16(Bytes& b, DWORD v) { b.push_back((BYTE)v); b.push_back((BYTE)(v >> 8)); }
void p32(Bytes& b, DWORD v) { p16(b, v & 0xffff); p16(b, v >> 16); }
void put(Bytes& b, std::initializer_list<int> v) { for (int x : v) b.push_back((BYTE)x); }
void set16(BYTE* p, DWORD v) { p[0] = (BYTE)v; p[1] = (BYTE)(v >> 8); }
void set32(BYTE* p, DWORD v) { set16(p, v); set16(p + 2, v >> 16); }
DWORD get32(const BYTE* p) { return p[0] | p[1] << 8 | p[2] << 16 | (DWORD)p[3] << 24; }
void be32(BYTE* p, DWORD v) { v = htonl(v); memcpy(p, &v, 4); }
DWORD rd32(const BYTE* p) { DWORD v; memcpy(&v, p, 4); return ntohl(v); }

// ---- Descritores ----

Bytes deviceDescriptor() {
    // Identificação do dispositivo genérico do Linux Foundation; o Windows reconhece a webcam pela classe.
    return {18, 1, 0, 2, 0xef, 2, 1, 64, 0x6b, 0x1d, 0x02, 0x01, 0, 1, 1, 2, 3, 1};
}

void frames(Bytes& b, const Mode* m, int n, int subtype) {
    for (int i = 0; i < n; i++) {
        bool two = m[i].maxFps == 60;
        DWORD size = m[i].w * m[i].h * 2;
        uint64_t rate = (uint64_t)size * 8 * m[i].maxFps;
        put(b, {two ? 34 : 30, 0x24, subtype, i + 1, 0});
        p16(b, m[i].w);
        p16(b, m[i].h);
        p32(b, size * 4);
        p32(b, rate > 0xffffffff ? 0xffffffff : (DWORD)rate);
        p32(b, size);
        p32(b, 333333);
        b.push_back(two ? 2 : 1);
        if (two) p32(b, 166666);
        p32(b, 333333);
    }
    put(b, {6, 0x24, 0x0d, 1, 1, 4});       // cores BT.709 com matriz BT.601
}

Bytes configDescriptor() {
    Bytes b;
    put(b, {9, 2, 0, 0, 2, 1, 0, 0x80, 50});
    put(b, {8, 0x0b, 0, 2, 0x0e, 3, 0, 2});                       // conjunto de vídeo
    put(b, {9, 4, 0, 0, 0, 0x0e, 1, 0, 2});                       // VideoControl
    put(b, {13, 0x24, 1, 0x10, 1, 52, 0});
    p32(b, CLOCK);
    put(b, {1, 1});
    put(b, {18, 0x24, 2, 1, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0, 0, 0});  // câmera
    put(b, {12, 0x24, 5, 2, 1, 0, 0, 2, 0, 0, 0, 0});             // processamento, sem controles
    put(b, {9, 0x24, 3, 3, 1, 1, 0, 2, 0});                       // saída USB
    put(b, {9, 4, 1, 0, 1, 0x0e, 2, 0, 0});                       // VideoStreaming
    size_t vs = b.size();
    put(b, {15, 0x24, 1, 2, 0, 0, EP_IN, 0, 3, 0, 0, 0, 1, 0, 0});
    put(b, {11, 0x24, 6, 1, (int)MJPEG.size(), 0, 1, 0, 0, 0, 0});
    frames(b, MJPEG.data(), (int)MJPEG.size(), 7);
    put(b, {27, 0x24, 4, 2, _countof(YUY2), 'Y', 'U', 'Y', '2', 0, 0, 0x10, 0, 0x80, 0, 0, 0xaa, 0, 0x38, 0x9b, 0x71, 16, 1, 0, 0, 0, 0});
    frames(b, YUY2, _countof(YUY2), 5);
    set16(&b[vs + 4], (DWORD)(b.size() - vs));
    put(b, {7, 5, EP_IN, 2, 0, 2, 0});                            // bulk de 512 bytes
    set16(&b[2], (DWORD)b.size());
    return b;
}

#ifdef OMC_TEST
const wchar_t NAME[] = L"OMC Teste", SERIAL[] = L"OMCTESTE";
#else
const wchar_t NAME[] = L"OMC USB", SERIAL[] = L"OMC1";
#endif

Bytes stringDescriptor(int i) {
    if (i == 0) return {4, 3, 9, 4};
    const wchar_t* s = i == 1 ? L"OMC" : i == 2 ? NAME : i == 3 ? SERIAL : nullptr;
    Bytes b;
    if (!s) return b;
    put(b, {(int)(2 + wcslen(s) * 2), 3});
    for (; *s; s++) p16(b, *s);
    return b;
}

// ---- Cores e JPEG ----

BYTE clip(int v) { return v < 0 ? 0 : v > 255 ? 255 : (BYTE)v; }

// NV12 BT.709 limitado -> matriz BT.601: faixa total (JPEG) ou limitada (YUY2).
void toBt601(BYTE* p, int w, int h, bool full) {
    const int yg = full ? 76309 : 65536, yo = full ? 0 : 16, cg = full ? 74606 : 65536;
    const int yu = full ? 7588 : 6516, yv = full ? 14633 : 12567;     // 65536 = 1.0
    const int uu = (int)((int64_t)64897 * cg >> 16), uv = (int)((int64_t)-7259 * cg >> 16);
    const int vu = (int)((int64_t)-4751 * cg >> 16), vv = (int)((int64_t)64467 * cg >> 16);
    BYTE* c = p + (size_t)w * h;
    concurrency::parallel_for(0, h, 2, [=](int y) {
        BYTE *a = p + (size_t)y * w, *b = a + w, *k = c + (size_t)(y / 2) * w;
        for (int x = 0; x < w; x += 2) {
            int u = k[x] - 128, v = k[x + 1] - 128;
            int o = u * yu + v * yv + 32768 + (yo << 16);
            a[x] = clip(((a[x] - 16) * yg + o) >> 16);
            a[x + 1] = clip(((a[x + 1] - 16) * yg + o) >> 16);
            b[x] = clip(((b[x] - 16) * yg + o) >> 16);
            b[x + 1] = clip(((b[x + 1] - 16) * yg + o) >> 16);
            k[x] = clip(128 + ((u * uu + v * uv + 32768) >> 16));
            k[x + 1] = clip(128 + ((u * vu + v * vv + 32768) >> 16));
        }
    }, concurrency::static_partitioner());
}

class Jpeg {
    ComPtr<IWICImagingFactory> wic_;
public:
    // Codifica NV12 de faixa total, sem passar por RGB. "out" já vem com o tamanho máximo.
    HRESULT encode(BYTE* nv12, int w, int h, float quality, Bytes& out) {
        HRESULT hr = S_OK;
        if (!wic_ && FAILED(hr = CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&wic_)))) return hr;
        ComPtr<IWICStream> st;
        ComPtr<IWICBitmapEncoder> enc;
        ComPtr<IWICBitmapFrameEncode> fr;
        ComPtr<IPropertyBag2> bag;
        ComPtr<IWICPlanarBitmapFrameEncode> pl;
        if (FAILED(hr = wic_->CreateStream(&st))) return hr;
        if (FAILED(hr = st->InitializeFromMemory(out.data(), (DWORD)out.size()))) return hr;
        if (FAILED(hr = wic_->CreateEncoder(GUID_ContainerFormatJpeg, nullptr, &enc))) return hr;
        if (FAILED(hr = enc->Initialize(st.Get(), WICBitmapEncoderNoCache))) return hr;
        if (FAILED(hr = enc->CreateNewFrame(&fr, &bag))) return hr;
        wchar_t n1[] = L"ImageQuality", n2[] = L"JpegYCrCbSubsampling";
        PROPBAG2 opt[2] = {};
        VARIANT val[2];
        opt[0].pstrName = n1;
        val[0].vt = VT_R4;
        val[0].fltVal = quality;
        opt[1].pstrName = n2;
        val[1].vt = VT_UI1;
        val[1].bVal = WICJpegYCrCbSubsampling420;
        if (FAILED(hr = bag->Write(2, opt, val))) return hr;
        if (FAILED(hr = fr->Initialize(bag.Get()))) return hr;
        if (FAILED(hr = fr->SetSize(w, h))) return hr;
        WICPixelFormatGUID px = GUID_WICPixelFormat24bppBGR;            // exigido mesmo escrevendo por planos
        if (FAILED(hr = fr->SetPixelFormat(&px))) return hr;
        if (FAILED(hr = fr.As(&pl))) return hr;
        WICBitmapPlane p[2] = {
            {GUID_WICPixelFormat8bppY, nv12, (UINT)w, (UINT)(w * h)},
            {GUID_WICPixelFormat16bppCbCr, nv12 + (size_t)w * h, (UINT)w, (UINT)(w * h / 2)}};
        if (FAILED(hr = pl->WritePixels(h, p, 2))) return hr;
        if (FAILED(hr = fr->Commit()) || FAILED(hr = enc->Commit())) return hr;
        ULARGE_INTEGER pos;
        if (FAILED(hr = st->Seek({}, STREAM_SEEK_CUR, &pos))) return hr;
        out.resize((size_t)pos.QuadPart);
        return S_OK;
    }
};

// Derruba a conexão na hora: no Windows, shutdown() não acorda um recv() já em espera.
std::mutex g_sock;
SOCKET g_client = INVALID_SOCKET;
void dropClient() {
    std::lock_guard<std::mutex> l(g_sock);
    if (g_client == INVALID_SOCKET) return;
    linger no = {1, 0};
    setsockopt(g_client, SOL_SOCKET, SO_LINGER, (const char*)&no, sizeof no);
    closesocket(g_client);
    g_client = INVALID_SOCKET;
}

// ---- Dispositivo ----

struct Setup { BYTE type, request; WORD value, index, length; };
struct Pending { DWORD seq, len; };

class Device {
    SOCKET s_;
    std::mutex m_, send_;            // m_ sempre antes de send_
    std::condition_variable cv_;
    std::deque<Pending> in_;
    std::deque<DWORD> parked_;       // leituras de endpoints que não existem
    Setting probe_, commit_;
    BYTE config_ = 0, error_ = 0;
    bool streaming_ = false, dead_ = false;
    unsigned epoch_ = 0;             // muda a cada início ou parada do vídeo
    std::thread worker_;

    bool sendAll(const BYTE* p, size_t n) {
        while (n) {
            int k = send(s_, (const char*)p, (int)min(n, (size_t)1 << 20), 0);
            if (k <= 0) return false;
            p += k;
            n -= k;
        }
        return true;
    }

    bool reply(DWORD seq, int status, const BYTE* head, DWORD hn, const BYTE* data, DWORD dn, DWORD actual) {
        BYTE h[48 + HEADER] = {};
        be32(h, 3);
        be32(h + 4, seq);
        be32(h + 20, (DWORD)status);
        be32(h + 24, actual);
        if (hn) memcpy(h + 48, head, hn);
        std::lock_guard<std::mutex> g(send_);
        return sendAll(h, 48 + hn) && (!dn || sendAll(data, dn));
    }

    void stopLocked() {
        streaming_ = false;
        epoch_++;
        g_streaming = false;
        cv_.notify_all();
    }

    Bytes control(const Setting& s, DWORD interval) {
        Bytes b(CONTROL);
        b[0] = 1;
        b[2] = s.format;
        b[3] = s.frame;
        set32(&b[4], interval);
        set32(&b[18], s.bytes());
        set32(&b[22], PAYLOAD);
        set32(&b[26], CLOCK);
        b[30] = 3;
        b[31] = b[32] = b[33] = 1;
        return b;
    }

    // Classe de vídeo. Devolve false para recusar o pedido.
    bool video(const Setup& r, const Bytes& in, Bytes& out) {
        BYTE itf = (BYTE)r.index, cs = (BYTE)(r.value >> 8);
        bool get = r.type == 0xa1;
        if (itf == 0 && r.index == 0 && cs == 2 && get) {            // último erro
            if (r.request == 0x81) { out = {error_}; error_ = 0; return true; }
            if (r.request == 0x86) { out = {1}; return true; }
        }
        if (r.index == 1 && cs == 6 && get) {
            if (r.request == 0x81) { out = {0}; return true; }
            if (r.request == 0x86) { out = {1}; return true; }
        }
        if (r.index == 1 && (cs == 1 || cs == 2)) {
            Setting& s = cs == 1 ? probe_ : commit_;
            switch (get ? r.request : r.request == 1 ? 1 : 0) {
                case 0x81: out = control(s, s.interval); return true;
                case 0x82: out = control(s, s.mode().maxFps == 60 ? 166666 : 333333); return true;
                case 0x83: out = control(s, 333333); return true;
                case 0x87: out = control(Setting(), 333333); return true;
                case 0x84: out.assign(CONTROL, 0); return true;
                case 0x85: out = {CONTROL, 0}; return true;
                case 0x86: out = {3}; return true;
                case 1: {
                    if (in.size() < 26) { error_ = 4; return false; }
                    Setting n;
                    if (valid(in[2], in[3])) { n.format = in[2]; n.frame = in[3]; }
                    else if (cs == 2) { error_ = 4; return false; }
                    else if (valid(in[2], 1)) n.format = in[2];
                    DWORD t = get32(&in[4]);
                    n.interval = t && t < 250000 && n.mode().maxFps == 60 ? 166666 : 333333;
                    s = n;
                    if (cs == 2) {
                        probe_ = n;
                        epoch_++;
                        streaming_ = true;
                        g_w = n.mode().w;
                        g_h = n.mode().h;
                        g_streaming = true;
                        cv_.notify_all();
                    }
                    return true;
                }
            }
        }
        error_ = 6;
        return false;
    }

    bool standard(const Setup& r, Bytes& out) {
        BYTE lo = (BYTE)r.value;
        switch (r.type << 8 | r.request) {
            case 0x8006:
                switch (r.value >> 8) {
                    case 1: out = deviceDescriptor(); return true;
                    case 2: if (lo) return false; out = configDescriptor(); return true;
                    case 3: out = stringDescriptor(lo); return !out.empty();
                }
                return false;
            case 0x8008: out = {config_}; return true;
            case 0x0009:
                if (lo > 1) return false;
                config_ = lo;
                stopLocked();
                return true;
            case 0x810a: if (r.index > 1) return false; out = {0}; return true;
            case 0x010b:
                // O Windows manda isto logo depois do COMMIT: no modo bulk não significa parar o vídeo.
                return r.index <= 1 && r.value == 0;
            case 0x8000: case 0x8100: case 0x8200: out = {0, 0}; return true;
            case 0x0201:                                             // fim do vídeo no modo bulk
                if (r.value == 0 && r.index == EP_IN) stopLocked();
                return true;
        }
        return false;
    }

    bool submit(DWORD seq, DWORD dir, DWORD ep, DWORD len, const BYTE* setup, const Bytes& data) {
        std::unique_lock<std::mutex> l(m_);
        if (ep == 0) {
            Setup r = {setup[0], setup[1], (WORD)(setup[2] | setup[3] << 8), (WORD)(setup[4] | setup[5] << 8), (WORD)(setup[6] | setup[7] << 8)};
            Bytes out;
            bool ok = (r.type & 0x60) == 0x20 ? video(r, data, out) : (r.type & 0x60) == 0 && standard(r, out);
            trace("ctl %02x %02x v%04x i%04x n%u -> %s %u | %u %u %u", r.type, r.request, r.value, r.index, r.length, ok ? "ok" : "RECUSADO", (unsigned)out.size(),
                  data.size() > 7 ? data[2] : 0, data.size() > 7 ? data[3] : 0, data.size() > 7 ? get32(&data[4]) : 0);
            if (!ok) return reply(seq, -32, nullptr, 0, nullptr, 0, 0);
            DWORD n = dir ? min((DWORD)out.size(), min(len, (DWORD)r.length)) : 0;
            return reply(seq, 0, nullptr, 0, out.data(), n, dir ? n : (DWORD)data.size());
        }
        if (!dir) return reply(seq, -32, nullptr, 0, nullptr, 0, 0);
        if (ep != (EP_IN & 15)) { parked_.push_back(seq); return true; }
        in_.push_back({seq, len});
        if (in_.size() == 1) trace("leitura ep%u %u bytes, video %d", ep, len, streaming_);
        cv_.notify_all();
        return true;
    }

    bool unlink(DWORD seq, DWORD victim) {
        std::lock_guard<std::mutex> l(m_);
        int st = 0;
        trace("cancelar %u", victim);
        for (size_t i = 0; i < in_.size(); i++) if (in_[i].seq == victim) { in_.erase(in_.begin() + i); st = -104; break; }
        for (size_t i = 0; i < parked_.size(); i++) if (parked_[i] == victim) { parked_.erase(parked_.begin() + i); st = -104; break; }
        BYTE h[48] = {};
        be32(h, 4);
        be32(h + 4, seq);
        be32(h + 20, (DWORD)st);
        std::lock_guard<std::mutex> g(send_);
        return sendAll(h, 48);
    }

    // ---- Vídeo ----

    // Um pedido do Windows recebe cada trecho; o cabeçalho UVC só abre cada bloco de 64 KB.
    bool sendFrame(const Bytes& f, BYTE fid, unsigned epoch) {
        const DWORD body = PAYLOAD - HEADER;
        size_t off = 0;
        bool zlp = false;
        while (off < f.size() || zlp) {
            std::unique_lock<std::mutex> l(m_);
            cv_.wait(l, [&] { return dead_ || epoch_ != epoch || !in_.empty(); });
            if (dead_ || epoch_ != epoch) return false;
            Pending p = in_.front();
            in_.pop_front();
            // m_ fica preso até a resposta sair: assim um cancelamento nunca cruza com ela.
            if (zlp || p.len <= HEADER) {
                if (p.len > HEADER) zlp = false;
                if (!reply(p.seq, 0, nullptr, 0, nullptr, 0, 0)) return false;
                continue;
            }
            DWORD in = (DWORD)(off % body);
            size_t left = f.size() - off;
            BYTE h[HEADER] = {HEADER, (BYTE)(0x80 | (left <= body ? 2 : 0) | fid)};
            DWORD hn = in == 0 ? HEADER : 0;
            DWORD n = (DWORD)min(left, (size_t)min(body - in, p.len - hn));
            if (!reply(p.seq, 0, h, hn, &f[off], n, hn + n)) return false;
            off += n;
            // Bloco final que enche o pedido inteiro precisa de uma leitura vazia para terminar.
            zlp = off == f.size() && hn + n == p.len && in + n < body;
        }
        return true;
    }

    void run() {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
        HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
        LARGE_INTEGER q, c;
        QueryPerformanceFrequency(&q);
        auto now = [&] { QueryPerformanceCounter(&c); return c.QuadPart * 1000.0 / q.QuadPart; };
        {
            FrameSource src;
            Jpeg jpeg;
            Bytes nv12, out;
            BYTE fid = 0;
            for (;;) {
                Setting s;
                unsigned epoch;
                {
                    std::unique_lock<std::mutex> l(m_);
                    cv_.wait(l, [&] { return dead_ || streaming_; });
                    if (dead_) break;
                    s = commit_;
                    epoch = epoch_;
                }
                const Mode& m = s.mode();
                double period = s.interval / 10000.0, due = now();
                LONG last = src.seq();
                bool fresh = false, sent = false;
                float quality = 0.88f;
                for (;;) {
                    // Acompanha o ritmo do celular até meio quadro; sem quadro novo, repete o último.
                    for (;;) {
                        double t = now();
                        bool ready = src.seq() != last;
                        if (t >= (fresh ? ready ? due - period / 2 : due + period / 2 : due)) { fresh = ready; break; }
                        LARGE_INTEGER w;
                        w.QuadPart = -10000;
                        if (timer && SetWaitableTimer(timer, &w, 0, nullptr, nullptr, FALSE)) WaitForSingleObject(timer, 20);
                        else Sleep(1);
                        std::lock_guard<std::mutex> l(m_);
                        if (dead_ || epoch_ != epoch) goto next;
                    }
                    {
                        double t = now();
                        due += period;
                        if (due <= t) due = t + period;
                        LONG seq = src.seq();
                        if (seq == last && sent) {            // nada novo: manda de novo o quadro já codificado
                            fid ^= 1;
                            if (!sendFrame(out, fid, epoch)) break;
                            g_frames++;
                            continue;
                        }
                        last = seq;
                        nv12.resize((size_t)m.w * m.h * 3 / 2);
                        src.fill(nv12.data(), m.w, m.w, m.h);
                        toBt601(nv12.data(), m.w, m.h, s.format == 1);
                        if (s.format == 1) {
                            HRESULT hr;
                            for (;;) {
                                out.resize(s.bytes());
                                hr = jpeg.encode(nv12.data(), m.w, m.h, quality, out);
                                if (SUCCEEDED(hr) || quality < 0.4f) break;
                                quality -= 0.2f;      // imagem detalhada demais para o limite
                            }
                            if (FAILED(hr)) { g_error = hr; Sleep(100); continue; }
                        } else {
                            out.resize(s.bytes());
                            BYTE* o = out.data();
                            for (int y = 0; y < m.h; y++) {
                                const BYTE *a = &nv12[(size_t)y * m.w], *k = &nv12[(size_t)(m.h + y / 2) * m.w];
                                for (int x = 0; x < m.w; x += 2) { *o++ = a[x]; *o++ = k[x]; *o++ = a[x + 1]; *o++ = k[x + 1]; }
                            }
                        }
                        fid ^= 1;
                        if (!sendFrame(out, fid, epoch)) break;
                        sent = true;
                        if (g_frames++ % 30 == 0) trace("quadro %u bytes", (unsigned)out.size());
                    }
                }
            next:;
            }
        }
        if (timer) CloseHandle(timer);
        CoUninitialize();
    }

public:
    static std::atomic<bool> g_streaming;
    static std::atomic<int> g_w, g_h, g_error;
    static std::atomic<LONG> g_frames;

    explicit Device(SOCKET s) : s_(s) {}

    static bool readAll(SOCKET s, BYTE* p, size_t n) {
        while (n) {
            int k = recv(s, (char*)p, (int)n, 0);
            if (k <= 0) return false;
            p += k;
            n -= k;
        }
        return true;
    }

    void serve() {
        worker_ = std::thread([this] { run(); });
        BYTE h[48];
        Bytes data;
        while (readAll(s_, h, 48)) {
            DWORD cmd = rd32(h), seq = rd32(h + 4), dir = rd32(h + 12), ep = rd32(h + 16), len = rd32(h + 24);
            if (cmd == 2) { if (!unlink(seq, rd32(h + 20))) break; continue; }
            if (cmd != 1 || len > (64u << 20) || (int)rd32(h + 32) > 0) break;   // sem transferências isócronas
            data.clear();
            if (!dir && len) {
                if (len > (1u << 20)) break;
                data.resize(len);
                if (!readAll(s_, data.data(), len)) break;
            }
            if (!submit(seq, dir, ep, len, h + 40, data)) break;
        }
        dropClient();                  // antes de m_: o envio pode estar parado com ele preso
        {
            std::lock_guard<std::mutex> l(m_);
            dead_ = true;
            stopLocked();
        }
        worker_.join();
    }
};

std::atomic<bool> Device::g_streaming;
std::atomic<int> Device::g_w, Device::g_h, Device::g_error;
std::atomic<LONG> Device::g_frames;

// ---- Servidor ----

SOCKET g_listen = INVALID_SOCKET;
std::thread g_accept, g_serve;
std::atomic<bool> g_attached, g_stop;
int g_port;

// A imagem só pode ir para o driver (processo 4) ou para programas desta mesma sessão do Windows.
bool allowed(SOCKET s) {
    sockaddr_in peer = {}, self = {};
    int n = sizeof peer;
    if (getpeername(s, (sockaddr*)&peer, &n) || (n = sizeof self, getsockname(s, (sockaddr*)&self, &n))) return false;
    std::vector<BYTE> buf;
    DWORD size = 64 * 1024, r;
    do {
        buf.resize(size);
        r = GetExtendedTcpTable(buf.data(), &size, FALSE, AF_INET, TCP_TABLE_OWNER_PID_ALL, 0);
    } while (r == ERROR_INSUFFICIENT_BUFFER);
    if (r) return false;
    const MIB_TCPTABLE_OWNER_PID* t = (const MIB_TCPTABLE_OWNER_PID*)buf.data();
    for (DWORD i = 0; i < t->dwNumEntries; i++) {
        const MIB_TCPROW_OWNER_PID& e = t->table[i];
        if ((WORD)e.dwLocalPort != peer.sin_port || (WORD)e.dwRemotePort != self.sin_port || e.dwLocalAddr != peer.sin_addr.s_addr) continue;
        DWORD a = 0, b = 1;
        return e.dwOwningPid == 4 || (ProcessIdToSessionId(e.dwOwningPid, &a) && ProcessIdToSessionId(GetCurrentProcessId(), &b) && a == b);
    }
    return false;
}

Bytes record() {
    Bytes b(312);
    strcpy_s((char*)&b[0], 256, "/sys/devices/platform/omc/1-1");
    strcpy_s((char*)&b[256], 32, BUSID);
    be32(&b[288], 1);
    be32(&b[292], 1);
    be32(&b[296], 3);                      // alta velocidade
    Bytes d = deviceDescriptor();
    b[300] = d[9]; b[301] = d[8]; b[302] = d[11]; b[303] = d[10]; b[304] = d[13]; b[305] = d[12];
    b[306] = d[4]; b[307] = d[5]; b[308] = d[6];
    b[309] = 1;
    b[310] = 1;
    b[311] = 2;
    return b;
}

void answer(SOCKET s, WORD code, DWORD status, const Bytes& body) {
    Bytes b = {1, 0x11, (BYTE)(code >> 8), (BYTE)code, 0, 0, 0, (BYTE)status};
    b.insert(b.end(), body.begin(), body.end());
    send(s, (const char*)b.data(), (int)b.size(), 0);
}

// Devolve true se a conexão virou o dispositivo e não deve ser fechada aqui.
bool handshake(SOCKET s) {
    DWORD ms = 3000;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char*)&ms, sizeof ms);
    BYTE op[8], id[33] = {};
    if (!allowed(s) || !Device::readAll(s, op, 8) || op[0] != 1 || op[1] != 0x11) return false;
    int code = op[2] << 8 | op[3];
    if (code == 0x8005) {
        Bytes b = {0, 0, 0, 1}, r = record();
        b.insert(b.end(), r.begin(), r.end());
        put(b, {0x0e, 1, 0, 0, 0x0e, 2, 0, 0});
        answer(s, 5, 0, b);
        return false;
    }
    if (code != 0x8003 || !Device::readAll(s, id, 32)) return false;
    if (strcmp((char*)id, BUSID)) { answer(s, 3, 4, {}); return false; }
    if (g_attached) { answer(s, 3, 2, {}); return false; }
    ms = 0;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char*)&ms, sizeof ms);
    int one = 1, big = 1 << 20;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char*)&one, sizeof one);
    setsockopt(s, SOL_SOCKET, SO_SNDBUF, (const char*)&big, sizeof big);
    answer(s, 3, 0, record());
    if (g_serve.joinable()) g_serve.join();
    {
        std::lock_guard<std::mutex> l(g_sock);
        g_client = s;
    }
    g_attached = true;
    g_serve = std::thread([s] {
        { Device d(s); d.serve(); }
        g_attached = false;
    });
    return true;
}

}  // namespace

// Maior largura oferecida aos programas. Chamar antes de cc_usb_start.
API void cc_usb_limit(int width) {
    if (g_port) return;
    MJPEG.clear();
    for (const Mode& m : SIZES) if (m.w <= max(width, 640)) MJPEG.push_back(m);
}

// Abre o servidor em 127.0.0.1 e devolve a porta (0 = falhou).
API int cc_usb_start() {
    if (g_port) return g_port;
    WSADATA wd;
    if (WSAStartup(MAKEWORD(2, 2), &wd)) return 0;
    sockaddr_in a = {};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
#ifdef OMC_TEST
    int ports[] = {0};
#else
    int ports[] = {48490, 0};             // porta fixa: o driver reencontra o app se ele reiniciar
#endif
    for (int p : ports) {
        SOCKET s = socket(AF_INET, SOCK_STREAM, 0);
        int one = 1, n = sizeof a;
        setsockopt(s, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, (const char*)&one, sizeof one);
        a.sin_port = htons((WORD)p);
        if (bind(s, (sockaddr*)&a, sizeof a) == 0 && listen(s, 8) == 0 && getsockname(s, (sockaddr*)&a, &n) == 0) {
            g_listen = s;
            g_port = ntohs(a.sin_port);
            break;
        }
        closesocket(s);
    }
    if (!g_port) { WSACleanup(); return 0; }
    g_stop = false;
    g_accept = std::thread([] {
        for (;;) {
            SOCKET s = accept(g_listen, nullptr, nullptr);
            if (g_stop) { if (s != INVALID_SOCKET) closesocket(s); return; }
            if (s == INVALID_SOCKET) { Sleep(50); continue; }
            if (!handshake(s)) closesocket(s);
        }
    });
    return g_port;
}

API void cc_usb_stop() {
    if (!g_port) return;
    g_stop = true;
    closesocket(g_listen);
    g_accept.join();
    dropClient();
    if (g_serve.joinable()) g_serve.join();
    g_port = 0;
    WSACleanup();
}

// Bit 0: conectada ao Windows. Bit 1: algum programa está recebendo a imagem.
API int cc_usb_state(int* w, int* h, int* frames, int* error) {
    *w = Device::g_w;
    *h = Device::g_h;
    *frames = Device::g_frames;
    *error = Device::g_error;
    return (g_attached ? 1 : 0) | (Device::g_streaming ? 2 : 0);
}
