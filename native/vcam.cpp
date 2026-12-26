// Webcam virtual DirectShow "OMC", sem dependências além do Windows.
#include "frames.h"
#include <dshow.h>
#include <dvdmedia.h>
#include <olectl.h>
#include <new>
#include <vector>
#include <stdio.h>

// {6E1B5B1C-3C0E-4C55-9E0B-6C1D0A7CE1CA}
static const GUID CLSID_OMC = {0x6e1b5b1c, 0x3c0e, 0x4c55, {0x9e, 0x0b, 0x6c, 0x1d, 0x0a, 0x7c, 0xe1, 0xca}};
static const wchar_t* const NAME = L"OMC";
static const GUID SUB_NV12 = {0x3231564e, 0, 0x10, {0x80, 0, 0, 0xaa, 0, 0x38, 0x9b, 0x71}};

// Interface do FilterMapper2 que não vem nos cabeçalhos do SDK.
MIDL_INTERFACE("97f7c4d4-547b-4a5f-8332-536430ad2e4d")
IAMFilterData : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE ParseFilterData(BYTE* data, ULONG n, BYTE** regFilter2) = 0;
    virtual HRESULT STDMETHODCALLTYPE CreateFilterData(REGFILTER2* f, BYTE** data, ULONG* n) = 0;
};

static HRESULT dupStr(const wchar_t* s, LPWSTR* out) {
    size_t n = (wcslen(s) + 1) * sizeof(wchar_t);
    *out = (LPWSTR)CoTaskMemAlloc(n);
    if (!*out) return E_OUTOFMEMORY;
    memcpy(*out, s, n);
    return S_OK;
}

static HMODULE g_module;
static volatile LONG g_refs;

// ---- Tipos de mídia ----

struct Format { int w, h, fps; bool nv12; };
static const int SIZES[][2] = {{1920, 1080}, {1280, 720}, {640, 480}, {640, 360}, {960, 540}, {2560, 1440}, {3840, 2160}, {1080, 1920}, {720, 1280}};
static const int NSIZES = _countof(SIZES);
static const int NTYPES = NSIZES * 4;      // {NV12, YUY2} x {30, 60}

static Format formatAt(int i) {
    Format f;
    f.nv12 = (i & 1) == 0;
    f.fps = (i & 2) ? 60 : 30;
    f.w = SIZES[i / 4][0];
    f.h = SIZES[i / 4][1];
    return f;
}

static DWORD imageSize(const Format& f) { return f.nv12 ? f.w * f.h * 3 / 2 : f.w * f.h * 2; }

static void freeType(AM_MEDIA_TYPE& t) {
    if (t.pbFormat) CoTaskMemFree(t.pbFormat);
    if (t.pUnk) t.pUnk->Release();
    t.pbFormat = nullptr;
    t.cbFormat = 0;
    t.pUnk = nullptr;
}

static HRESULT copyType(AM_MEDIA_TYPE& d, const AM_MEDIA_TYPE& s) {
    d = s;
    d.pbFormat = nullptr;
    if (s.cbFormat && s.pbFormat) {
        d.pbFormat = (BYTE*)CoTaskMemAlloc(s.cbFormat);
        if (!d.pbFormat) { d.cbFormat = 0; d.pUnk = nullptr; return E_OUTOFMEMORY; }
        memcpy(d.pbFormat, s.pbFormat, s.cbFormat);
    }
    if (d.pUnk) d.pUnk->AddRef();
    return S_OK;
}

static HRESULT makeType(AM_MEDIA_TYPE& t, const Format& f) {
    ZeroMemory(&t, sizeof t);
    VIDEOINFOHEADER* v = (VIDEOINFOHEADER*)CoTaskMemAlloc(sizeof(VIDEOINFOHEADER));
    if (!v) return E_OUTOFMEMORY;
    ZeroMemory(v, sizeof *v);
    v->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    v->bmiHeader.biWidth = f.w;
    v->bmiHeader.biHeight = f.h;
    v->bmiHeader.biPlanes = 1;
    v->bmiHeader.biBitCount = f.nv12 ? 12 : 16;
    v->bmiHeader.biCompression = f.nv12 ? MAKEFOURCC('N', 'V', '1', '2') : MAKEFOURCC('Y', 'U', 'Y', '2');
    v->bmiHeader.biSizeImage = imageSize(f);
    v->AvgTimePerFrame = 10000000 / f.fps;
    v->dwBitRate = v->bmiHeader.biSizeImage * 8 * f.fps;
    SetRect(&v->rcSource, 0, 0, f.w, f.h);
    v->rcTarget = v->rcSource;
    t.majortype = MEDIATYPE_Video;
    t.subtype = f.nv12 ? SUB_NV12 : MEDIASUBTYPE_YUY2;
    t.formattype = FORMAT_VideoInfo;
    t.bFixedSizeSamples = TRUE;
    t.lSampleSize = v->bmiHeader.biSizeImage;
    t.cbFormat = sizeof *v;
    t.pbFormat = (BYTE*)v;
    return S_OK;
}

static AM_MEDIA_TYPE* newType(const Format& f) {
    AM_MEDIA_TYPE* t = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof *t);
    if (t && FAILED(makeType(*t, f))) { CoTaskMemFree(t); t = nullptr; }
    return t;
}

// Aceita qualquer tamanho par razoável, já que a imagem é redimensionada aqui.
static bool parseType(const AM_MEDIA_TYPE* t, Format& f) {
    if (!t || t->majortype != MEDIATYPE_Video || t->formattype != FORMAT_VideoInfo) return false;
    if (!t->pbFormat || t->cbFormat < sizeof(VIDEOINFOHEADER)) return false;
    if (t->subtype == SUB_NV12) f.nv12 = true;
    else if (t->subtype == MEDIASUBTYPE_YUY2) f.nv12 = false;
    else return false;
    const VIDEOINFOHEADER* v = (const VIDEOINFOHEADER*)t->pbFormat;
    f.w = v->bmiHeader.biWidth;
    f.h = abs(v->bmiHeader.biHeight);
    if (f.w < 16 || f.h < 16 || f.w > 4096 || f.h > 4096 || (f.w & 1) || (f.h & 1)) return false;
    f.fps = v->AvgTimePerFrame > 0 ? (int)((10000000 + v->AvgTimePerFrame / 2) / v->AvgTimePerFrame) : 30;
    if (f.fps < 1) f.fps = 1;
    if (f.fps > 60) f.fps = 60;
    return true;
}

// ---- Pino e filtro ----

class Filter;

class EnumTypes : public IEnumMediaTypes {
    LONG ref_ = 1;
    int pos_;
    Format first_;
    bool hasFirst_;
public:
    EnumTypes(int pos, const Format& f, bool has) : pos_(pos), first_(f), hasFirst_(has) { InterlockedIncrement(&g_refs); }
    ~EnumTypes() { InterlockedDecrement(&g_refs); }
    STDMETHODIMP QueryInterface(REFIID r, void** p) {
        if (!p) return E_POINTER;
        if (r == IID_IUnknown || r == IID_IEnumMediaTypes) { *p = this; AddRef(); return S_OK; }
        *p = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return InterlockedIncrement(&ref_); }
    STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&ref_); if (!r) delete this; return r; }
    int count() const { return hasFirst_ ? 1 : NTYPES; }
    STDMETHODIMP Next(ULONG n, AM_MEDIA_TYPE** out, ULONG* got) {
        if (!out || (n > 1 && !got)) return E_POINTER;
        ULONG i = 0;
        while (i < n && pos_ < count()) {
            out[i] = newType(hasFirst_ ? first_ : formatAt(pos_));
            if (!out[i]) break;
            pos_++;
            i++;
        }
        if (got) *got = i;
        return i == n ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG n) { pos_ += n; return pos_ <= count() ? S_OK : S_FALSE; }
    STDMETHODIMP Reset() { pos_ = 0; return S_OK; }
    STDMETHODIMP Clone(IEnumMediaTypes** p) {
        if (!p) return E_POINTER;
        *p = new (std::nothrow) EnumTypes(pos_, first_, hasFirst_);
        return *p ? S_OK : E_OUTOFMEMORY;
    }
};

class EnumPins : public IEnumPins {
    LONG ref_ = 1;
    IPin* pin_;
    ULONG pos_;
public:
    EnumPins(IPin* p, ULONG pos) : pin_(p), pos_(pos) { pin_->AddRef(); InterlockedIncrement(&g_refs); }
    ~EnumPins() { pin_->Release(); InterlockedDecrement(&g_refs); }
    STDMETHODIMP QueryInterface(REFIID r, void** p) {
        if (!p) return E_POINTER;
        if (r == IID_IUnknown || r == IID_IEnumPins) { *p = this; AddRef(); return S_OK; }
        *p = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return InterlockedIncrement(&ref_); }
    STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&ref_); if (!r) delete this; return r; }
    STDMETHODIMP Next(ULONG n, IPin** out, ULONG* got) {
        if (!out || (n > 1 && !got)) return E_POINTER;
        ULONG i = 0;
        if (n && pos_ == 0) { out[0] = pin_; pin_->AddRef(); pos_ = 1; i = 1; }
        if (got) *got = i;
        return i == n ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG n) { pos_ += n; return pos_ <= 1 ? S_OK : S_FALSE; }
    STDMETHODIMP Reset() { pos_ = 0; return S_OK; }
    STDMETHODIMP Clone(IEnumPins** p) {
        if (!p) return E_POINTER;
        *p = new (std::nothrow) EnumPins(pin_, pos_);
        return *p ? S_OK : E_OUTOFMEMORY;
    }
};

struct Lock {
    CRITICAL_SECTION* c;
    explicit Lock(CRITICAL_SECTION& s) : c(&s) { EnterCriticalSection(c); }
    ~Lock() { LeaveCriticalSection(c); }
};

class Pin : public IPin, public IAMStreamConfig, public IKsPropertySet {
public:
    Filter* f_;
    IPin* peer_ = nullptr;
    IMemInputPin* input_ = nullptr;
    IMemAllocator* alloc_ = nullptr;
    AM_MEDIA_TYPE type_ = {};
    Format cur_ = formatAt(0);
    bool chosen_ = false;
    HANDLE thread_ = nullptr;
    HANDLE quit_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);

    explicit Pin(Filter* f) : f_(f) {}
    ~Pin() { freeType(type_); CloseHandle(quit_); }

    STDMETHODIMP QueryInterface(REFIID r, void** p);
    STDMETHODIMP_(ULONG) AddRef();
    STDMETHODIMP_(ULONG) Release();

    // IPin
    STDMETHODIMP Connect(IPin* to, const AM_MEDIA_TYPE* t);
    STDMETHODIMP ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) { return E_UNEXPECTED; }
    STDMETHODIMP Disconnect();
    STDMETHODIMP ConnectedTo(IPin** p);
    STDMETHODIMP ConnectionMediaType(AM_MEDIA_TYPE* t);
    STDMETHODIMP QueryPinInfo(PIN_INFO* i);
    STDMETHODIMP QueryDirection(PIN_DIRECTION* d) { if (!d) return E_POINTER; *d = PINDIR_OUTPUT; return S_OK; }
    STDMETHODIMP QueryId(LPWSTR* id) { return id ? dupStr(L"Capture", id) : E_POINTER; }
    STDMETHODIMP QueryAccept(const AM_MEDIA_TYPE* t) { Format f; return parseType(t, f) ? S_OK : S_FALSE; }
    STDMETHODIMP EnumMediaTypes(IEnumMediaTypes** p) {
        if (!p) return E_POINTER;
        *p = new (std::nothrow) EnumTypes(0, cur_, chosen_);
        return *p ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP QueryInternalConnections(IPin**, ULONG*) { return E_NOTIMPL; }
    STDMETHODIMP EndOfStream() { return E_UNEXPECTED; }
    STDMETHODIMP BeginFlush() { return E_UNEXPECTED; }
    STDMETHODIMP EndFlush() { return E_UNEXPECTED; }
    STDMETHODIMP NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) { return S_OK; }

    // IAMStreamConfig
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* t);
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** t) {
        if (!t) return E_POINTER;
        *t = newType(cur_);
        return *t ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP GetNumberOfCapabilities(int* n, int* size) {
        if (!n || !size) return E_POINTER;
        *n = NTYPES;
        *size = sizeof(VIDEO_STREAM_CONFIG_CAPS);
        return S_OK;
    }
    STDMETHODIMP GetStreamCaps(int i, AM_MEDIA_TYPE** t, BYTE* caps);

    // IKsPropertySet: identifica o pino como captura
    STDMETHODIMP Set(REFGUID, DWORD, void*, DWORD, void*, DWORD) { return E_NOTIMPL; }
    STDMETHODIMP Get(REFGUID set, DWORD id, void*, DWORD, void* data, DWORD len, DWORD* ret) {
        if (set != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (id != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (!data && !ret) return E_POINTER;
        if (ret) *ret = sizeof(GUID);
        if (!data) return S_OK;
        if (len < sizeof(GUID)) return E_UNEXPECTED;
        *(GUID*)data = PIN_CATEGORY_CAPTURE;
        return S_OK;
    }
    STDMETHODIMP QuerySupported(REFGUID set, DWORD id, DWORD* s) {
        if (set != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (id != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (s) *s = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }

    HRESULT tryConnect(IPin* to, const AM_MEDIA_TYPE& t);
    void drop();
    HRESULT activate();
    void deactivate();
    static DWORD WINAPI entry(void* p) { ((Pin*)p)->loop(); return 0; }
    void loop();
};

class Filter : public IBaseFilter, public IAMFilterMiscFlags {
    LONG ref_ = 1;
public:
    CRITICAL_SECTION cs_;
    volatile FILTER_STATE state_ = State_Stopped;
    IReferenceClock* clock_ = nullptr;
    volatile REFERENCE_TIME start_ = 0;
    IFilterGraph* graph_ = nullptr;      // sem AddRef, como manda a documentação
    WCHAR name_[128];
    Pin pin_;

    Filter() : pin_(this) {
        InitializeCriticalSection(&cs_);
        wcscpy_s(name_, NAME);
        InterlockedIncrement(&g_refs);
    }
    ~Filter() {
        pin_.deactivate();
        pin_.drop();
        if (clock_) clock_->Release();
        DeleteCriticalSection(&cs_);
        InterlockedDecrement(&g_refs);
    }
    STDMETHODIMP QueryInterface(REFIID r, void** p) {
        if (!p) return E_POINTER;
        if (r == IID_IUnknown || r == IID_IPersist || r == IID_IMediaFilter || r == IID_IBaseFilter) *p = (IBaseFilter*)this;
        else if (r == IID_IAMFilterMiscFlags) *p = (IAMFilterMiscFlags*)this;
        else { *p = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() { return InterlockedIncrement(&ref_); }
    STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&ref_); if (!r) delete this; return r; }
    STDMETHODIMP GetClassID(CLSID* c) { if (!c) return E_POINTER; *c = CLSID_OMC; return S_OK; }
    STDMETHODIMP_(ULONG) GetMiscFlags() { return AM_FILTER_MISC_FLAGS_IS_SOURCE; }

    STDMETHODIMP Stop() {
        { Lock l(cs_); state_ = State_Stopped; }
        pin_.deactivate();
        return S_OK;
    }
    STDMETHODIMP Pause() {
        HRESULT hr = S_OK;
        bool was;
        { Lock l(cs_); was = state_ == State_Stopped; state_ = State_Paused; }
        if (was) hr = pin_.activate();
        if (FAILED(hr)) { Lock l(cs_); state_ = State_Stopped; }
        return hr;
    }
    STDMETHODIMP Run(REFERENCE_TIME t) {
        if (state_ == State_Stopped) {
            HRESULT hr = Pause();
            if (FAILED(hr)) return hr;
        }
        Lock l(cs_);
        start_ = t;
        state_ = State_Running;
        return S_OK;
    }
    STDMETHODIMP GetState(DWORD, FILTER_STATE* s) {
        if (!s) return E_POINTER;
        *s = state_;
        return state_ == State_Paused ? VFW_S_CANT_CUE : S_OK;   // fonte ao vivo não envia nada em pausa
    }
    STDMETHODIMP SetSyncSource(IReferenceClock* c) {
        Lock l(cs_);
        if (c) c->AddRef();
        if (clock_) clock_->Release();
        clock_ = c;
        return S_OK;
    }
    STDMETHODIMP GetSyncSource(IReferenceClock** c) {
        if (!c) return E_POINTER;
        Lock l(cs_);
        *c = clock_;
        if (clock_) clock_->AddRef();
        return S_OK;
    }
    STDMETHODIMP EnumPins(IEnumPins** p) {
        if (!p) return E_POINTER;
        *p = new (std::nothrow) ::EnumPins(&pin_, 0);
        return *p ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP FindPin(LPCWSTR id, IPin** p) {
        if (!p) return E_POINTER;
        *p = nullptr;
        if (!id || wcscmp(id, L"Capture")) return VFW_E_NOT_FOUND;
        *p = &pin_;
        pin_.AddRef();
        return S_OK;
    }
    STDMETHODIMP QueryFilterInfo(FILTER_INFO* i) {
        if (!i) return E_POINTER;
        wcscpy_s(i->achName, name_);
        i->pGraph = graph_;
        if (graph_) graph_->AddRef();
        return S_OK;
    }
    STDMETHODIMP JoinFilterGraph(IFilterGraph* g, LPCWSTR n) {
        Lock l(cs_);
        graph_ = g;
        if (n) wcsncpy_s(name_, n, _TRUNCATE);
        return S_OK;
    }
    STDMETHODIMP QueryVendorInfo(LPWSTR* v) { return v ? dupStr(NAME, v) : E_POINTER; }

    // Tempo de fluxo atual, ou -1 sem relógio.
    REFERENCE_TIME streamTime() {
        Lock l(cs_);
        REFERENCE_TIME now;
        if (!clock_ || FAILED(clock_->GetTime(&now))) return -1;
        return now - start_;
    }
};

STDMETHODIMP Pin::QueryInterface(REFIID r, void** p) {
    if (!p) return E_POINTER;
    if (r == IID_IUnknown || r == IID_IPin) *p = (IPin*)this;
    else if (r == IID_IAMStreamConfig) *p = (IAMStreamConfig*)this;
    else if (r == IID_IKsPropertySet) *p = (IKsPropertySet*)this;
    else { *p = nullptr; return E_NOINTERFACE; }
    AddRef();
    return S_OK;
}
STDMETHODIMP_(ULONG) Pin::AddRef() { return f_->AddRef(); }
STDMETHODIMP_(ULONG) Pin::Release() { return f_->Release(); }

STDMETHODIMP Pin::ConnectedTo(IPin** p) {
    if (!p) return E_POINTER;
    Lock l(f_->cs_);
    *p = peer_;
    if (!peer_) return VFW_E_NOT_CONNECTED;
    peer_->AddRef();
    return S_OK;
}

STDMETHODIMP Pin::ConnectionMediaType(AM_MEDIA_TYPE* t) {
    if (!t) return E_POINTER;
    Lock l(f_->cs_);
    if (!peer_) { ZeroMemory(t, sizeof *t); return VFW_E_NOT_CONNECTED; }
    return copyType(*t, type_);
}

STDMETHODIMP Pin::QueryPinInfo(PIN_INFO* i) {
    if (!i) return E_POINTER;
    i->pFilter = f_;
    f_->AddRef();
    i->dir = PINDIR_OUTPUT;
    wcscpy_s(i->achName, L"Capture");
    return S_OK;
}

STDMETHODIMP Pin::Connect(IPin* to, const AM_MEDIA_TYPE* t) {
    if (!to) return E_POINTER;
    Lock l(f_->cs_);
    if (peer_) return VFW_E_ALREADY_CONNECTED;
    if (f_->state_ != State_Stopped) return VFW_E_NOT_STOPPED;
    if (t && t->formattype != GUID_NULL) return tryConnect(to, *t);
    HRESULT last = VFW_E_NO_ACCEPTABLE_TYPES;
    int n = chosen_ ? 1 : NTYPES;
    for (int i = 0; i < n; i++) {
        AM_MEDIA_TYPE m;
        if (FAILED(makeType(m, chosen_ ? cur_ : formatAt(i)))) return E_OUTOFMEMORY;
        bool match = !t || ((t->majortype == GUID_NULL || t->majortype == m.majortype) && (t->subtype == GUID_NULL || t->subtype == m.subtype));
        HRESULT hr = match ? tryConnect(to, m) : VFW_E_TYPE_NOT_ACCEPTED;
        freeType(m);
        if (SUCCEEDED(hr)) return hr;
        if (match) last = hr;
    }
    return last;
}

HRESULT Pin::tryConnect(IPin* to, const AM_MEDIA_TYPE& t) {
    Format f;
    if (!parseType(&t, f)) return VFW_E_TYPE_NOT_ACCEPTED;
    freeType(type_);
    HRESULT hr = copyType(type_, t);
    if (FAILED(hr)) return hr;
    peer_ = to;
    peer_->AddRef();
    hr = to->ReceiveConnection(this, &t);
    if (FAILED(hr)) {
        peer_->Release();
        peer_ = nullptr;
        return hr;
    }
    hr = to->QueryInterface(IID_IMemInputPin, (void**)&input_);
    if (SUCCEEDED(hr)) {
        ALLOCATOR_PROPERTIES want = {}, got = {};
        input_->GetAllocatorRequirements(&want);
        want.cbBuffer = max(want.cbBuffer, (long)imageSize(f));
        want.cBuffers = max(want.cBuffers, 4L);
        if (want.cbAlign < 1) want.cbAlign = 1;
        if (FAILED(input_->GetAllocator(&alloc_))) alloc_ = nullptr;
        for (int i = 0; i < 2; i++) {
            if (!alloc_) hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER, IID_IMemAllocator, (void**)&alloc_);
            if (SUCCEEDED(hr)) hr = alloc_->SetProperties(&want, &got);
            if (SUCCEEDED(hr) && got.cbBuffer < (long)imageSize(f)) hr = E_FAIL;
            if (SUCCEEDED(hr)) hr = input_->NotifyAllocator(alloc_, FALSE);
            if (SUCCEEDED(hr) || i) break;
            if (alloc_) alloc_->Release();
            alloc_ = nullptr;
            hr = S_OK;
        }
    }
    if (FAILED(hr)) {
        to->Disconnect();
        drop();
        return hr;
    }
    cur_ = f;
    return S_OK;
}

void Pin::drop() {
    if (alloc_) alloc_->Release();
    if (input_) input_->Release();
    if (peer_) peer_->Release();
    alloc_ = nullptr;
    input_ = nullptr;
    peer_ = nullptr;
}

STDMETHODIMP Pin::Disconnect() {
    Lock l(f_->cs_);
    if (f_->state_ != State_Stopped) return VFW_E_NOT_STOPPED;
    if (!peer_) return S_FALSE;
    drop();
    return S_OK;
}

STDMETHODIMP Pin::SetFormat(AM_MEDIA_TYPE* t) {
    Lock l(f_->cs_);
    if (f_->state_ != State_Stopped) return VFW_E_NOT_STOPPED;
    if (!t) { chosen_ = false; return S_OK; }
    Format f;
    if (!parseType(t, f)) return VFW_E_INVALIDMEDIATYPE;
    Format old = cur_;
    bool had = chosen_;
    cur_ = f;
    chosen_ = true;
    if (peer_ && f_->graph_) {
        AM_MEDIA_TYPE m;
        HRESULT hr = makeType(m, f);
        if (SUCCEEDED(hr)) {
            hr = peer_->QueryAccept(&m) == S_OK ? f_->graph_->Reconnect(this) : VFW_E_INVALIDMEDIATYPE;
            freeType(m);
        }
        if (FAILED(hr)) { cur_ = old; chosen_ = had; return hr; }
    }
    return S_OK;
}

STDMETHODIMP Pin::GetStreamCaps(int i, AM_MEDIA_TYPE** t, BYTE* caps) {
    if (!t || !caps) return E_POINTER;
    if (i < 0) return E_INVALIDARG;
    if (i >= NTYPES) return S_FALSE;
    Format f = formatAt(i);
    *t = newType(f);
    if (!*t) return E_OUTOFMEMORY;
    VIDEO_STREAM_CONFIG_CAPS* c = (VIDEO_STREAM_CONFIG_CAPS*)caps;
    ZeroMemory(c, sizeof *c);
    c->guid = FORMAT_VideoInfo;
    SIZE s = {f.w, f.h};
    c->InputSize = c->MinCroppingSize = c->MaxCroppingSize = c->MinOutputSize = c->MaxOutputSize = s;
    c->CropGranularityX = c->CropGranularityY = c->CropAlignX = c->CropAlignY = 2;
    c->MinFrameInterval = 10000000 / f.fps;
    c->MaxFrameInterval = 10000000 / 5;
    c->MinBitsPerSecond = imageSize(f) * 8 * 5;
    c->MaxBitsPerSecond = (LONG)min((int64_t)imageSize(f) * 8 * f.fps, (int64_t)0x7fffffff);
    return S_OK;
}

HRESULT Pin::activate() {
    if (!peer_ || !alloc_) return S_OK;
    if (thread_) return S_OK;
    HRESULT hr = alloc_->Commit();
    if (FAILED(hr)) return hr;
    ResetEvent(quit_);
    thread_ = CreateThread(nullptr, 0, entry, this, 0, nullptr);
    return thread_ ? S_OK : E_OUTOFMEMORY;
}

void Pin::deactivate() {
    if (!thread_) return;
    SetEvent(quit_);
    alloc_->Decommit();     // solta GetBuffer(), se estiver esperando
    WaitForSingleObject(thread_, INFINITE);
    CloseHandle(thread_);
    thread_ = nullptr;
}

void Pin::loop() {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    FrameSource src;
    std::vector<BYTE> tmp;
    Format f = cur_;
    int stride = f.w;
    LARGE_INTEGER freq, now;
    QueryPerformanceFrequency(&freq);
    double period = 1000.0 / f.fps, next = 0;
    LONG seen = 0;
    REFERENCE_TIME prevEnd = 0, fake = 0;
    bool first = true;
    HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, 0x2 /* alta resolução, Win10 1803+ */, TIMER_ALL_ACCESS);
    if (!timer) timer = CreateWaitableTimerW(nullptr, FALSE, nullptr);

    while (WaitForSingleObject(quit_, 0) == WAIT_TIMEOUT) {
        LARGE_INTEGER due;
        due.QuadPart = -10000;      // 1 ms
        SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE);
        WaitForSingleObject(timer, 10);
        if (f_->state_ != State_Running) { first = true; prevEnd = 0; continue; }

        QueryPerformanceCounter(&now);
        double t = now.QuadPart * 1000.0 / freq.QuadPart;
        LONG s = src.seq();
        // Entrega assim que há quadro novo, respeitando o fps; repete o último se nada chegar.
        bool fresh = s != seen && t >= next - period * 0.25;
        if (!fresh && t < next + period * 0.5) continue;
        next = max(next + period, t - period * 0.5);
        seen = s;

        IMediaSample* m = nullptr;
        if (FAILED(alloc_->GetBuffer(&m, nullptr, nullptr, 0))) continue;
        AM_MEDIA_TYPE* nt = nullptr;
        if (m->GetMediaType(&nt) == S_OK && nt) {
            // O renderizador pode pedir linhas mais largas que a imagem.
            Format nf;
            if (parseType(nt, nf) && nf.nv12 == f.nv12 && nf.w >= f.w && nf.h == f.h) stride = nf.w;
            freeType(*nt);
            CoTaskMemFree(nt);
        }
        BYTE* p = nullptr;
        m->GetPointer(&p);
        long need = f.nv12 ? stride * f.h * 3 / 2 : stride * 2 * f.h;
        if (p && m->GetSize() >= need) {
            if (f.nv12) src.fill(p, stride, f.w, f.h);
            else {
                tmp.resize((size_t)f.w * f.h * 3 / 2);
                src.fill(tmp.data(), f.w, f.w, f.h);
                for (int y = 0; y < f.h; y++) {
                    const BYTE* a = &tmp[(size_t)y * f.w];
                    const BYTE* c = &tmp[(size_t)f.w * f.h + (size_t)(y / 2) * f.w];
                    BYTE* o = p + (size_t)y * stride * 2;
                    for (int x = 0; x < f.w; x += 2, o += 4) { o[0] = a[x]; o[1] = c[x]; o[2] = a[x + 1]; o[3] = c[x + 1]; }
                }
            }
            m->SetActualDataLength(need);
            REFERENCE_TIME a = f_->streamTime(), len = 10000000 / f.fps;
            if (a < 0) { a = fake; fake += len; }
            if (a < prevEnd && prevEnd - a < len) a = prevEnd;
            REFERENCE_TIME b = a + len;
            prevEnd = a + 1;
            m->SetTime(&a, &b);
            m->SetSyncPoint(TRUE);
            m->SetDiscontinuity(first);
            first = false;
            input_->Receive(m);
        }
        m->Release();
    }
    CloseHandle(timer);
    CoUninitialize();
}

// ---- COM e registro ----

class Factory : public IClassFactory {
public:
    STDMETHODIMP QueryInterface(REFIID r, void** p) {
        if (!p) return E_POINTER;
        if (r == IID_IUnknown || r == IID_IClassFactory) { *p = this; return S_OK; }
        *p = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return 2; }
    STDMETHODIMP_(ULONG) Release() { return 1; }
    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID r, void** p) {
        if (!p) return E_POINTER;
        *p = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        Filter* f = new (std::nothrow) Filter();
        if (!f) return E_OUTOFMEMORY;
        HRESULT hr = f->QueryInterface(r, p);
        f->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL b) { if (b) InterlockedIncrement(&g_refs); else InterlockedDecrement(&g_refs); return S_OK; }
};
static Factory g_factory;

STDAPI DllGetClassObject(REFCLSID c, REFIID r, void** p) {
    return c == CLSID_OMC ? g_factory.QueryInterface(r, p) : CLASS_E_CLASSNOTAVAILABLE;
}
STDAPI DllCanUnloadNow() { return g_refs ? S_FALSE : S_OK; }

static bool elevated() {
    HANDLE t;
    TOKEN_ELEVATION e = {};
    DWORD n;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &t)) return false;
    GetTokenInformation(t, TokenElevation, &e, sizeof e, &n);
    CloseHandle(t);
    return e.TokenIsElevated != 0;
}

static LONG put(HKEY root, const wchar_t* path, const wchar_t* name, DWORD type, const void* data, DWORD len) {
    HKEY k;
    LONG r = RegCreateKeyExW(root, path, 0, nullptr, 0, KEY_WRITE, nullptr, &k, nullptr);
    if (r) return r;
    r = RegSetValueExW(k, name, 0, type, (const BYTE*)data, len);
    RegCloseKey(k);
    return r;
}
static LONG putStr(HKEY root, const wchar_t* path, const wchar_t* name, const wchar_t* v) {
    return put(root, path, name, REG_SZ, v, (DWORD)(wcslen(v) + 1) * 2);
}

static void paths(wchar_t* cls, wchar_t* inst, wchar_t* id) {
    wchar_t cat[64];
    StringFromGUID2(CLSID_OMC, id, 64);
    StringFromGUID2(CLSID_VideoInputDeviceCategory, cat, 64);
    swprintf_s(cls, 300, L"Software\\Classes\\CLSID\\%s", id);
    swprintf_s(inst, 300, L"Software\\Classes\\CLSID\\%s\\Instance\\%s", cat, id);
}

// Como administrador registra para todos; sem isso, só para o usuário atual.
STDAPI DllRegisterServer() {
    HKEY root = elevated() ? HKEY_LOCAL_MACHINE : HKEY_CURRENT_USER;
    wchar_t dll[MAX_PATH], cls[300], inst[300], id[64], sub[340];
    GetModuleFileNameW(g_module, dll, MAX_PATH);
    paths(cls, inst, id);
    swprintf_s(sub, L"%s\\InprocServer32", cls);
    LONG r = putStr(root, cls, nullptr, NAME);
    if (!r) r = putStr(root, sub, nullptr, dll);
    if (!r) r = putStr(root, sub, L"ThreadingModel", L"Both");
    if (!r) r = putStr(root, inst, L"FriendlyName", NAME);
    if (!r) r = putStr(root, inst, L"CLSID", id);
    if (r) return HRESULT_FROM_WIN32(r);

    // FilterData no formato que o próprio Windows gera.
    CoInitialize(nullptr);
    IAMFilterData* fd = nullptr;
    if (SUCCEEDED(CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER, __uuidof(IAMFilterData), (void**)&fd))) {
        REGPINTYPES types[] = {{&MEDIATYPE_Video, &SUB_NV12}, {&MEDIATYPE_Video, &MEDIASUBTYPE_YUY2}};
        REGFILTERPINS2 pin = {REG_PINFLAG_B_OUTPUT, 1, 2, types, 0, nullptr, &PIN_CATEGORY_CAPTURE};
        REGFILTER2 rf = {};
        rf.dwVersion = 2;
        rf.dwMerit = MERIT_DO_NOT_USE;
        rf.cPins2 = 1;
        rf.rgPins2 = &pin;
        BYTE* data = nullptr;
        ULONG n = 0;
        if (SUCCEEDED(fd->CreateFilterData(&rf, &data, &n))) {
            put(root, inst, L"FilterData", REG_BINARY, data, n);
            CoTaskMemFree(data);
        }
        fd->Release();
    }
    CoUninitialize();
    return S_OK;
}

STDAPI DllUnregisterServer() {
    wchar_t cls[300], inst[300], id[64];
    paths(cls, inst, id);
    HKEY roots[] = {HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE};
    for (int i = 0; i < (elevated() ? 2 : 1); i++) {
        RegDeleteTreeW(roots[i], inst);
        RegDeleteTreeW(roots[i], cls);
    }
    return S_OK;
}

BOOL APIENTRY DllMain(HMODULE m, DWORD why, LPVOID) {
    if (why == DLL_PROCESS_ATTACH) {
        g_module = m;
        DisableThreadLibraryCalls(m);
    }
    return TRUE;
}
