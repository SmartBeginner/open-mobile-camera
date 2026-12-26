using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace OMC;

/// <summary>Toca o microfone do celular em uma saída do Windows (por exemplo, um cabo virtual).</summary>
internal sealed class AudioOut : IDisposable
{
    private readonly Lock _lock = new();
    private WasapiOut? _out;
    private BufferedWaveProvider? _buf;

    public static List<(string Id, string Name)> Outputs()
    {
        var list = new List<(string, string)>();
        using var en = new MMDeviceEnumerator();
        foreach (MMDevice d in en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
        {
            list.Add((d.ID, d.FriendlyName));
            d.Dispose();
        }
        return list;
    }

    public void Select(string id)
    {
        lock (_lock)
        {
            _out?.Dispose();
            _out = null;
            _buf = null;
            if (id.Length == 0) return;
            using var en = new MMDeviceEnumerator();
            _buf = new BufferedWaveProvider(new WaveFormat(48000, 16, 1)) { DiscardOnBufferOverflow = true, BufferDuration = TimeSpan.FromSeconds(1) };
            _out = new WasapiOut(en.GetDevice(id), AudioClientShareMode.Shared, true, 40);
            _out.Init(_buf);
            _out.Play();
        }
    }

    public void Push(byte[] pcm)
    {
        lock (_lock)
        {
            if (_buf == null) return;
            // Relógios diferentes acumulam atraso; acima de 200 ms recomeça.
            if (_buf.BufferedDuration.TotalMilliseconds > 200) _buf.ClearBuffer();
            _buf.AddSamples(pcm, 0, pcm.Length);
        }
    }

    public void Dispose() => Select("");
}
