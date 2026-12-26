using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace OMC;

/// <summary>Um celular alcançável. Serial preenchido = USB; senão, endereço IP.</summary>
internal sealed record Device(string Name, string? Serial, string? Host, int Port = 4848, bool Ready = true)
{
    public string Key => Serial != null ? "usb:" + Serial : "ip:" + Host;
    public override string ToString() => Serial != null ? $"USB · {Name}" : $"Wi-Fi · {Name}" + (Name == Host ? "" : $" ({Host})");
}

internal static class Adb
{
    public const string Package = "com.blue3dge.omc";
    private static bool _started;
    public static string? Exe { get; } = Find();

    private static string? Find()
    {
        string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var dirs = new List<string> { Path.Combine(AppContext.BaseDirectory, "adb"), Path.Combine(local, @"Android\Sdk\platform-tools") };
        dirs.AddRange((Environment.GetEnvironmentVariable("PATH") ?? "").Split(';', StringSplitOptions.RemoveEmptyEntries));
        return dirs.Where(Path.IsPathRooted).Select(d => Path.Combine(d.Trim('"'), "adb.exe")).FirstOrDefault(File.Exists);
    }

    public static async Task<(int Code, string Out)> Run(int timeoutMs, params string[] args)
    {
        if (Exe == null) return (-1, "adb não encontrado");
        if (!_started)
        {
            // O servidor herda os canais redirecionados e travaria a leitura; por isso sobe antes, sem redirecionar.
            _started = true;
            using var s = Process.Start(new ProcessStartInfo(Exe, "start-server") { UseShellExecute = false, CreateNoWindow = true });
            if (s != null) await s.WaitForExitAsync();
        }
        var psi = new ProcessStartInfo(Exe)
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
        };
        foreach (string a in args) psi.ArgumentList.Add(a);
        using var p = Process.Start(psi)!;
        using var cts = new CancellationTokenSource(timeoutMs);
        try
        {
            Task<string> o = p.StandardOutput.ReadToEndAsync(cts.Token), e = p.StandardError.ReadToEndAsync(cts.Token);
            await p.WaitForExitAsync(cts.Token);
            return (p.ExitCode, (await o + await e).Trim());
        }
        catch (OperationCanceledException)
        {
            try { p.Kill(); } catch (InvalidOperationException) { }
            return (-1, "o adb demorou demais para responder");
        }
    }

    /// <summary>Pergunta direto ao servidor do adb, sem abrir um processo a cada busca. Null = não respondeu.</summary>
    private static async Task<string?> Ask(string request)
    {
        try
        {
            using var cts = new CancellationTokenSource(1500);
            using var tcp = new TcpClient();
            await tcp.ConnectAsync(IPAddress.Loopback, 5037, cts.Token);
            NetworkStream s = tcp.GetStream();
            await s.WriteAsync(Encoding.ASCII.GetBytes($"{request.Length:x4}{request}"), cts.Token);
            byte[] head = new byte[8];
            await s.ReadExactlyAsync(head, cts.Token);
            if (Encoding.ASCII.GetString(head, 0, 4) != "OKAY") return null;
            byte[] body = new byte[Convert.ToInt32(Encoding.ASCII.GetString(head, 4, 4), 16)];
            await s.ReadExactlyAsync(body, cts.Token);
            return Encoding.UTF8.GetString(body);
        }
        catch (Exception e) when (e is SocketException or IOException or OperationCanceledException or FormatException) { return null; }
    }

    public static async Task<List<Device>> List()
    {
        var list = new List<Device>();
        if (Exe == null) return list;
        string? text = await Ask("host:devices-l");
        if (text == null)                       // servidor parado: o adb o inicia
        {
            (int code, text) = await Run(8000, "devices", "-l");
            if (code != 0) return list;
        }
        foreach (string line in text.Split('\n').Where(l => !l.StartsWith("List of") && !l.StartsWith('*')))
        {
            string[] p = line.Split(' ', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            if (p.Length < 2) continue;
            string model = p.FirstOrDefault(x => x.StartsWith("model:"))?[6..].Replace('_', ' ') ?? p[0];
            if (p[1] == "device") list.Add(new Device(model, p[0], null));
            else if (p[1] == "unauthorized") list.Add(new Device("aceite a depuração USB no celular", p[0], null, Ready: false));
        }
        return list;
    }

    public static async Task<bool> Installed(string serial) =>
        (await Run(8000, "-s", serial, "shell", "pm", "path", Package)).Out.Contains("package:");

    /// <summary>Abre o app no celular (se pedido ou se não estiver rodando) e cria o túnel USB. Devolve a porta local.</summary>
    public static async Task<int> Tunnel(string serial, bool launch)
    {
        if (!await Installed(serial)) throw new IOException("O app OMC não está instalado neste celular. Use \"Instalar no celular\", na aba PC.");
        // Reabrir a cada tentativa derrubaria a janela de permissão que o usuário está lendo.
        if (launch || (await Run(8000, "-s", serial, "shell", "pidof", Package)).Out.Length == 0)
            await Run(8000, "-s", serial, "shell", "am", "start", "-n", Package + "/.MainActivity");
        var (code, text) = await Run(8000, "-s", serial, "forward", "tcp:0", "tcp:4848");
        if (code != 0 || !int.TryParse(text.Split('\n')[0].Trim(), out int port)) throw new IOException("Falha no túnel USB: " + text);
        return port;
    }

    public static Task RemoveTunnel(string serial, int port) => Run(4000, "-s", serial, "forward", "--remove", "tcp:" + port);
}

/// <summary>Procura celulares na rede local por broadcast UDP.</summary>
internal static class Discovery
{
    public static async Task<List<Device>> Scan(int waitMs = 1200)
    {
        var found = new Dictionary<string, Device>();
        using var udp = new UdpClient(new IPEndPoint(IPAddress.Any, 0)) { EnableBroadcast = true };
        udp.Client.IOControl(unchecked((int)0x9800000C), [0, 0, 0, 0], null); // ignora "porta inalcançável"
        byte[] q = Encoding.ASCII.GetBytes("OMC?");
        foreach (IPAddress b in Broadcasts())
        {
            try { await udp.SendAsync(q, q.Length, new IPEndPoint(b, 4849)); }
            catch (SocketException) { }
        }
        using var cts = new CancellationTokenSource(waitMs);
        try
        {
            while (true)
            {
                UdpReceiveResult r = await udp.ReceiveAsync(cts.Token);
                try
                {
                    using var j = JsonDocument.Parse(r.Buffer);
                    if (j.RootElement.GetProperty("app").GetString() != "omc") continue;
                    string ip = r.RemoteEndPoint.Address.ToString();
                    string name = j.RootElement.GetProperty("name").GetString() ?? ip;
                    found[ip] = new Device(name.Length > 40 ? name[..40] : name, null, ip);
                }
                catch (Exception e) when (e is JsonException or KeyNotFoundException or InvalidOperationException) { }
            }
        }
        catch (OperationCanceledException) { }
        catch (SocketException) { }
        return [.. found.Values];
    }

    private static IEnumerable<IPAddress> Broadcasts()
    {
        yield return IPAddress.Broadcast;
        foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (UnicastIPAddressInformation u in ni.GetIPProperties().UnicastAddresses)
            {
                if (u.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                byte[] a = u.Address.GetAddressBytes(), m = u.IPv4Mask.GetAddressBytes();
                yield return new IPAddress([.. a.Zip(m, (x, y) => (byte)(x | ~y))]);
            }
        }
    }
}
