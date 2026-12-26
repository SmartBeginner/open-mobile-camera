using System.Diagnostics;
using System.IO;
using Microsoft.Win32;

namespace OMC;

/// <summary>Instala a webcam virtual só para o usuário atual, sem pedir administrador.</summary>
internal static class VirtualCam
{
    private const string Clsid = "{6E1B5B1C-3C0E-4C55-9E0B-6C1D0A7CE1CA}";
    private static string Dir => Path.Combine(Config.Dir, "webcam");
    private static readonly (string File, string Sys)[] Parts = [("omc-vcam64.dll", "System32"), ("omc-vcam32.dll", "SysWOW64")];

    public static bool Installed
    {
        get
        {
            using var k = Registry.CurrentUser.OpenSubKey($@"Software\Classes\CLSID\{Clsid}\InprocServer32");
            using var m = Registry.LocalMachine.OpenSubKey($@"Software\Classes\CLSID\{Clsid}\InprocServer32");
            return File.Exists((k ?? m)?.GetValue(null) as string);
        }
    }

    private static int Regsvr(string sys, params string[] args)
    {
        var psi = new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), sys, "regsvr32.exe")) { UseShellExecute = false };
        foreach (string a in args) psi.ArgumentList.Add(a);
        using var p = Process.Start(psi)!;
        return p.WaitForExit(15000) ? p.ExitCode : -1;
    }

    /// <summary>Devolve null se deu certo, ou o motivo da falha.</summary>
    public static string? Install()
    {
        try
        {
            Directory.CreateDirectory(Dir);
            foreach (var (file, sys) in Parts)
            {
                string src = Path.Combine(AppContext.BaseDirectory, file), dst = Path.Combine(Dir, file);
                if (!File.Exists(dst) || !File.ReadAllBytes(src).AsSpan().SequenceEqual(File.ReadAllBytes(dst)))
                    File.Copy(src, dst, true);
                int code = Regsvr(sys, "/s", dst);
                if (code != 0) return $"O registro de {file} falhou (código {code}).";
            }
            return null;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return "Feche os programas que estão usando a câmera OMC e tente de novo. (" + e.Message + ")";
        }
    }

    public static string? Remove()
    {
        foreach (var (file, sys) in Parts)
        {
            string dst = Path.Combine(Dir, file);
            if (File.Exists(dst) && Regsvr(sys, "/s", "/u", dst) != 0) return "Não foi possível remover " + file + ".";
            try { File.Delete(dst); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { } // em uso; o registro já saiu
        }
        return Installed ? "A webcam foi registrada como administrador; remova com o mesmo privilégio." : null;
    }
}
