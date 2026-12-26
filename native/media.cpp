// Decodificador, publicação para a webcam virtual e gravação em MP4 (Media Foundation).
#include "shared.h"
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mftransform.h>
#include <mferror.h>
#include <codecapi.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>
#include <mutex>
#include <vector>
#define API extern "C" __declspec(dllexport)
using Microsoft::WRL::ComPtr;

static HRESULT startup() {
    static HRESULT hr = MFStartup(MF_VERSION, MFSTARTUP_LITE);
    return hr;
}

// ---- Decodificador ----

struct Decoder {
    ComPtr<IMFTransform> mft;
    bool ownSamples = true;
    DWORD outSize = 0;
    int w = 0, h = 0, stride = 0, coded = 0, ox = 0, oy = 0;
    std::mutex m;                // protege frame/fw/fh, lidos pela prévia
    std::vector<BYTE> frame;     // NV12 sem folga entre linhas
    int fw = 0, fh = 0;

    HRESULT setOutput() {
        for (DWORD i = 0;; i++) {
            ComPtr<IMFMediaType> t;
            HRESULT hr = mft->GetOutputAvailableType(0, i, &t);
            if (FAILED(hr)) return hr;
            GUID sub;
            t->GetGUID(MF_MT_SUBTYPE, &sub);
            if (sub != MFVideoFormat_NV12) continue;
            hr = mft->SetOutputType(0, t.Get(), 0);
            if (FAILED(hr)) return hr;
            UINT32 cw = 0, ch = 0, st = 0;
            MFGetAttributeSize(t.Get(), MF_MT_FRAME_SIZE, &cw, &ch);
            if (FAILED(t->GetUINT32(MF_MT_DEFAULT_STRIDE, &st)) || (INT32)st <= 0) st = cw;
            stride = st;
            coded = ch;
            w = cw;
            h = ch;
            ox = oy = 0;
            MFVideoArea a;
            if (SUCCEEDED(t->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, (UINT8*)&a, sizeof a, nullptr)) && a.Area.cx > 0) {
                w = a.Area.cx;
                h = a.Area.cy;
                ox = a.OffsetX.value;
                oy = a.OffsetY.value;
            }
            w &= ~1;
            h &= ~1;
            MFT_OUTPUT_STREAM_INFO si = {};
            mft->GetOutputStreamInfo(0, &si);
            ownSamples = !(si.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES));
            outSize = max(si.cbSize, (DWORD)(stride * coded * 3 / 2));
            return S_OK;
        }
    }

    HRESULT init(bool hevc) {
        HRESULT hr = startup();
        if (FAILED(hr)) return hr;
        MFT_REGISTER_TYPE_INFO in = {MFMediaType_Video, hevc ? MFVideoFormat_HEVC : MFVideoFormat_H264};
        if (!hevc) hr = CoCreateInstance(CLSID_CMSH264DecoderMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&mft));
        else {
            IMFActivate** act = nullptr;
            UINT32 n = 0;
            hr = MFTEnumEx(MFT_CATEGORY_VIDEO_DECODER, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_SORTANDFILTER, &in, nullptr, &act, &n);
            if (SUCCEEDED(hr) && n == 0) hr = MF_E_TOPO_CODEC_NOT_FOUND;
            if (SUCCEEDED(hr)) hr = act[0]->ActivateObject(IID_PPV_ARGS(&mft));
            for (UINT32 i = 0; i < n; i++) act[i]->Release();
            CoTaskMemFree(act);
        }
        if (FAILED(hr)) return hr;
        ComPtr<IMFAttributes> at;
        if (SUCCEEDED(mft->GetAttributes(&at))) at->SetUINT32(CODECAPI_AVLowLatencyMode, TRUE);
        ComPtr<IMFMediaType> t;
        MFCreateMediaType(&t);
        t->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        t->SetGUID(MF_MT_SUBTYPE, in.guidSubtype);
        t->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        MFSetAttributeSize(t.Get(), MF_MT_FRAME_SIZE, 1920, 1080);
        hr = mft->SetInputType(0, t.Get(), 0);
        if (SUCCEEDED(hr)) hr = setOutput();
        if (SUCCEEDED(hr)) hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        return hr;
    }

    HRESULT store(IMFSample* s) {
        ComPtr<IMFMediaBuffer> b;
        HRESULT hr = s->ConvertToContiguousBuffer(&b);
        if (FAILED(hr)) return hr;
        BYTE* p;
        DWORD len;
        hr = b->Lock(&p, nullptr, &len);
        if (FAILED(hr)) return hr;
        if (len >= (DWORD)(stride * coded * 3 / 2)) {
            std::lock_guard<std::mutex> g(m);
            frame.resize((size_t)w * h * 3 / 2);
            for (int y = 0; y < h; y++) memcpy(&frame[(size_t)y * w], p + (size_t)(y + oy) * stride + ox, w);
            const BYTE* uv = p + (size_t)stride * coded;
            for (int y = 0; y < h / 2; y++) memcpy(&frame[(size_t)(h + y) * w], uv + (size_t)(y + oy / 2) * stride + (ox & ~1), w);
            fw = w;
            fh = h;
        }
        b->Unlock();
        return S_OK;
    }

    // Retorna quantos quadros saíram, ou HRESULT negativo.
    int drain() {
        int n = 0;
        for (;;) {
            MFT_OUTPUT_DATA_BUFFER o = {};
            ComPtr<IMFSample> s;
            if (ownSamples) {
                ComPtr<IMFMediaBuffer> b;
                MFCreateSample(&s);
                HRESULT hr = MFCreateMemoryBuffer(outSize, &b);
                if (FAILED(hr)) return hr;
                s->AddBuffer(b.Get());
                o.pSample = s.Get();
            }
            DWORD st;
            HRESULT hr = mft->ProcessOutput(0, 1, &o, &st);
            if (o.pEvents) o.pEvents->Release();
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return n;
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                hr = setOutput();
                if (FAILED(hr)) return hr;
                continue;
            }
            if (FAILED(hr)) return hr;
            if (!ownSamples) s.Attach(o.pSample);
            if (s && SUCCEEDED(store(s.Get()))) n++;
        }
    }

    int push(const BYTE* d, int len, int64_t pts) {
        ComPtr<IMFMediaBuffer> b;
        ComPtr<IMFSample> s;
        HRESULT hr = MFCreateMemoryBuffer(len, &b);
        if (FAILED(hr)) return hr;
        BYTE* p;
        b->Lock(&p, nullptr, nullptr);
        memcpy(p, d, len);
        b->Unlock();
        b->SetCurrentLength(len);
        MFCreateSample(&s);
        s->AddBuffer(b.Get());
        s->SetSampleTime(pts);
        hr = mft->ProcessInput(0, s.Get(), 0);
        int n = 0;
        if (hr == MF_E_NOTACCEPTING) {
            n = drain();
            if (n < 0) return n;
            hr = mft->ProcessInput(0, s.Get(), 0);
        }
        if (FAILED(hr)) return hr;
        int r = drain();
        return r < 0 ? r : n + r;
    }
};

API Decoder* cc_dec_create(int hevc, int* hr) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    Decoder* d = new Decoder();
    *hr = d->init(hevc != 0);
    if (FAILED(*hr)) { delete d; d = nullptr; }
    return d;
}
API void cc_dec_free(Decoder* d) { delete d; }
API int cc_dec_push(Decoder* d, const BYTE* data, int len, int64_t pts) { return d->push(data, len, pts); }
API void cc_dec_size(Decoder* d, int* w, int* h) {
    std::lock_guard<std::mutex> g(d->m);
    *w = d->fw;
    *h = d->fh;
}

static inline BYTE clip(int v) { return v < 0 ? 0 : v > 255 ? 255 : (BYTE)v; }

// NV12 (BT.709, faixa limitada) -> BGRA, pulando pixels por "step".
API int cc_dec_bgra(Decoder* d, BYTE* out, int stride, int ow, int oh, int step) {
    std::lock_guard<std::mutex> g(d->m);
    if (d->frame.empty() || step < 1 || ow > d->fw / step || oh > d->fh / step) return 0;
    int w = d->fw;
    const BYTE* base = d->frame.data();
    const BYTE* cb = base + (size_t)w * d->fh;
    for (int y = 0; y < oh; y++) {
        const BYTE* py = base + (size_t)(y * step) * w;
        const BYTE* pc = cb + (size_t)(y * step / 2) * w;
        BYTE* o = out + (size_t)y * stride;
        for (int x = 0; x < ow; x++, o += 4) {
            int sx = x * step, c = (py[sx] - 16) * 298 + 128, i = sx & ~1;
            int u = pc[i] - 128, v = pc[i + 1] - 128;
            o[0] = clip((c + 541 * u) >> 8);
            o[1] = clip((c - 55 * u - 136 * v) >> 8);
            o[2] = clip((c + 459 * v) >> 8);
            o[3] = 255;
        }
    }
    return 1;
}

// ---- Publicação ----

static HANDLE g_map;
static BYTE* g_mem;
static std::mutex g_pub;

API int cc_pub_open() {
    std::lock_guard<std::mutex> g(g_pub);
    if (g_mem) return 1;
    g_map = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, 0, CC_MAP_SIZE, CC_MAP_NAME);
    if (!g_map) return 0;
    g_mem = (BYTE*)MapViewOfFile(g_map, FILE_MAP_ALL_ACCESS, 0, 0, CC_MAP_SIZE);
    if (!g_mem) { CloseHandle(g_map); g_map = nullptr; return 0; }
    CcHeader* h = (CcHeader*)g_mem;
    if (h->magic != CC_MAGIC) { h->latest = -1; MemoryBarrier(); h->magic = CC_MAGIC; }
    return 1;
}

template <class Write> static void publish(int w, int h, Write write) {
    if (!g_mem || w < 2 || h < 2 || (uint64_t)w * h * 3 / 2 > CC_SLOT) return;
    CcHeader* hd = (CcHeader*)g_mem;
    LONG slot = (hd->latest + 1) % (LONG)CC_SLOTS;
    hd->w[slot] = w;
    hd->h[slot] = h;
    write(g_mem + CC_DATA + (size_t)CC_SLOT * slot);
    MemoryBarrier();
    hd->tick = (LONG)GetTickCount();
    InterlockedExchange(&hd->latest, slot);
    InterlockedIncrement(&hd->seq);
}

API void cc_pub_decoded(Decoder* d) {
    std::lock_guard<std::mutex> g(g_pub);
    std::lock_guard<std::mutex> k(d->m);
    publish(d->fw, d->fh, [&](BYTE* p) { memcpy(p, d->frame.data(), d->frame.size()); });
}

// Mantém a imagem atual válida (vídeo congelado de propósito).
API void cc_pub_touch() {
    std::lock_guard<std::mutex> g(g_pub);
    if (g_mem) ((CcHeader*)g_mem)->tick = (LONG)GetTickCount();
}

API void cc_pub_bgra(const BYTE* s, int stride, int w, int h) {
    std::lock_guard<std::mutex> g(g_pub);
    publish(w, h, [&](BYTE* p) {
        BYTE* uv = p + (size_t)w * h;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                const BYTE* c = s + (size_t)y * stride + x * 4;
                p[(size_t)y * w + x] = (BYTE)(16 + ((47 * c[2] + 157 * c[1] + 16 * c[0] + 128) >> 8));
                if (!(y & 1) && !(x & 1)) {
                    uv[(size_t)(y / 2) * w + x] = clip(128 + ((-26 * c[2] - 86 * c[1] + 112 * c[0] + 128) >> 8));
                    uv[(size_t)(y / 2) * w + x + 1] = clip(128 + ((112 * c[2] - 102 * c[1] - 10 * c[0] + 128) >> 8));
                }
            }
    });
}

// ---- Gravação: vídeo copiado sem recodificar, áudio em AAC ----

struct Recorder {
    ComPtr<IMFSinkWriter> w;
    DWORD video = 0, audio = 0;
    bool hasAudio = false, begun = false;
    int64_t lastV = -1;
    std::mutex m;
};

API Recorder* cc_rec_open(const wchar_t* path, int hevc, int w, int h, int fps, const BYTE* csd, int csdLen, int audio, int* out) {
    Recorder* r = new Recorder();
    auto run = [&]() -> HRESULT {
        HRESULT hr = startup();
        if (FAILED(hr)) return hr;
        ComPtr<IMFAttributes> at;
        MFCreateAttributes(&at, 2);
        at->SetGUID(MF_TRANSCODE_CONTAINERTYPE, MFTranscodeContainerType_MPEG4);
        at->SetUINT32(MF_SINK_WRITER_DISABLE_THROTTLING, TRUE);
        if (FAILED(hr = MFCreateSinkWriterFromURL(path, nullptr, at.Get(), &r->w))) return hr;
        ComPtr<IMFMediaType> v;
        MFCreateMediaType(&v);
        v->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        v->SetGUID(MF_MT_SUBTYPE, hevc ? MFVideoFormat_HEVC : MFVideoFormat_H264);
        v->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        MFSetAttributeSize(v.Get(), MF_MT_FRAME_SIZE, w, h);
        MFSetAttributeRatio(v.Get(), MF_MT_FRAME_RATE, fps, 1);
        MFSetAttributeRatio(v.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
        v->SetBlob(MF_MT_MPEG_SEQUENCE_HEADER, csd, csdLen);
        if (FAILED(hr = r->w->AddStream(v.Get(), &r->video))) return hr;
        if (FAILED(hr = r->w->SetInputMediaType(r->video, v.Get(), nullptr))) return hr;
        if (audio) {
            ComPtr<IMFMediaType> a, p;
            MFCreateMediaType(&a);
            a->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
            a->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC);
            a->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
            a->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
            a->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 1);
            a->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 16000);
            if (FAILED(hr = r->w->AddStream(a.Get(), &r->audio))) return hr;
            MFCreateMediaType(&p);
            p->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
            p->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_PCM);
            p->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
            p->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
            p->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 1);
            p->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT, 2);
            p->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 96000);
            if (FAILED(hr = r->w->SetInputMediaType(r->audio, p.Get(), nullptr))) return hr;
            r->hasAudio = true;
        }
        if (SUCCEEDED(hr = r->w->BeginWriting())) r->begun = true;
        return hr;
    };
    *out = run();
    if (FAILED(*out)) { delete r; r = nullptr; }
    return r;
}

static HRESULT writeSample(Recorder* r, DWORD stream, const BYTE* d, int len, int64_t t, int64_t dur, bool key) {
    ComPtr<IMFMediaBuffer> b;
    ComPtr<IMFSample> s;
    HRESULT hr = MFCreateMemoryBuffer(len, &b);
    if (FAILED(hr)) return hr;
    BYTE* p;
    b->Lock(&p, nullptr, nullptr);
    memcpy(p, d, len);
    b->Unlock();
    b->SetCurrentLength(len);
    MFCreateSample(&s);
    s->AddBuffer(b.Get());
    s->SetSampleTime(t);
    s->SetSampleDuration(dur);
    if (key) s->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
    return r->w->WriteSample(stream, s.Get());
}

// Tempos em unidades de 100 ns desde o início da gravação.
API int cc_rec_video(Recorder* r, const BYTE* d, int len, int64_t t, int64_t dur, int key) {
    std::lock_guard<std::mutex> g(r->m);
    if (t <= r->lastV) t = r->lastV + 1000;
    r->lastV = t;
    return writeSample(r, r->video, d, len, t, dur, key != 0);
}
API int cc_rec_audio(Recorder* r, const BYTE* d, int len, int64_t t) {
    std::lock_guard<std::mutex> g(r->m);
    return r->hasAudio ? writeSample(r, r->audio, d, len, t, (int64_t)len * 10000000 / 96000, false) : S_OK;
}
API int cc_rec_close(Recorder* r) {
    HRESULT hr = r->begun ? r->w->Finalize() : S_OK;
    delete r;
    return hr;
}
