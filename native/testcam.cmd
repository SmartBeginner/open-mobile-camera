@echo off
call "D:\vs\VC\Auxiliary\Build\vcvarsall.bat" x86 >nul 2>&1
cd /d "%~dp0"
cl /nologo /O2 testcam.cpp /Foout\testcam.obj /Fe:out\testcam32.exe
