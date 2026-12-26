// Teste: abre a webcam OMC pelo DirectShow neste processo (serve para checar 32 bits).
#include <dshow.h>
#include <stdio.h>
#pragma comment(lib, "strmiids") 
#pragma comment(lib, "ole32")
#pragma comment(lib, "oleaut32")
int main() {
    CoInitialize(nullptr);
    ICreateDevEnum* de; IEnumMoniker* em = nullptr; IMoniker* m; int rc = 1;
    CoCreateInstance(CLSID_SystemDeviceEnum, nullptr, CLSCTX_INPROC_SERVER, IID_ICreateDevEnum, (void**)&de);
    de->CreateClassEnumerator(CLSID_VideoInputDeviceCategory, &em, 0);
    while (em && em->Next(1, &m, nullptr) == S_OK) {
        IPropertyBag* b; VARIANT v; VariantInit(&v);
        m->BindToStorage(0, 0, IID_IPropertyBag, (void**)&b); b->Read(L"FriendlyName", &v, 0);
        if (wcscmp(v.bstrVal, L"OMC")) continue;
        IBaseFilter *f, *nul; IGraphBuilder* g; ICaptureGraphBuilder2* c; IMediaControl* mc; IMediaEvent* ev;
        HRESULT h = m->BindToObject(0, 0, IID_IBaseFilter, (void**)&f);
        printf("bits=%d bind=%08lx ", (int)sizeof(void*) * 8, h); if (FAILED(h)) break;
        CoCreateInstance(CLSID_FilterGraph, 0, CLSCTX_INPROC_SERVER, IID_IGraphBuilder, (void**)&g);
        CoCreateInstance(CLSID_CaptureGraphBuilder2, 0, CLSCTX_INPROC_SERVER, IID_ICaptureGraphBuilder2, (void**)&c);
        CLSID n; CLSIDFromString(L"{C1F400A4-3F08-11D3-9F0B-006008039E37}", &n); // Null Renderer
        h = CoCreateInstance(n, 0, CLSCTX_INPROC_SERVER, IID_IBaseFilter, (void**)&nul); printf("null=%08lx ", h); if (FAILED(h)) break;
        c->SetFiltergraph(g); g->AddFilter(f, L"cam"); g->AddFilter(nul, L"null");
        h = c->RenderStream(&PIN_CATEGORY_CAPTURE, &MEDIATYPE_Video, f, 0, nul); printf("render=%08lx ", h);
        g->QueryInterface(IID_IMediaControl, (void**)&mc);
        for (int i = 0; i < 3 && SUCCEEDED(h); i++) { h = mc->Run(); Sleep(300); mc->Pause(); Sleep(50); mc->Stop(); }
        printf("run=%08lx\n", h); mc->Release(); c->Release(); g->Release(); nul->Release(); printf("refs=%lu\n", f->Release()); rc = FAILED(h); break;
    }
    return rc;
}
