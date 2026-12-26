using System.Buffers.Binary;
using System.Diagnostics;
using System.IO;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace OMC;

internal enum LinkState { Idle, Connecting, WaitingApproval, Streaming }
internal enum OutputMode { Live, Paused, Frozen }

/// <summary>Conexão com o celular: recebe vídeo/áudio, decodifica e alimenta a webcam virtual.</summary>
internal sealed class PhoneClient(string id) : IDisposable
{
    private const int Json = 1, VideoConfig = 2, Video = 3, Audio = 4, Image = 7;

    public event Action<LinkState, string>? StateChanged;
    public event Action<JsonElement>? Message;
    public event Action? Frame;
    public event Action<byte[]>? AudioData;
    public event Action<string>? RecordingEnded;

    public LinkState State { get; private set; }
    public volatile OutputMode Output;
    public double DecodeMs { get; private set; }
    public int DecodedFrames;
    public long ReceivedBytes;
    public long LastFrameTick;
    /// <summary>Se a placa de vídeo pode ser usada; vale a partir da próxima conexão ou troca de formato.</summary>
    public bool UseGpu = true;
    public bool OnGpu { get { lock (_decLock) return _dec != 0 && Native.cc_dec_gpu(_dec) != 0; } }

    private readonly Lock _decLock = new(), _recLock = new(), _sendLock = new();
    private CancellationTokenSource? _cts;
    private volatile TcpClient? _tcp;
    private IntPtr _dec, _rec;
    private bool _hevc, _recWanted, _recAudio;
    private byte[] _csd = [];
    private bool _needKey = true;           // decodificador novo ou com erro: só recomeça em um quadro-chave
    private string _recPath = "";
    private long _recStart, _recPtsBase;

    private void Set(LinkState s, string text)
    {
        State = s;
        StateChanged?.Invoke(s, text);
    }

    public void Connect(Device d)
    {
        Disconnect();
        var cts = _cts = new CancellationTokenSource();
        _ = Task.Run(() => Loop(d, cts.Token));
    }

    public void Disconnect()
    {
        _cts?.Cancel();
        _cts = null;
        _tcp?.Close();
        StopRecording();
        if (State != LinkState.Idle) Set(LinkState.Idle, "Desconectado");
    }

    private async Task Loop(Device d, CancellationToken ct)
    {
        int tunnel = 0;
        bool launch = true;
        while (!ct.IsCancellationRequested)
        {
            string why;
            Set(LinkState.Connecting, $"Conectando a {d.Name}…");
            try
            {
                string host = d.Host ?? "127.0.0.1";
                int port = d.Port;
                if (d.Serial != null)
                {
                    if (tunnel != 0) await Adb.RemoveTunnel(d.Serial, tunnel);
                    port = tunnel = await Adb.Tunnel(d.Serial, launch);
                    launch = false;
                    await Task.Delay(700, ct); // tempo para o app abrir a porta
                }
                using var tcp = new TcpClient { NoDelay = true, ReceiveBufferSize = 256 * 1024, ReceiveTimeout = 8000 };
                using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct))
                {
                    timeout.CancelAfter(5000);
                    await tcp.ConnectAsync(host, port, timeout.Token);
                }
                _tcp = tcp;
                using var reg = ct.Register(tcp.Close);
                Send(new { t = "hello", id, name = Environment.MachineName });
                // Leitura em thread própria: a decodificação é síncrona e freia a rede se atrasar.
                why = await Task.Factory.StartNew(() => Read(tcp.GetStream(), d), CancellationToken.None,
                    TaskCreationOptions.LongRunning, TaskScheduler.Default);
                if (d.Serial != null && State == LinkState.Connecting) why = "aceite as permissões do OMC no celular";
                if (why == "denied")
                {
                    if (!ct.IsCancellationRequested) Set(LinkState.Idle, "O celular recusou a conexão.");
                    break;
                }
            }
            catch (OperationCanceledException)
            {
                why = d.Serial != null ? "sem resposta do app" : "sem resposta; confira se os dois estão na mesma rede";
            }
            catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException)
            {
                why = e.Message;
            }
            _tcp = null;
            StopRecording();
            if (ct.IsCancellationRequested) break;
            Set(LinkState.Connecting, "Tentando de novo: " + why);
            try { await Task.Delay(2000, ct); } catch (OperationCanceledException) { }
        }
        if (tunnel != 0 && d.Serial != null) await Adb.RemoveTunnel(d.Serial, tunnel);
    }

    private unsafe string Read(NetworkStream net, Device d)
    {
        using var s = new BufferedStream(net, 128 * 1024);
        byte[] head = new byte[16], buf = new byte[1 << 20];
        using var ping = new Timer(_ => Send(new { t = "ping", ts = Stopwatch.GetTimestamp().ToString() }), null, 1000, 2000);
        try
        {
            while (true)
            {
                s.ReadExactly(head);
                int type = head[0], flags = head[1], len = BinaryPrimitives.ReadInt32BigEndian(head.AsSpan(4));
                long pts = BinaryPrimitives.ReadInt64BigEndian(head.AsSpan(8));
                if (len is < 0 or > 32 << 20) throw new IOException("resposta inválida");
                // Espaço extra na frente do quadro-chave para os cabeçalhos do codec.
                int off = type == Video && (flags & 1) != 0 ? _csd.Length : 0;
                if (buf.Length < len + off) buf = new byte[(len + off) * 3 / 2];
                s.ReadExactly(buf, off, len);
                Interlocked.Add(ref ReceivedBytes, len + 16);
                switch (type)
                {
                    case Json:
                        using (var j = JsonDocument.Parse(buf.AsMemory(0, len)))
                        {
                            JsonElement e = j.RootElement.Clone();
                            string t = e.GetProperty("t").GetString() ?? "";
                            if (t is "denied") return "denied";
                            if (t is "busy") return "o celular já está respondendo a outro pedido";
                            if (t == "pending") Set(LinkState.WaitingApproval, "Toque em \"Permitir\" no celular");
                            else if (t == "welcome") Set(LinkState.Streaming, e.GetProperty("name").GetString() ?? d.Name);
                            else Message?.Invoke(e);
                        }
                        break;
                    case VideoConfig:
                        NewDecoder(buf.AsSpan(0, len).ToArray(), flags == 1);
                        break;
                    case Video:
                        if (off > 0) _csd.CopyTo(buf, 0);
                        OnVideo(buf, len + off, off > 0, pts);
                        break;
                    case Audio:
                        byte[] pcm = buf.AsSpan(0, len).ToArray();
                        AudioData?.Invoke(pcm);
                        lock (_recLock)
                            if (_rec != 0 && _recAudio)
                                fixed (byte* p = pcm) Native.cc_rec_audio(_rec, p, len, Elapsed() - len * 10_000_000L / 96000);
                        break;
                }
            }
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException or JsonException or KeyNotFoundException)
        {
            return e is EndOfStreamException ? "o celular encerrou a conexão" : e.Message;
        }
    }

    /// <summary>Troca entre placa de vídeo e processador sem desconectar.</summary>
    public void RestartDecoder()
    {
        lock (_decLock)
        {
            if (_dec == 0) return;
            Native.cc_dec_free(_dec);
            _dec = Native.cc_dec_create(_hevc ? 1 : 0, UseGpu ? 1 : 0, out _);
            _needKey = true;
        }
        Send(new { t = "key" });
    }

    private void NewDecoder(byte[] csd, bool hevc)
    {
        bool resume = _recWanted;
        StopRecording();
        int hr;
        lock (_decLock)
        {
            if (_dec != 0) Native.cc_dec_free(_dec);
            _csd = csd;
            _hevc = hevc;
            _dec = Native.cc_dec_create(hevc ? 1 : 0, UseGpu ? 1 : 0, out hr);
            _needKey = true;
        }
        if (_dec == 0)
        {
            string text = hevc
                ? "O Windows não tem o decodificador H.265 (\"Extensões de Vídeo HEVC\", na Microsoft Store). Voltando para H.264."
                : $"O decodificador de vídeo do Windows falhou (0x{hr:X8}).";
            Message?.Invoke(JsonSerializer.SerializeToElement(new { t = "msg", text }));
            if (hevc) Set("codec", "h264");
        }
        if (resume) StartRecording(_recAudio); // o formato mudou: continua em outro arquivo
    }

    private unsafe void OnVideo(byte[] data, int len, bool key, long pts)
    {
        if (_dec == 0) return;
        long t0 = Stopwatch.GetTimestamp();
        int n;
        lock (_decLock)
        {
            if (_needKey && !key) return;
            fixed (byte* p = data) n = Native.cc_dec_push(_dec, p, len, pts * 10);
            _needKey = n < 0;
            if (n > 0 && Output == OutputMode.Live) Native.cc_pub_decoded(_dec);
        }
        if (n < 0)
        {
            Send(new { t = "key" });
            return;
        }
        Record(data, len, key, pts * 10);
        if (n == 0) return;
        DecodeMs = DecodeMs * 0.9 + Stopwatch.GetElapsedTime(t0).TotalMilliseconds * 0.1;
        Interlocked.Add(ref DecodedFrames, n);
        LastFrameTick = Environment.TickCount64;
        Frame?.Invoke();
    }

    /// <summary>Tamanho do último quadro decodificado, ou (0, 0).</summary>
    public (int W, int H) Size()
    {
        lock (_decLock)
        {
            if (_dec == 0) return (0, 0);
            Native.cc_dec_size(_dec, out int w, out int h);
            return (w, h);
        }
    }

    public bool CopyBgra(IntPtr dst, int stride, int w, int h, int step)
    {
        lock (_decLock) return _dec != 0 && Native.cc_dec_bgra(_dec, dst, stride, w, h, step) != 0;
    }

    // ---- Gravação ----

    public bool Recording => _recWanted;
    private long Elapsed() => (long)(Stopwatch.GetElapsedTime(_recStart).TotalMilliseconds * 10000);

    public void StartRecording(bool audio)
    {
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyVideos), "OMC");
        Directory.CreateDirectory(dir);
        lock (_recLock)
        {
            _recPath = Path.Combine(dir, $"OMC {DateTime.Now:yyyy-MM-dd HH-mm-ss}.mp4");
            for (int i = 2; File.Exists(_recPath); i++) _recPath = Path.Combine(dir, $"OMC {DateTime.Now:yyyy-MM-dd HH-mm-ss} ({i}).mp4");
            _recAudio = audio;
            _recWanted = true;
        }
        Send(new { t = "key" });
    }

    private unsafe void Record(byte[] data, int len, bool key, long pts)
    {
        if (!_recWanted) return;
        string? error = null;
        lock (_recLock)
        {
            if (!_recWanted) return;
            fixed (byte* p = data)
            {
                if (_rec == 0)
                {
                    var (w, h) = Size();
                    if (!key || w == 0) return;
                    int hr;
                    fixed (byte* c = _csd) _rec = Native.cc_rec_open(_recPath, _hevc ? 1 : 0, w, h, 30, c, _csd.Length, _recAudio ? 1 : 0, out hr);
                    if (_rec == 0)
                    {
                        _recWanted = false;
                        error = $"Não foi possível gravar (0x{hr:X8}).";
                    }
                    _recStart = Stopwatch.GetTimestamp();
                    _recPtsBase = pts;
                }
                // O tempo da câmera é regular; o de chegada oscila com a rede e só serve para corrigir saltos.
                long now = Elapsed();
                if (Math.Abs(pts - _recPtsBase - now) > 20_000_000) _recPtsBase = pts - now;
                if (_rec != 0 && Native.cc_rec_video(_rec, p, len, pts - _recPtsBase, 333333, key ? 1 : 0) < 0)
                    error = "A gravação foi interrompida por um erro de escrita.";
            }
        }
        if (error == null) return;
        StopRecording();
        RecordingEnded?.Invoke(error);
    }

    public void StopRecording()
    {
        string? text = null;
        lock (_recLock)
        {
            if (_rec != 0) text = Native.cc_rec_close(_rec) >= 0 ? "Vídeo salvo em " + _recPath : "A gravação não pôde ser finalizada.";
            _rec = 0;
            _recWanted = false;
        }
        if (text != null) RecordingEnded?.Invoke(text);
    }

    // ---- Envio ----

    public void Set(string key, string value) => Send(new { t = "set", k = key, v = value });
    public void SendImage(byte[] jpeg) => Send(Image, jpeg);
    private void Send(object o) => Send(Json, Encoding.UTF8.GetBytes(JsonSerializer.Serialize(o)));

    private void Send(int type, byte[] data)
    {
        TcpClient? t = _tcp;
        if (t == null) return;
        byte[] m = new byte[16 + data.Length];
        m[0] = (byte)type;
        BinaryPrimitives.WriteInt32BigEndian(m.AsSpan(4), data.Length);
        data.CopyTo(m, 16);
        try
        {
            lock (_sendLock) t.GetStream().Write(m);
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException) { }
    }

    public void Dispose()
    {
        Disconnect();
        lock (_decLock)
        {
            if (_dec != 0) Native.cc_dec_free(_dec);
            _dec = 0;
        }
    }
}
