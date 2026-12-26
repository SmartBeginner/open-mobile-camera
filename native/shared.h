// Memória compartilhada entre o app OMC (escreve) e a webcam virtual (lê).
#pragma once
#include <windows.h>
#include <stdint.h>

#ifdef OMC_TEST   // cópia de teste, isolada do OMC em uso
static const wchar_t* const CC_MAP_NAME = L"Local\\OMCFrames_test";
#else
static const wchar_t* const CC_MAP_NAME = L"Local\\OMCFrames_v1";
#endif
static const uint32_t CC_MAGIC = 0x314D4343;
static const uint32_t CC_MAX_W = 3840, CC_MAX_H = 3840;          // retrato e paisagem 4K
static const uint32_t CC_SLOT = 3840u * 2160u * 3u / 2u;         // NV12
static const uint32_t CC_SLOTS = 3, CC_DATA = 4096;
static const uint32_t CC_MAP_SIZE = CC_DATA + CC_SLOT * CC_SLOTS;

struct CcHeader {
    uint32_t magic;
    volatile LONG latest;       // último quadro completo; -1 = nenhum
    volatile LONG seq;          // aumenta a cada quadro
    volatile LONG tick;         // GetTickCount() da última escrita
    uint32_t w[CC_SLOTS], h[CC_SLOTS];
};
