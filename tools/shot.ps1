param([string]$Out, [string]$Proc = "OMC")
# Fotografa só a janela do app, mesmo coberta por outras.
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System; using System.Runtime.InteropServices;
public class W { [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr dc, uint f);
[DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out R r);
[DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
public struct R { public int L, T, Rt, B; } }
"@
[void][W]::SetProcessDPIAware()
$h = (Get-Process $Proc | Where-Object MainWindowHandle -ne 0 | Select-Object -First 1).MainWindowHandle
$r = New-Object W+R; [void][W]::GetWindowRect($h, [ref]$r)
$b = New-Object Drawing.Bitmap ($r.Rt - $r.L), ($r.B - $r.T)
$g = [Drawing.Graphics]::FromImage($b); $dc = $g.GetHdc(); [void][W]::PrintWindow($h, $dc, 2); $g.ReleaseHdc($dc)
$b.Save($Out); "$($b.Width)x$($b.Height)"
