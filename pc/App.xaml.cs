using System.Windows;
using System.Windows.Media;

namespace OMC;

public partial class App : System.Windows.Application
{
    private Mutex? _single;

    /// <summary>Chamadas do instalador: fazem uma tarefa sem abrir janela e devolvem 0 se deu certo.</summary>
    private static int? RunTask(string[] args)
    {
        switch (args.FirstOrDefault())
        {
            case "--instalar-webcam":
                return VirtualCam.Install() == null ? 0 : 1;
            case "--remover-webcam":
                return VirtualCam.Remove() == null ? 0 : 1;
            case "--instalar-driver":
                if (!UsbCam.DriverInstalled && Task.Run(() => UsbCam.InstallDriver(true)).Result != null) return 1;
                Config c = Config.Load();
                c.UsbCam = true;                        // liga sozinha quando o programa abrir
                c.Save();
                return 0;
            default: return null;
        }
    }

    protected override void OnStartup(System.Windows.StartupEventArgs e)
    {
        if (RunTask(e.Args) is { } code) Environment.Exit(code);
        // Dois receptores disputariam a mesma webcam virtual.
#if OMC_TEST
        const string name = @"Local\OMCAppTest";
#else
        const string name = @"Local\OMCApp";
#endif
        _single = new Mutex(true, name, out bool first);
        if (!first)
        {
            System.Windows.MessageBox.Show("O OMC já está aberto.", "OMC");
            Shutdown();
            return;
        }
        UseOwnAccent();
        base.OnStartup(e);
    }

    /// <summary>O tema pinta os destaques com a cor escolhida no Windows; aqui eles usam o âmbar do OMC.</summary>
    private void UseOwnAccent()
    {
        Color[] windows = [SystemColors.AccentColor, SystemColors.AccentColorLight1, SystemColors.AccentColorLight2, SystemColors.AccentColorLight3,
            SystemColors.AccentColorDark1, SystemColors.AccentColorDark2, SystemColors.AccentColorDark3];
        void Visit(ResourceDictionary d)
        {
            foreach (ResourceDictionary m in d.MergedDictionaries.ToArray()) Visit(m);
            foreach (object key in d.Keys.Cast<object>().ToArray())
                if (d[key] is SolidColorBrush b && windows.Any(c => c.R == b.Color.R && c.G == b.Color.G && c.B == b.Color.B))
                    Resources[key] = new SolidColorBrush(Color.FromArgb(b.Color.A, 0xFF, 0xB4, 0x54)) { Opacity = b.Opacity };
                else if (d[key] is Color c && windows.Any(w => w.R == c.R && w.G == c.G && w.B == c.B))
                    Resources[key] = Color.FromArgb(c.A, 0xFF, 0xB4, 0x54);
        }
        foreach (ResourceDictionary m in Resources.MergedDictionaries.ToArray()) Visit(m);
    }
}
