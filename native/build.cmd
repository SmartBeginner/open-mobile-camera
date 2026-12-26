@echo off
rem Compila a webcam virtual (x64 e x86) e a biblioteca de video (x64).
setlocal
set VCV=
set "VSW=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
for /f "usebackq delims=" %%i in (`"%VSW%" -products * -find VC\Auxiliary\Build\vcvarsall.bat`) do if not defined VCV set "VCV=%%i"
if not defined VCV (echo Instale as ferramentas de C++ do Visual Studio. & exit /b 1)
cd /d "%~dp0"
if not exist out mkdir out
set FLAGS=/nologo /O2 /MT /EHsc /W4 /wd4100 /utf-8 /DUNICODE /D_UNICODE
set LIBS=ole32.lib oleaut32.lib strmiids.lib uuid.lib advapi32.lib user32.lib
call :one x64 omc-vcam64 || exit /b 1
call :one x86 omc-vcam32 || exit /b 1
setlocal
call "%VCV%" x64 >nul 2>&1
set MLIBS=mfplat.lib mfreadwrite.lib mfuuid.lib mf.lib wmcodecdspuuid.lib ole32.lib ws2_32.lib iphlpapi.lib d3d11.lib dxguid.lib
cl %FLAGS% /LD media.cpp usbcam.cpp /Foout\ /Fe:out\omc-media.dll /link %MLIBS% || exit /b 1
if not exist out\test mkdir out\test
cl %FLAGS% /DOMC_TEST /LD media.cpp usbcam.cpp /Foout\test\ /Fe:out\test\omc-media.dll /link %MLIBS% || exit /b 1
endlocal
exit /b 0

:one
setlocal
call "%VCV%" %1 >nul 2>&1
cl %FLAGS% /LD vcam.cpp /Foout\%2.obj /Fe:out\%2.dll /link /DEF:vcam.def %LIBS%
exit /b %errorlevel%
