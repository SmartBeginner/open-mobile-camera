// Instalador e desinstalador do OMC. Usa só o .NET Framework que já vem no Windows 10 e 11.
// Com o recurso "pacote.zip" embutido ele instala; sem o recurso, é o Desinstalar.exe.
// Sem janela: /S (silencioso), /essencial (sem driver), /sematalho, /apagar (na remoção).
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Markup;
using System.Windows.Media.Imaging;
using Microsoft.Win32;

[assembly: AssemblyTitle("Instalador do OMC - Open Mobile Camera")]
[assembly: AssemblyProduct("OMC - Open Mobile Camera")]
[assembly: AssemblyCompany("BLUE3DGE softwares")]
[assembly: AssemblyCopyright("© 2026 BLUE3DGE softwares")]
[assembly: AssemblyVersion("1.1.0.0")]
[assembly: AssemblyInformationalVersion("1.1.0")]
[assembly: System.Runtime.Versioning.TargetFramework(".NETFramework,Version=v4.6.2")]

static class Programa
{
    const string Chave = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\OMC";
    static readonly string Local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
    static readonly string Pasta = Path.Combine(Local, "Programs", "OMC");
    static readonly string Exe = Path.Combine(Pasta, "OMC.exe");
    static readonly string LinkMenu = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "OMC.lnk");
    static readonly string LinkMesa = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "OMC.lnk");
    static readonly string Versao = typeof(Programa).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>().InformationalVersion;
    static bool TemDriver => File.Exists(Path.Combine(Environment.GetEnvironmentVariable("ProgramW6432") ?? "", "USBip", "usbip.exe"));
    static Stream Recurso(string n) => typeof(Programa).Assembly.GetManifestResourceStream(n);

    sealed class Falha : Exception { public Falha(string m) : base(m) { } }

    [STAThread]
    static int Main(string[] args)
    {
        bool instalar = typeof(Programa).Assembly.GetManifestResourceNames().Contains("pacote.zip");
        bool Tem(string a) => args.Contains(a, StringComparer.OrdinalIgnoreCase);
        // O desinstalador roda de uma cópia temporária, para poder apagar a própria pasta.
        if (!instalar && !Tem("/copia"))
        {
            string eu = typeof(Programa).Assembly.Location, tmp = Path.Combine(Path.GetTempPath(), "OMC-remover-" + Guid.NewGuid().ToString("N") + ".exe");
            File.Copy(eu, tmp);
            using (Process p = Process.Start(new ProcessStartInfo(tmp, "/copia " + string.Join(" ", args)) { UseShellExecute = false, WorkingDirectory = Path.GetTempPath() }))
            {
                if (!Tem("/S")) return 0;
                p.WaitForExit();
                try { File.Delete(tmp); } catch (Exception) { }
                return p.ExitCode;
            }
        }
        using (new Mutex(true, @"Local\OMCInstalador", out bool primeiro))
        {
            if (!primeiro) return 2;
            if (!Tem("/S")) { new Application().Run(new Tela(instalar).W); return 0; }
            try
            {
                if (instalar) Instalar(!Tem("/essencial"), !Tem("/sematalho"), (s, n) => { });
                else Remover(Tem("/apagar"), (s, n) => { });
                return 0;
            }
            catch (Exception e) { Registrar(e); return 1; }
        }
    }

    static void Registrar(Exception e)
    {
        try { File.WriteAllText(Path.Combine(Path.GetTempPath(), "OMC-instalador.log"), DateTime.Now + "\r\n" + e); } catch (Exception) { }
    }

    static int Rodar(string exe, string args, int ms)
    {
        using (Process p = Process.Start(new ProcessStartInfo(exe, args) { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = Path.GetTempPath() }))
        {
            if (p.WaitForExit(ms)) return p.ExitCode;
            p.Kill();
            return -1;
        }
    }

    static string Caminho(Process p) { try { return p.MainModule.FileName; } catch (Exception) { return ""; } }
    static bool Nosso(Process p) => Caminho(p).StartsWith(Pasta + "\\", StringComparison.OrdinalIgnoreCase);

    /// <summary>Fecha o OMC como o usuário fecharia (desliga a webcam USB) e o adb da pasta instalada.</summary>
    static void Fechar()
    {
        foreach (Process p in Process.GetProcessesByName("OMC").Where(Nosso))
        {
            p.CloseMainWindow();
            if (!p.WaitForExit(15000)) throw new Falha("O OMC está aberto e não fechou. Feche-o e tente de novo.");
        }
        foreach (Process p in Process.GetProcessesByName("adb").Where(Nosso))
            try { p.Kill(); p.WaitForExit(5000); } catch (Exception) { }
    }

    /// <summary>Um arquivo recém-usado pode ficar preso por instantes (antivírus, processo saindo).</summary>
    static void Insistir(Action a)
    {
        for (int i = 0; ; i++)
            try { a(); return; }
            catch (Exception e) when (i < 12 && (e is IOException || e is UnauthorizedAccessException)) { Thread.Sleep(400); }
    }

    static void Atalho(string lnk)
    {
        Type t = Type.GetTypeFromProgID("WScript.Shell");
        object sh = Activator.CreateInstance(t);
        object l = t.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, sh, new object[] { lnk });
        void Por(string n, string v) => l.GetType().InvokeMember(n, BindingFlags.SetProperty, null, l, new object[] { v });
        Por("TargetPath", Exe); Por("WorkingDirectory", Pasta); Por("Description", "Use o celular como webcam");
        l.GetType().InvokeMember("Save", BindingFlags.InvokeMethod, null, l, null);
        Marshal.ReleaseComObject(l); Marshal.ReleaseComObject(sh);
    }

    /// <summary>Instala e devolve avisos que não impedem o uso. A versão antiga só sai quando a nova já está pronta.</summary>
    public static List<string> Instalar(bool completa, bool mesa, Action<string, int> diz)
    {
        if (!Environment.Is64BitOperatingSystem || Environment.OSVersion.Version.Major < 10) throw new Falha("O OMC precisa do Windows 10 ou 11 de 64 bits.");
        var avisos = new List<string>();
        string nova = Pasta + ".nova", velha = Pasta + ".velha";
        diz("Preparando…", 2);
        if (!Directory.Exists(Pasta) && Directory.Exists(velha)) Directory.Move(velha, Pasta);   // instalação interrompida antes
        foreach (string d in new[] { nova, velha }) if (Directory.Exists(d)) Insistir(() => Directory.Delete(d, true));
        long total = 0;
        try
        {
            using (Stream s = Recurso("pacote.zip"))
            using (var zip = new ZipArchive(s, ZipArchiveMode.Read))
            {
                long tudo = zip.Entries.Sum(e => e.Length);
                if (new DriveInfo(Path.GetPathRoot(Pasta)).AvailableFreeSpace < tudo + (200L << 20)) throw new Falha("Falta espaço em disco: são necessários " + (tudo + (200L << 20) >> 20) + " MB livres.");
                foreach (ZipArchiveEntry e in zip.Entries)
                {
                    if (e.Name == "") continue;
                    string f = Path.GetFullPath(Path.Combine(nova, e.FullName));
                    if (!f.StartsWith(nova + "\\", StringComparison.OrdinalIgnoreCase)) throw new Falha("O instalador está danificado.");
                    Directory.CreateDirectory(Path.GetDirectoryName(f));
                    e.ExtractToFile(f);
                    total += e.Length;
                    diz("Copiando arquivos…", 5 + (int)(65 * total / tudo));
                }
            }
            diz("Fechando a versão antiga…", 72);
            Fechar();
            if (Directory.Exists(Pasta)) Insistir(() => Directory.Move(Pasta, velha));
            try { Insistir(() => Directory.Move(nova, Pasta)); }
            catch (Exception) { if (Directory.Exists(velha)) Directory.Move(velha, Pasta); throw; }
        }
        catch (Exception) { try { if (Directory.Exists(nova)) Directory.Delete(nova, true); } catch (Exception) { } throw; }
        try { if (Directory.Exists(velha)) Insistir(() => Directory.Delete(velha, true)); } catch (Exception) { }   // sobra é apagada na próxima vez

        diz("Criando atalhos…", 78);
        Atalho(LinkMenu);
        if (mesa) Atalho(LinkMesa);
        using (RegistryKey k = Registry.CurrentUser.CreateSubKey(Chave))
        {
            string un = "\"" + Path.Combine(Pasta, "Desinstalar.exe") + "\"";
            k.SetValue("DisplayName", "OMC - Open Mobile Camera"); k.SetValue("DisplayVersion", Versao); k.SetValue("Publisher", "BLUE3DGE softwares");
            k.SetValue("DisplayIcon", Exe); k.SetValue("InstallLocation", Pasta); k.SetValue("UninstallString", un); k.SetValue("QuietUninstallString", un + " /S");
            k.SetValue("URLInfoAbout", "https://rcadegames.com.br/softwares/"); k.SetValue("EstimatedSize", (int)(total >> 10), RegistryValueKind.DWord);
            k.SetValue("NoModify", 1, RegistryValueKind.DWord); k.SetValue("NoRepair", 1, RegistryValueKind.DWord);
        }

        diz("Instalando a webcam OMC…", 82);
        if (Rodar(Exe, "--instalar-webcam", 60000) != 0) avisos.Add("A webcam OMC não foi registrada. Feche os programas de vídeo e clique em Instalar webcam, na aba PC do OMC.");
        if (completa)
        {
            diz(TemDriver ? "Ligando a webcam OMC USB…" : "Instalando o driver da OMC USB. O Windows vai pedir sua autorização…", 88);
            if (Rodar(Exe, "--instalar-driver", 600000) != 0) avisos.Add("O driver da OMC USB não foi instalado. O OMC funciona sem ele; para tentar de novo, use a aba PC.");
        }
        diz("Pronto", 100);
        return avisos;
    }

    public static void Remover(bool apagar, Action<string, int> diz)
    {
        diz("Fechando o OMC…", 10);
        Fechar();
        diz("Removendo a webcam…", 35);
        if (File.Exists(Exe)) Rodar(Exe, "--remover-webcam", 60000);
        diz("Apagando arquivos…", 60);
        foreach (string l in new[] { LinkMenu, LinkMesa }) if (File.Exists(l)) File.Delete(l);
        if (Directory.Exists(Pasta)) Insistir(() => Directory.Delete(Pasta, true));
        string dados = Path.Combine(Local, "OMC");
        if (apagar && Directory.Exists(dados))
            try { Insistir(() => Directory.Delete(dados, true)); } catch (Exception) { }           // a DLL da webcam pode estar em uso por outro programa
        Registry.CurrentUser.DeleteSubKeyTree(Chave, false);
        diz("Pronto", 100);
    }

    /// <summary>Abre pelo Explorer, para o OMC não herdar nada do instalador.</summary>
    static void Abrir() => Process.Start("explorer.exe", "\"" + Exe + "\"");

    sealed class Tela
    {
        public readonly Window W;
        readonly bool _instalar;
        bool _ocupado;
        Action _acao, _sec;
        T N<T>(string n) where T : class => W.FindName(n) as T ?? throw new InvalidOperationException(n);
        void Mostra(string n, bool v) => N<FrameworkElement>(n).Visibility = v ? Visibility.Visible : Visibility.Collapsed;

        public Tela(bool instalar)
        {
            _instalar = instalar;
            using (Stream s = Recurso("janela.xaml")) W = (Window)XamlReader.Load(s);
            var img = new BitmapImage();
            using (Stream s = Recurso("logo.png")) { img.BeginInit(); img.CacheOption = BitmapCacheOption.OnLoad; img.StreamSource = s; img.EndInit(); }
            N<Image>("Logo").Source = img; W.Icon = img;
            N<TextBlock>("Versao").Text = "Versão " + Versao;
            N<Button>("Acao").Click += (_, __) => _acao();
            N<Button>("Secundario").Click += (_, __) => _sec();
            W.Closing += (_, e) => e.Cancel = _ocupado;
            _sec = W.Close;
            if (instalar)
            {
                bool ja = File.Exists(Exe);
                Texto(ja ? "Atualizar o OMC" : "Instalar o OMC", "Use a câmera do celular como webcam, por Wi-Fi ou cabo USB. Tudo o que o programa precisa já está neste arquivo.");
                N<TextBlock>("CompletaTexto").Text = TemDriver
                    ? "Inclui a OMC USB, que aparece até no app Câmera do Windows. O driver já está instalado neste PC."
                    : "Inclui a OMC USB, que aparece até no app Câmera do Windows. Instala um driver aberto (usbip-win2): pede administrador e, no fim, um reinício. Salve seu trabalho antes.";
                N<Hyperlink>("Licenca").Click += (_, __) =>
                {
                    string f = Path.Combine(Path.GetTempPath(), "Licenca-OMC.txt");
                    using (Stream s = Recurso("licenca.txt")) using (FileStream o = File.Create(f)) s.CopyTo(o);
                    Process.Start("notepad.exe", "\"" + f + "\"");
                };
                Botoes(ja ? "Atualizar" : "Instalar", "Cancelar", Comecar);
            }
            else
            {
                Mostra("Escolhas", false); Mostra("Remocao", true); Mostra("AvisoDriver", TemDriver);
                Texto("Remover o OMC", "O programa, os atalhos e a webcam OMC serão removidos deste PC. O app do celular não é afetado.");
                Botoes("Remover", "Cancelar", Comecar);
            }
        }

        void Texto(string t, string s) { N<TextBlock>("Titulo").Text = t; N<TextBlock>("Texto").Text = s; }
        void Botoes(string a, string s, Action acao)
        {
            N<Button>("Acao").Content = a; N<Button>("Secundario").Content = s;
            Mostra("Secundario", s != null); _acao = acao;
        }

        async void Comecar()
        {
            _ocupado = true;
            bool completa = N<RadioButton>("Completa").IsChecked == true, mesa = N<CheckBox>("Atalho").IsChecked == true, apagar = N<CheckBox>("Apagar").IsChecked == true, tinha = TemDriver;
            Mostra("Escolhas", false); Mostra("Remocao", false); Mostra("Andamento", true); Mostra("Botoes", false);
            Texto(_instalar ? "Instalando…" : "Removendo…", "Leva menos de um minuto.");
            void Diz(string s, int n) => W.Dispatcher.BeginInvoke((Action)(() => { N<TextBlock>("Etapa").Text = s; N<ProgressBar>("Barra").Value = n; }));
            try
            {
                List<string> avisos = null;
                await Task.Run(() => { if (_instalar) avisos = Instalar(completa, mesa, Diz); else Remover(apagar, Diz); });
                Mostra("Andamento", false);
                if (!_instalar) { Texto("OMC removido", "Obrigado por usar o OMC."); Botoes("Fechar", null, W.Close); }
                else if (!tinha && TemDriver)
                {
                    Texto("Falta só reiniciar", "Depois de reiniciar o PC, abra o OMC: a webcam OMC USB liga sozinha.\n\nNo celular, instale o app pela aba PC do OMC (com o cabo USB) ou baixe-o em rcadegames.com.br/softwares." + Junta(avisos));
                    Botoes("Reiniciar agora", "Reiniciar depois", () => { Process.Start(new ProcessStartInfo("shutdown.exe", "/r /t 5") { CreateNoWindow = true, UseShellExecute = false }); W.Close(); });
                }
                else
                {
                    Texto("OMC instalado", "Agora instale o app no celular: ligue o cabo USB e use a aba PC do OMC, ou baixe-o em rcadegames.com.br/softwares." + Junta(avisos));
                    Botoes("Abrir o OMC", "Fechar", () => { Abrir(); W.Close(); });
                }
            }
            catch (Exception e)
            {
                Registrar(e);
                Mostra("Andamento", false);
                Texto("Não deu certo", (e is Falha ? e.Message : "Feche o OMC e os programas de vídeo e tente de novo.\n\nDetalhe: " + e.Message));
                Botoes("Tentar de novo", "Fechar", Comecar);
            }
            _ocupado = false;
            Mostra("Botoes", true);
        }

        static string Junta(List<string> a) => a.Count == 0 ? "" : "\n\n" + string.Join("\n\n", a);
    }
}
