using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace OMC;

/// <summary>Preferências do PC, em %LOCALAPPDATA%\OMC\config.json.</summary>
internal sealed class Config
{
    public string Id { get; set; } = "";
    public string LastDevice { get; set; } = "";
    public string ManualAddress { get; set; } = "";
    public string AudioDevice { get; set; } = "";
    public bool AutoConnect { get; set; } = true;
    public bool Topmost { get; set; }
    public bool UsbCam { get; set; }
    /// <summary>Decodificar o vídeo na placa de vídeo, quando ela servir.</summary>
    public bool Gpu { get; set; } = true;
    /// <summary>Modo leve; já vem ligado em processadores com até 4 threads.</summary>
    public bool Light { get; set; } = Environment.ProcessorCount <= 4;
    /// <summary>Celulares que já receberam 720p a 30 fps do modo leve; depois disso vale a escolha do usuário.</summary>
    public List<string> LightDone { get; set; } = [];
    /// <summary>Última largura enviada pelo celular, para a webcam USB já ligar com os formatos certos.</summary>
    public int UsbWidth { get; set; } = 1920;
    public Dictionary<string, Dictionary<string, string>> Profiles { get; set; } = [];

    public static string Dir { get; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
#if OMC_TEST
        "OMC-teste");
#else
        "OMC");
#endif
    private static string File => Path.Combine(Dir, "config.json");

    public static Config Load()
    {
        Config c = new();
        try
        {
            if (System.IO.File.Exists(File)) c = JsonSerializer.Deserialize<Config>(System.IO.File.ReadAllText(File)) ?? c;
        }
        catch (Exception e) when (e is IOException or JsonException or UnauthorizedAccessException) { }
        if (c.Id.Length != 32)
        {
            c.Id = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));
            c.Save();
        }
        return c;
    }

    public void Save()
    {
        try
        {
            Directory.CreateDirectory(Dir);
            string tmp = File + ".tmp";
            System.IO.File.WriteAllText(tmp, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
            System.IO.File.Move(tmp, File, true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
    }
}
