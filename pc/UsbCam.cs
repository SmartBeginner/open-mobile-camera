using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;

namespace OMC;

/// <summary>
/// Webcam USB: o OMC serve uma webcam padrão em 127.0.0.1 e o driver usbip-win2 a liga a uma porta USB virtual.
/// Aparece em todos os programas, inclusive no app Câmera do Windows.
/// </summary>
internal static class UsbCam
{
    public const string DriverVersion = "0.9.8.1";
    private const string SetupHash = "38CAD6D4432B52D5BB9409D9AD03B72FDFFC4ADA4CD3A48FBECA1A2752A8518A";
    private static readonly SemaphoreSlim Gate = new(1, 1);
    private static int _hubPort;

    private static string Exe =>
#if OMC_TEST
        Environment.GetEnvironmentVariable("OMC_USBIP") ??
#endif
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "USBip", "usbip.exe");

    private static string Setup => Path.Combine(AppContext.BaseDirectory, "driver", $"USBip-{DriverVersion}-x64.exe");

    public static bool DriverInstalled => File.Exists(Exe);
    public static bool On { get; private set; }
    /// <summary>Maior largura oferecida aos programas enquanto ligada.</summary>
    public static int Width { get; private set; }

    /// <summary>Maior formato padrão que cabe na imagem do celular, em pé ou deitado.</summary>
    public static int WidthFor(int w, int h) => new[] { 3840, 2560, 1920, 1280, 960 }.FirstOrDefault(x => x <= Math.Max(w, h), 640);

    /// <summary>Resumo do estado, ou null se estiver desligada.</summary>
    public static string? Status()
    {
        if (!On) return null;
        int s = Native.cc_usb_state(out int w, out int h, out _, out int err);
        if (err != 0) return $"A webcam USB não conseguiu codificar a imagem (0x{err:X8}).";
        return (s & 1) == 0 ? "O Windows desconectou a webcam USB. Desligue e ligue de novo."
            : (s & 2) != 0 ? $"Em uso por um programa em {w}×{h}." : "Conectada. Escolha \"OMC USB\" em qualquer programa.";
    }

    /// <summary>Abre o instalador oficial do driver, que pede administrador. Direto = sem perguntas. Null = terminou.</summary>
    public static async Task<string?> InstallDriver(bool direto = false)
    {
        try
        {
            // Aberto só para leitura até o fim: o arquivo conferido é o mesmo que será executado.
            using var f = new FileStream(Setup, FileMode.Open, FileAccess.Read, FileShare.Read);
            if (Convert.ToHexString(await SHA256.HashDataAsync(f)) != SetupHash) return "O instalador do driver foi alterado e não será aberto.";
            using Process? p = Process.Start(new ProcessStartInfo(Setup) { UseShellExecute = true, Verb = "runas", Arguments = direto ? "/SILENT /SUPPRESSMSGBOXES /NORESTART" : "" });
            if (p == null) return "Não foi possível abrir o instalador do driver.";
            await p.WaitForExitAsync();
            return DriverInstalled ? null : "O driver não foi instalado.";
        }
        catch (Win32Exception e) { return e.NativeErrorCode == 1223 ? "Instalação cancelada." : "Não foi possível abrir o instalador: " + e.Message; }
        catch (IOException) { return "O instalador não está na pasta \"driver\", ao lado do programa."; }
    }

    private static async Task<(int Code, string Text)> Usbip(int port, params string[] args)
    {
        var psi = new ProcessStartInfo(Exe) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true };
        foreach (string a in (string[])["--tcp-port", port.ToString(), .. args]) psi.ArgumentList.Add(a);
        using Process p = Process.Start(psi)!;
        Task<string> o = p.StandardOutput.ReadToEndAsync(), e = p.StandardError.ReadToEndAsync();
        using var cts = new CancellationTokenSource(15000);
        try { await p.WaitForExitAsync(cts.Token).ConfigureAwait(false); }
        catch (OperationCanceledException) { p.Kill(); return (-1, "o driver não respondeu"); }
        return (p.ExitCode, (await o.ConfigureAwait(false) + await e.ConfigureAwait(false)).Trim());
    }

    // Encerra tentativas de reconexão que o driver possa manter para esta webcam.
    private static Task CancelRetries(int port) => Usbip(port, "attach", "-r", "127.0.0.1", "-b", "1-1", "--stop");

    /// <summary>Devolve null se deu certo, ou o motivo da falha.</summary>
    public static async Task<string?> TurnOn(int width)
    {
        await Gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (On) return null;
            if (!DriverInstalled) return "Instale o driver primeiro.";
            Native.cc_usb_limit(width);
            int port = Native.cc_usb_start();
            if (port == 0) return "Não foi possível iniciar a webcam USB.";
            await CancelRetries(port).ConfigureAwait(false);
            if ((Native.cc_usb_state(out _, out _, out _, out _) & 1) == 0)     // o driver pode ter reconectado sozinho
            {
                var (code, text) = await Usbip(port, "attach", "-r", "127.0.0.1", "-b", "1-1", "--once", "--terse").ConfigureAwait(false);
                if (code != 0)
                {
                    Native.cc_usb_stop();
                    return "O Windows não conectou a webcam USB: " + (text.Length > 0 ? text.Split('\n')[^1].Trim() : "código " + code) + ". Se acabou de instalar o driver, reinicie o PC.";
                }
                _ = int.TryParse(text.Split('\n')[^1].Trim(), out _hubPort);
            }
            Width = width;
            On = true;
            return null;
        }
        catch (Win32Exception e)
        {
            Native.cc_usb_stop();
            return "Não foi possível usar o driver: " + e.Message;
        }
        finally { Gate.Release(); }
    }

    public static async Task TurnOff()
    {
        await Gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!On) return;
            On = false;
            int port = Native.cc_usb_start();                                   // já aberta: só devolve a porta
            if (_hubPort > 0) await Usbip(port, "detach", "-p", _hubPort.ToString()).ConfigureAwait(false);
            _hubPort = 0;
            Native.cc_usb_stop();
            await CancelRetries(port).ConfigureAwait(false);
        }
        catch (Win32Exception) { Native.cc_usb_stop(); }                         // driver removido com a webcam ligada
        finally { Gate.Release(); }
    }
}
