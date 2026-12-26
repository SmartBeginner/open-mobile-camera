# Compila tudo: dist\ (programa pronto) e OMC-Setup.exe + OMC.apk em saida\.
# Requer Android SDK, JDK 17, .NET SDK 10 e as ferramentas C++ do Visual Studio.
# -SoInstalador reaproveita as partes nativa e Android já compiladas.
param([switch]$SoInstalador)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot; $dist = "$root\dist"; $saida = "$root\saida"; $obj = "$root\instalador\obj"
$driver = "$root\third_party\usbip-win2\USBip-0.9.8.1-x64.exe"
if (-not (Test-Path $driver)) { throw "Baixe o driver de https://github.com/vadimgrn/usbip-win2/releases/tag/v.0.9.8.1 para $driver" }
function Test-Exit($what) { if ($LASTEXITCODE -ne 0) { throw "$what falhou ($LASTEXITCODE)" } }
if (-not $SoInstalador) {
    & "$root\native\build.cmd"; Test-Exit 'Parte nativa'
    Push-Location "$root\android"
    try { & .\gradlew.bat assembleRelease -q --no-daemon; Test-Exit 'App Android' } finally { Pop-Location }
}

# Programa do PC, com o .NET junto: não depende de nada instalado.
if (Test-Path $dist) { Remove-Item -Recurse -Force $dist }
dotnet publish "$root\pc\OMC.csproj" -c Release -r win-x64 --self-contained -p:DebugType=none -o $dist -v q -nologo; Test-Exit 'App do PC'
New-Item -ItemType Directory -Force $saida, $obj, "$dist\adb" | Out-Null
Copy-Item "$root\android\app\build\outputs\apk\release\app-release.apk" "$dist\OMC.apk"
Copy-Item "$dist\OMC.apk" $saida -Force
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
foreach ($f in 'adb.exe', 'AdbWinApi.dll', 'AdbWinUsbApi.dll', 'NOTICE.txt') { Copy-Item "$sdk\platform-tools\$f" "$dist\adb" }
Copy-Item "$root\LICENSE.md" "$dist\LICENCA.txt"; Copy-Item "$root\TERCEIROS.md" "$dist\TERCEIROS.txt"

# Instalador: compilado para o .NET Framework do próprio Windows.
$fw = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"
$csc = Get-ChildItem "$env:ProgramFiles\dotnet\sdk\*\Roslyn\bincore\csc.dll" | Sort-Object { [version]($_.FullName -replace '.*\\sdk\\([\d.]+).*', '$1') } | Select-Object -Last 1
$comum = @('-nologo', '-noconfig', '-nostdlib', '-target:winexe', '-platform:x64', '-optimize', '-langversion:latest', "-win32icon:$root\pc\omc.ico", "-win32manifest:$root\instalador\app.manifest",
    "-resource:$root\instalador\Janela.xaml,janela.xaml", "-resource:$root\marca\omc-512.png,logo.png", "-resource:$root\LICENSE.md,licenca.txt") +
    ('mscorlib', 'System', 'System.Core', 'System.Xaml', 'System.Xml', 'System.IO.Compression', 'System.IO.Compression.FileSystem' | ForEach-Object { "-r:$fw\$_.dll" }) +
    ('WindowsBase', 'PresentationCore', 'PresentationFramework' | ForEach-Object { "-r:$fw\WPF\$_.dll" })
dotnet $csc.FullName @comum "-out:$dist\Desinstalar.exe" "$root\instalador\Instalador.cs"; Test-Exit 'Desinstalador'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = "$obj\pacote.zip"; if (Test-Path $zip) { Remove-Item $zip }
[IO.Compression.ZipFile]::CreateFromDirectory($dist, $zip, 'Optimal', $false)
dotnet $csc.FullName @comum "-resource:$zip,pacote.zip" "-out:$saida\OMC-Setup.exe" "$root\instalador\Instalador.cs"; Test-Exit 'Instalador'
Get-ChildItem $saida | ForEach-Object { '{0}  {1:N1} MB' -f $_.Name, ($_.Length / 1MB) }
