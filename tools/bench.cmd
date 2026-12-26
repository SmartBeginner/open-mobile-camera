@echo off
rem Compila e roda a medicao: tools\bench.cmd video.h264
setlocal
for /f "usebackq delims=" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -products * -find VC\Auxiliary\Build\vcvarsall.bat`) do set "VCV=%%i"
call "%VCV%" x64 >nul 2>&1
cd /d "%~dp0"
if not exist ..\native\out\bench mkdir ..\native\out\bench
cl /nologo /O2 /MT /EHsc /utf-8 /DUNICODE /D_UNICODE /DOMC_TEST bench.cpp /Fo..\native\out\bench\ /Fe:..\native\out\bench\bench.exe /link mfplat.lib mfreadwrite.lib mfuuid.lib mf.lib wmcodecdspuuid.lib ole32.lib ws2_32.lib iphlpapi.lib d3d11.lib dxguid.lib dxgi.lib || exit /b 1
..\native\out\bench\bench.exe %1 %2
