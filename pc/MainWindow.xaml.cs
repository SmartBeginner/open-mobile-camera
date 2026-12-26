using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace OMC;

public partial class MainWindow : Window
{
    private const string PcTab = "PC";

    private readonly Config _cfg = Config.Load();
    private readonly PhoneClient _phone;
    private readonly AudioOut _audio = new();
    private readonly DispatcherTimer _scanTimer = new() { Interval = TimeSpan.FromSeconds(3) };
    private readonly DispatcherTimer _tick = new() { Interval = TimeSpan.FromMilliseconds(500) };
    private readonly DispatcherTimer _flush = new() { Interval = TimeSpan.FromMilliseconds(40) };

    private List<JsonElement> _controls = [];
    private readonly Dictionary<string, string> _values = [];
    private readonly Dictionary<string, Action<string>> _updaters = [];
    private readonly Dictionary<string, FrameworkElement> _rows = [];
    private readonly Dictionary<string, string> _pending = [];
    private string _tab = PcTab;
    private bool _updating, _scanning, _closing;
    private int _framePending;
    private WriteableBitmap? _bmp;
    private byte[]? _standby, _pausedCard;
    private JsonElement? _stats;
    private long _statTime = Environment.TickCount64;
    private Point? _drag;
    private readonly string? _forced;
    private TextBlock? _usbHint;
    private bool _usbBusy;
    private int _usbChange;

    private SolidColorBrush Ink => (SolidColorBrush)Resources["Ink"];
    private SolidColorBrush Muted => (SolidColorBrush)Resources["Muted"];
    private SolidColorBrush Accent => (SolidColorBrush)Resources["Accent"];

    public MainWindow()
    {
        InitializeComponent();
        Topmost = _cfg.Topmost;
        _phone = new PhoneClient(_cfg.Id) { UseGpu = _cfg.Gpu };
        _phone.StateChanged += (s, t) => Dispatcher.BeginInvoke(() => OnState(s, t));
        _phone.Message += m => Dispatcher.BeginInvoke(() => OnMessage(m));
        _phone.Frame += OnFrame;
        _phone.AudioData += _audio.Push;
        _phone.RecordingEnded += t => Dispatcher.BeginInvoke(() =>
        {
            Note(t);
            RecordButton.IsChecked = _phone.Recording;
        });
        if (Native.cc_pub_open() == 0) Note("Não foi possível iniciar a saída da webcam virtual.");
        try { _audio.Select(_cfg.AudioDevice); }
        catch (Exception) { _cfg.AudioDevice = ""; } // o dispositivo salvo não existe mais

        string[] args = Environment.GetCommandLineArgs();
        int i = Array.IndexOf(args, "--connect");
        if (i > 0 && i + 1 < args.Length) _forced = args[i + 1];

        BuildTabs();
        ShowTab(PcTab);
        _flush.Tick += (_, _) => Flush();
        _tick.Tick += (_, _) => Tick();
        _tick.Start();
        _scanTimer.Tick += async (_, _) => await Scan();
        _scanTimer.Start();
        PreviewKeyDown += OnKey;
        Loaded += async (_, _) =>
        {
            if (_forced != null)
            {
                DeviceBox.Text = _forced;
                Connect_Click(this, new RoutedEventArgs());
            }
            if (_cfg.UsbCam && UsbCam.DriverInstalled) await SetUsbCam(true);
            await Scan();
        };
        Closing += (_, _) =>
        {
            _closing = true;
            _tick.Stop();
            _scanTimer.Stop();
            Task.Run(UsbCam.TurnOff).Wait(5000);
            _phone.Dispose();
            _audio.Dispose();
            _cfg.Save();
        };
    }

    private void Note(string t) => NoteText.Text = t;

    // ---- Conexão ----

    private async Task Scan()
    {
        if (_scanning || _closing) return;
        // Com o celular já transmitindo, procurar outros é só para manter a lista: bem menos vezes.
        if (_phone.State == LinkState.Streaming && Environment.TickCount64 - _lastScan < 15000) return;
        _lastScan = Environment.TickCount64;
        _scanning = true;
        try
        {
            Task<List<Device>> usb = Adb.List(), wifi = Discovery.Scan();
            List<Device> found = [.. await usb, .. await wifi];
            if (_closing || DeviceBox.IsDropDownOpen) return;
            var old = DeviceBox.Items.Cast<Device>().ToList();
            if (!old.SequenceEqual(found))
            {
                string text = DeviceBox.Text;
                string? sel = (DeviceBox.SelectedItem as Device)?.Key;
                DeviceBox.Items.Clear();
                foreach (Device d in found) DeviceBox.Items.Add(d);
                DeviceBox.SelectedItem = found.FirstOrDefault(d => d.Key == sel)
                    ?? (text.Length == 0 || sel != null ? found.FirstOrDefault(d => d.Key == _cfg.LastDevice) ?? found.FirstOrDefault() : null);
                if (DeviceBox.SelectedItem == null) DeviceBox.Text = text;
            }
            Device? last = found.FirstOrDefault(d => d.Key == _cfg.LastDevice && d.Ready);
            if (_cfg.AutoConnect && _wantConnected && _phone.State == LinkState.Idle && last != null) Connect(last);
        }
        catch (Exception e) when (e is IOException or System.Net.Sockets.SocketException or InvalidOperationException or System.ComponentModel.Win32Exception)
        {
            Note("Busca de celulares falhou: " + e.Message);
        }
        finally { _scanning = false; }
    }

    private bool _wantConnected = true;

    private void Connect(Device d)
    {
        _wantConnected = true;
        _cfg.LastDevice = d.Key;
        _cfg.Save();
        _phone.Connect(d);
    }

    private void Connect_Click(object s, RoutedEventArgs e)
    {
        if (_phone.State != LinkState.Idle)
        {
            _wantConnected = false;
            _phone.Disconnect();
            return;
        }
        Note("");
        if (DeviceBox.SelectedItem is Device d && d.ToString() == DeviceBox.Text)
        {
            if (d.Ready) Connect(d);
            else Note("Aceite a depuração USB na tela do celular.");
            return;
        }
        string[] p = DeviceBox.Text.Trim().Split(':');
        int port = 4848;
        if (!IPAddress.TryParse(p[0], out _) || p[0].Count(c => c == '.') != 3 || (p.Length > 1 && !int.TryParse(p[1], out port)))
        {
            Note("Escolha um celular da lista ou digite o IP, por exemplo 192.168.0.15.");
            return;
        }
        Connect(new Device(p[0], null, p[0], port));
    }

    private void DeviceBox_KeyDown(object s, KeyEventArgs e)
    {
        if (e.Key == Key.Enter && _phone.State == LinkState.Idle) Connect_Click(s, e);
    }

    private void OnState(LinkState st, string text)
    {
        StateText.Text = st == LinkState.Streaming ? "Conectado: " + text : text;
        StateText.Foreground = st is LinkState.Streaming or LinkState.WaitingApproval ? Accent : Ink;
        ConnectButton.Content = st == LinkState.Idle ? "Conectar" : "Desconectar";
        if (st == LinkState.Streaming) return;
        _stats = null;
        _controls = [];
        _values.Clear();
        Preview.Source = null;
        _bmp = null;
        Help.Visibility = Visibility.Visible;
        BuildTabs();
        if (_tab != PcTab) ShowTab(PcTab);
    }

    private void OnMessage(JsonElement m)
    {
        switch (m.GetProperty("t").GetString())
        {
            case "schema":
                bool first = _controls.Count == 0;
                _controls = [.. m.GetProperty("controls").EnumerateArray()];
                _values.Clear();
                foreach (JsonElement c in _controls) _values[Str(c, "key")] = Str(c, "value");
                BuildTabs();
                string g = first ? Str(_controls[0], "group") : _tab;
                ShowTab(g);
                if (first) ApplyLight();
                break;
            case "val":
                string k = Str(m, "k"), v = Str(m, "v");
                _values[k] = v;
                if (!_pending.ContainsKey(k) && _updaters.TryGetValue(k, out var up))
                {
                    _updating = true;
                    up(v);
                    _updating = false;
                }
                UpdateVisibility();
                break;
            case "stats":
                _stats = m;
                break;
            case "msg":
                Note(Str(m, "text"));
                break;
        }
    }

    private static string Str(JsonElement e, string k) => e.TryGetProperty(k, out JsonElement v) ? v.ToString() : "";
    private static double Num(string s) => double.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out double d) ? d : 0;
    private static string Inv(double d) => Math.Round(d, 3).ToString(CultureInfo.InvariantCulture);

    // ---- Vídeo ----

    private double _previewGap;             // intervalo mínimo entre quadros da prévia, em ms
    private long _lastPreview, _lastScan;

    private void OnFrame()
    {
        if (Stopwatch.GetElapsedTime(_lastPreview).TotalMilliseconds < _previewGap) return;
        if (Interlocked.Exchange(ref _framePending, 1) == 1) return;
        Dispatcher.BeginInvoke(DispatcherPriority.Render, () =>
        {
            _framePending = 0;
            _lastPreview = Stopwatch.GetTimestamp();
            if (WindowState == WindowState.Minimized || _closing || _phone.State != LinkState.Streaming) return;
            var (w, h) = _phone.Size();
            if (w == 0) return;
            // Só os pixels que cabem na tela: desenhar 1080p em uma janela pequena custa até 9 vezes mais.
            var area = (FrameworkElement)Preview.Parent;
            double dpi = VisualTreeHelper.GetDpi(this).DpiScaleX;
            double ratio = Math.Max(w / Math.Max(1, area.ActualWidth * dpi), h / Math.Max(1, area.ActualHeight * dpi));
            int step = Math.Clamp((int)(_cfg.Light ? Math.Ceiling(ratio) : ratio + 0.4), Math.Max(1, (int)Math.Ceiling(Math.Max(w, h) / 1920.0)), 8);
            int pw = w / step, ph = h / step;
            if (_bmp == null || _bmp.PixelWidth != pw || _bmp.PixelHeight != ph)
            {
                _bmp = new WriteableBitmap(pw, ph, 96, 96, PixelFormats.Bgr32, null);
                Preview.Source = _bmp;
                Help.Visibility = Visibility.Collapsed;
            }
            _bmp.Lock();
            if (_phone.CopyBgra(_bmp.BackBuffer, _bmp.BackBufferStride, pw, ph, step)) _bmp.AddDirtyRect(new Int32Rect(0, 0, pw, ph));
            _bmp.Unlock();
        });
    }

    /// <summary>Duas vezes por segundo: mantém a webcam virtual viva e atualiza os números.</summary>
    private void Tick()
    {
        bool live = _phone.State == LinkState.Streaming && Environment.TickCount64 - _phone.LastFrameTick < 2000;
        if (_phone.Output == OutputMode.Frozen) Native.cc_pub_touch();
        else if (_phone.Output == OutputMode.Paused) PublishCard(_pausedCard ??= Card("Vídeo pausado", "Volto já"));
        else if (!live) PublishCard(_standby ??= Card("OMC", "Aguardando o celular"));
        else _card = null;
        _previewGap = IsActive ? _cfg.Light ? 60 : 25 : _cfg.Light ? 150 : 60;

        long now = Environment.TickCount64;
        double dt = (now - _statTime) / 1000.0;
        if (dt < 1) return;
        _statTime = now;
        if (_usbHint != null && !_usbBusy && UsbCam.Status() is { } usb) _usbHint.Text = usb;
        double fps = Interlocked.Exchange(ref _phone.DecodedFrames, 0) / dt;
        WatchLoad(dt);
        double mbps = Interlocked.Exchange(ref _phone.ReceivedBytes, 0) * 8 / dt / 1e6;
        if (_phone.State != LinkState.Streaming)
        {
            StatsText.Text = UsbCam.On ? "Webcam USB ligada: escolha \"OMC USB\" no programa de vídeo." : VirtualCam.Installed ? "Webcam virtual instalada: escolha \"OMC\" no programa de vídeo." : "A webcam virtual ainda não foi instalada. Abra a aba PC.";
            return;
        }
        var (w, h) = _phone.Size();
        if (w > 0 && live) _ = FollowSize(w, h);
        string t = string.Create(CultureInfo.CurrentCulture, $"{w}×{h}   {fps:0} fps   {mbps:0.0} Mbps   decodificação {_phone.DecodeMs:0.0} ms{(_phone.OnGpu ? " (placa de vídeo)" : "")}");
        if (_stats is { } s)
        {
            if (s.TryGetProperty("drops", out var dr) && dr.GetInt32() > 0) t += "   rede lenta: quadros descartados";
            if (s.TryGetProperty("battery", out var b)) t += $"   bateria {b}%";
            if (s.TryGetProperty("temp", out var c)) t += string.Create(CultureInfo.CurrentCulture, $"   {c.GetDouble():0} °C");
        }
        StatsText.Text = t;
    }

    private byte[]? _card;
    private long _cardFrame;

    /// <summary>A tela parada só é convertida uma vez; depois basta renová-la.</summary>
    private unsafe void PublishCard(byte[] px)
    {
        if (_card == px && _cardFrame == _phone.LastFrameTick) { Native.cc_pub_touch(); return; }
        _card = px;
        _cardFrame = _phone.LastFrameTick;
        fixed (byte* p = px) Native.cc_pub_bgra(p, 1280 * 4, 1280, 720);
    }

    private static byte[] Card(string title, string sub)
    {
        var v = new DrawingVisual();
        using (DrawingContext dc = v.RenderOpen())
        {
            dc.DrawRectangle(new SolidColorBrush(Color.FromRgb(0x17, 0x18, 0x1C)), null, new Rect(0, 0, 1280, 720));
            var a = new FormattedText(title, CultureInfo.CurrentCulture, FlowDirection.LeftToRight, new Typeface("Segoe UI Semibold"), 72, new SolidColorBrush(Color.FromRgb(0xF2, 0xEF, 0xE9)), 1);
            var b = new FormattedText(sub, CultureInfo.CurrentCulture, FlowDirection.LeftToRight, new Typeface("Segoe UI"), 34, new SolidColorBrush(Color.FromRgb(0xFF, 0xB4, 0x54)), 1);
            dc.DrawText(a, new Point(640 - a.Width / 2, 290));
            dc.DrawText(b, new Point(640 - b.Width / 2, 400));
        }
        var r = new RenderTargetBitmap(1280, 720, 96, 96, PixelFormats.Pbgra32);
        r.Render(v);
        var px = new byte[1280 * 720 * 4];
        r.CopyPixels(px, 1280 * 4, 0);
        return px;
    }

    private TimeSpan _cpu;
    private int _busy;
    private bool _warned;

    /// <summary>Se o OMC passar uns 10 segundos ocupando boa parte do PC, sugere o modo leve (uma vez).</summary>
    private void WatchLoad(double dt)
    {
        using var p = Process.GetCurrentProcess();
        TimeSpan t = p.TotalProcessorTime;
        double load = (t - _cpu).TotalSeconds / dt / Environment.ProcessorCount;
        _cpu = t;
        if (_warned || _cfg.Light || _phone.State != LinkState.Streaming) return;
        _busy = load > 0.35 || _phone.DecodeMs > 30 ? _busy + 1 : 0;
        if (_busy < 10) return;
        _warned = true;
        Note("O vídeo está pesado para este PC. Ligue o Modo leve, na aba PC.");
    }

    /// <summary>Modo leve: pede 720p a 30 fps ao celular, uma vez por aparelho.</summary>
    private void ApplyLight()
    {
        if (!_cfg.Light || _controls.Count == 0 || _cfg.LightDone.Contains(_cfg.LastDevice)) return;
        bool changed = false;
        if (Find("resolution") is { } res && _values["resolution"].Split('x') is [var rw, _] && Num(rw) > 1280
            && res.GetProperty("options").EnumerateArray().Any(o => o[0].GetString() == "1280x720"))
        {
            SetValue("resolution", "1280x720", true);
            changed = true;
        }
        if (_values.TryGetValue("fps", out string? f) && Num(f) > 30 && Find("fps") is { } fc && fc.GetProperty("options").EnumerateArray().Any(o => o[0].GetString() == "30"))
        {
            SetValue("fps", "30", true);
            changed = true;
        }
        _cfg.LightDone.Add(_cfg.LastDevice);
        _cfg.Save();
        if (changed) Note("Modo leve: vídeo em 720p a 30 fps. Você pode mudar na aba Câmera.");
    }

    private void Preview_Wheel(object s, MouseWheelEventArgs e)
    {
        string k = _values.ContainsKey("zoom") ? "zoom" : "dzoom";
        if (Find(k) is not { } c) return;
        double v = Num(_values[k]) * (e.Delta > 0 ? 1.08 : 1 / 1.08);
        SetValue(k, Inv(Math.Clamp(v, Num(Str(c, "min")), Num(Str(c, "max")))), true);
    }

    private void Preview_Down(object s, MouseButtonEventArgs e)
    {
        _drag = e.GetPosition(Preview);
        Preview.CaptureMouse();
    }

    private void Preview_Move(object s, MouseEventArgs e)
    {
        if (_drag is not { } from || !_values.ContainsKey("panx") || Preview.ActualWidth < 1) return;
        Point p = e.GetPosition(Preview);
        double z = Math.Max(1.05, Num(_values["dzoom"])), k = 200 / (z - 1);
        _drag = p;
        SetValue("panx", Inv(Math.Clamp(Num(_values["panx"]) - (p.X - from.X) / Preview.ActualWidth * k, -100, 100)), true);
        SetValue("pany", Inv(Math.Clamp(Num(_values["pany"]) + (p.Y - from.Y) / Preview.ActualHeight * k, -100, 100)), true);
    }

    private void Preview_Up(object s, MouseButtonEventArgs e)
    {
        _drag = null;
        Preview.ReleaseMouseCapture();
    }

    // ---- Botões ----

    private void OnKey(object s, KeyEventArgs e)
    {
        Key k = e.Key == Key.System ? e.SystemKey : e.Key;
        if (k == Key.F7) PauseButton.IsChecked = PauseButton.IsChecked != true;
        else if (k == Key.F8) FreezeButton.IsChecked = FreezeButton.IsChecked != true;
        else if (k == Key.F9) Photo_Click(s, e);
        else if (k == Key.F10) RecordButton.IsChecked = RecordButton.IsChecked != true;
        else return;
        e.Handled = true;
    }

    // Checked/Unchecked em vez de Click: também disparam por leitores de tela.
    private void Pause_Changed(object s, RoutedEventArgs e)
    {
        if (PauseButton.IsChecked == true) FreezeButton.IsChecked = false;
        ApplyOutput();
    }

    private void Freeze_Changed(object s, RoutedEventArgs e)
    {
        if (FreezeButton.IsChecked == true) PauseButton.IsChecked = false;
        ApplyOutput();
    }

    private void ApplyOutput()
    {
        _phone.Output = PauseButton.IsChecked == true ? OutputMode.Paused : FreezeButton.IsChecked == true ? OutputMode.Frozen : OutputMode.Live;
        Tick();
    }

    private void Photo_Click(object s, RoutedEventArgs e)
    {
        var (w, h) = _phone.Size();
        if (w == 0 || _phone.State != LinkState.Streaming) { Note("Conecte o celular para tirar uma foto."); return; }
        var b = new WriteableBitmap(w, h, 96, 96, PixelFormats.Bgr32, null);
        b.Lock();
        bool ok = _phone.CopyBgra(b.BackBuffer, b.BackBufferStride, w, h, 1);
        b.AddDirtyRect(new Int32Rect(0, 0, w, h));
        b.Unlock();
        if (!ok) return;
        try
        {
            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "OMC");
            Directory.CreateDirectory(dir);
            string path = Path.Combine(dir, $"OMC {DateTime.Now:yyyy-MM-dd HH-mm-ss-fff}.png");
            using FileStream f = File.Create(path);
            var enc = new PngBitmapEncoder();
            enc.Frames.Add(BitmapFrame.Create(b));
            enc.Save(f);
            Note("Foto salva em " + path);
        }
        catch (Exception x) when (x is IOException or UnauthorizedAccessException) { Note("Não foi possível salvar a foto: " + x.Message); }
    }

    private void Record_Changed(object s, RoutedEventArgs e)
    {
        if (RecordButton.IsChecked != true) { _phone.StopRecording(); return; }
        if (_phone.Recording) return;
        if (_phone.State != LinkState.Streaming)
        {
            RecordButton.IsChecked = false;
            Note("Conecte o celular para gravar.");
            return;
        }
        try
        {
            bool mic = _values.GetValueOrDefault("mic") == "1";
            _phone.StartRecording(mic);
            Note(mic ? "Gravando com som" : "Gravando sem som (o microfone do celular está desligado)");
        }
        catch (Exception x) when (x is IOException or UnauthorizedAccessException)
        {
            RecordButton.IsChecked = false;
            Note("Não foi possível gravar: " + x.Message);
        }
    }

    // ---- Painel de ajustes ----

    private JsonElement? Find(string key)
    {
        foreach (JsonElement c in _controls) if (Str(c, "key") == key) return c;
        return null;
    }

    private void SetValue(string key, string v, bool refresh = false)
    {
        if (_updating) return;
        _values[key] = v;
        _pending[key] = v;
        if (refresh && _updaters.TryGetValue(key, out var up))
        {
            _updating = true;
            up(v);
            _updating = false;
        }
        if (!_flush.IsEnabled) _flush.Start();
        UpdateVisibility();
    }

    private void Flush()
    {
        _flush.Stop();
        foreach (var (k, v) in _pending) _phone.Set(k, v);
        _pending.Clear();
    }

    private bool Shown(string key)
    {
        for (int i = 0; i < 4; i++)
        {
            if (Find(key) is not { } c) return false;
            string dep = Str(c, "dep");
            if (dep.Length == 0) return true;
            bool neg = dep.Contains("!=");
            string[] p = dep.Split(neg ? "!=" : "=", 2);
            if (p[1].Split('|').Contains(_values.GetValueOrDefault(p[0], "")) == neg) return false;
            key = p[0];
        }
        return true;
    }

    private void UpdateVisibility()
    {
        foreach (var (k, r) in _rows) r.Visibility = Shown(k) ? Visibility.Visible : Visibility.Collapsed;
    }

    private void BuildTabs()
    {
        Tabs.Children.Clear();
        foreach (string g in _controls.Select(c => Str(c, "group")).Distinct().Append(PcTab))
        {
            var b = new RadioButton { Content = g, GroupName = "tabs", IsChecked = g == _tab, Margin = new Thickness(0, 0, 4, 4), Style = (Style)FindResource(typeof(ToggleButton)), Padding = new Thickness(10, 5, 10, 5) };
            b.Checked += (_, _) => ShowTab(g);
            Tabs.Children.Add(b);
        }
    }

    private void ShowTab(string g)
    {
        if (g != PcTab && _controls.All(c => Str(c, "group") != g)) g = PcTab;
        if (_tab != g) Scroller.ScrollToTop();
        _tab = g;
        foreach (RadioButton b in Tabs.Children) if ((string)b.Content == g && b.IsChecked != true) b.IsChecked = true;
        Rows.Children.Clear();
        _usbHint = null;
        _updaters.Clear();
        _rows.Clear();
        if (g == PcTab) { BuildPc(); return; }
        _updating = true;
        foreach (JsonElement c in _controls.Where(c => Str(c, "group") == g))
        {
            FrameworkElement r = Row(c);
            _rows[Str(c, "key")] = r;
            Rows.Children.Add(r);
        }
        _updating = false;
        UpdateVisibility();
    }

    private TextBlock Label(string t, Brush? b = null) => new() { Text = t, Foreground = b ?? Ink, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };

    private StackPanel Stack(string label, FrameworkElement input)
    {
        var p = new StackPanel { Margin = new Thickness(0, 8, 0, 4) };
        TextBlock l = Label(label);
        l.Margin = new Thickness(0, 0, 0, 5);
        p.Children.Add(l);
        p.Children.Add(input);
        System.Windows.Automation.AutomationProperties.SetName(input, label);
        return p;
    }

    private FrameworkElement Row(JsonElement c)
    {
        string key = Str(c, "key"), label = Str(c, "label"), cur = _values.GetValueOrDefault(key, "");
        switch (Str(c, "type"))
        {
            case "choice":
            {
                var box = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
                foreach (JsonElement o in c.GetProperty("options").EnumerateArray())
                    box.Items.Add(new ComboBoxItem { Content = o[1].GetString(), Tag = o[0].GetString() });
                _updaters[key] = v => box.SelectedItem = box.Items.Cast<ComboBoxItem>().FirstOrDefault(i => (string)i.Tag == v);
                _updaters[key](cur);
                box.SelectionChanged += (_, _) => { if (box.SelectedItem is ComboBoxItem i) SetValue(key, (string)i.Tag); };
                return Stack(label, box);
            }
            case "toggle":
            {
                var box = new CheckBox { Content = Label(label), Margin = new Thickness(0, 8, 0, 4) };
                System.Windows.Automation.AutomationProperties.SetName(box, label);
                _updaters[key] = v => box.IsChecked = v == "1";
                _updaters[key](cur);
                box.Checked += (_, _) => SetValue(key, "1");
                box.Unchecked += (_, _) => SetValue(key, "0");
                return box;
            }
            case "range":
            {
                double min = Num(Str(c, "min")), max = Num(Str(c, "max")), step = Num(Str(c, "step")), def = Num(Str(c, "def"));
                string unit = Str(c, "unit");
                TextBlock val = Label("", Accent);
                var sl = new Slider { Minimum = min, Maximum = max, SmallChange = step, LargeChange = Math.Max(step, (max - min) / 10), IsMoveToPointEnabled = true };
                System.Windows.Automation.AutomationProperties.SetName(sl, label);
                void Show(double v) => val.Text = $"{v.ToString(step < 1 ? "0.0#" : "0", CultureInfo.CurrentCulture)} {unit}".TrimEnd();
                _updaters[key] = v => { if (!sl.IsMouseCaptureWithin) { sl.Value = Num(v); Show(Num(v)); } };
                _updaters[key](cur);
                sl.ValueChanged += (_, e) =>
                {
                    double v = Math.Clamp(min + Math.Round((e.NewValue - min) / step) * step, min, max);
                    Show(v);
                    SetValue(key, Inv(v));
                };
                var head = new DockPanel { Background = Brushes.Transparent, ToolTip = "Clique duas vezes para voltar ao padrão" };
                DockPanel.SetDock(val, Dock.Right);
                head.Children.Add(val);
                head.Children.Add(Label(label));
                head.MouseLeftButtonDown += (_, e) => { if (e.ClickCount == 2) sl.Value = def; };
                var p = new StackPanel { Margin = new Thickness(0, 8, 0, 2) };
                p.Children.Add(head);
                p.Children.Add(sl);
                return p;
            }
            case "text":
            {
                var box = new TextBox { MaxLength = 120 };
                _updaters[key] = v => { if (!box.IsKeyboardFocused) box.Text = v; };
                _updaters[key](cur);
                box.TextChanged += (_, _) => SetValue(key, box.Text);
                return Stack(label, box);
            }
            case "color":
            {
                var p = new WrapPanel();
                var box = new TextBox { Width = 96, MaxLength = 7, Margin = new Thickness(0, 0, 8, 0) };
                _updaters[key] = v => { if (!box.IsKeyboardFocused) box.Text = v; };
                _updaters[key](cur);
                box.TextChanged += (_, _) =>
                {
                    if (box.Text.Length == 7 && box.Text[0] == '#' && box.Text[1..].All(Uri.IsHexDigit)) SetValue(key, box.Text);
                };
                p.Children.Add(box);
                foreach (string hex in new[] { "#00B140", "#0047BB", "#000000", "#FFFFFF", "#5B3A8E", "#C8553D" })
                {
                    var b = new Button { Width = 32, Height = 32, Margin = new Thickness(0, 0, 4, 0), Background = (Brush)new BrushConverter().ConvertFromString(hex)!, ToolTip = hex };
                    System.Windows.Automation.AutomationProperties.SetName(b, hex);
                    b.Click += (_, _) => { box.Text = hex; };
                    p.Children.Add(b);
                }
                return Stack(label, p);
            }
            case "image":
                return ActionButton(label + "…", PickImage);
            default:
                return ActionButton(label, () => _phone.Set(key, "1"));
        }
    }

    private static Button ActionButton(string t, Action a)
    {
        var b = new Button { Content = t, Margin = new Thickness(0, 8, 0, 4), HorizontalAlignment = HorizontalAlignment.Left };
        b.Click += (_, _) => a();
        return b;
    }

    private void PickImage()
    {
        var d = new Microsoft.Win32.OpenFileDialog { Filter = "Imagens|*.jpg;*.jpeg;*.png;*.bmp;*.webp" };
        if (d.ShowDialog(this) != true) return;
        try
        {
            var src = new BitmapImage();
            src.BeginInit();
            src.CacheOption = BitmapCacheOption.OnLoad;
            src.UriSource = new Uri(d.FileName);
            src.EndInit();
            double k = Math.Min(1, 1920.0 / Math.Max(src.PixelWidth, src.PixelHeight));
            var enc = new JpegBitmapEncoder { QualityLevel = 90 };
            enc.Frames.Add(BitmapFrame.Create(new TransformedBitmap(src, new ScaleTransform(k, k))));
            using var ms = new MemoryStream();
            enc.Save(ms);
            _phone.SendImage(ms.ToArray());
            Note("Imagem de fundo enviada");
        }
        catch (Exception e) when (e is IOException or NotSupportedException or FileFormatException or UnauthorizedAccessException)
        {
            Note("Não foi possível abrir essa imagem.");
        }
    }

    // ---- Aba PC ----

    private TextBlock Head(string t) => new() { Text = t, FontSize = 16, FontWeight = FontWeights.SemiBold, Foreground = Ink, Margin = new Thickness(0, 16, 0, 2) };

    private TextBlock Hint(string t) => new() { Text = t, Foreground = Muted, FontSize = 12.5, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 3, 0, 3) };

    private void BuildUsbCam(UIElementCollection r)
    {
        r.Add(Head("Webcam em todos os apps"));
        if (!UsbCam.DriverInstalled)
        {
            r.Add(Hint("Opcional. Faz o Windows enxergar o OMC como uma webcam USB comum, inclusive no app Câmera. Usa o driver aberto usbip-win2, assinado pela Microsoft."));
            r.Add(Hint("Antes de instalar, salve seu trabalho e crie um ponto de restauração: o driver roda no núcleo do Windows, os aparelhos USB podem desconectar por instantes e o PC precisa ser reiniciado no fim."));
            r.Add(ActionButton("Instalar driver…", async () =>
            {
                if (_usbBusy) return;
                _usbBusy = true;
                Note("Siga o instalador do driver");
                string? err = await UsbCam.InstallDriver();
                _usbBusy = false;
                Note(err ?? "Driver instalado. Reinicie o PC e ligue a webcam aqui.");
                if (_tab == PcTab) ShowTab(PcTab);
            }));
            return;
        }
        var on = new CheckBox { Content = "Ligar a webcam \"OMC USB\"", IsChecked = UsbCam.On, IsEnabled = !_usbBusy, Margin = new Thickness(0, 6, 0, 0) };
        on.Checked += async (_, _) => await SetUsbCam(true);
        on.Unchecked += async (_, _) => await SetUsbCam(false);
        r.Add(on);
        r.Add(_usbHint = Hint(_usbBusy ? "Aguarde…" : UsbCam.Status() ?? "Desligada. Liga sozinha ao abrir o OMC, se você deixar marcada."));
        r.Add(Hint("Para remover o driver: Configurações do Windows > Aplicativos > USBip."));
    }

    private async Task SetUsbCam(bool on)
    {
        if (_usbBusy || on == UsbCam.On) return;
        _usbBusy = true;
        if (_tab == PcTab) ShowTab(PcTab);
        string? err = null;
        if (on) err = await Task.Run(() => UsbCam.TurnOn(_cfg.UsbWidth));
        else await Task.Run(UsbCam.TurnOff);
        _usbBusy = false;
        if (_closing) return;
        if (err == null)
        {
            _cfg.UsbCam = on;
            _cfg.Save();
        }
        Note(err ?? (on ? "Webcam USB ligada" : "Webcam USB desligada"));
        if (_tab == PcTab) ShowTab(PcTab);
    }

    /// <summary>
    /// Os formatos de uma webcam USB são fixos enquanto ela está conectada: se a resolução do celular mudar, ela é religada.
    /// Assim nenhum programa pede uma imagem maior que a real, que só gastaria processador.
    /// </summary>
    private async Task FollowSize(int w, int h)
    {
        int width = UsbCam.WidthFor(w, h);
        if (width == (UsbCam.On ? UsbCam.Width : _cfg.UsbWidth)) { _usbChange = 0; return; }
        if (_usbBusy || ++_usbChange < 2) return;          // espera a troca de resolução assentar
        _usbChange = 0;
        _cfg.UsbWidth = width;
        _cfg.Save();
        if (!UsbCam.On) return;
        _usbBusy = true;
        if (_tab == PcTab) ShowTab(PcTab);
        string? err = await Task.Run(async () =>
        {
            await UsbCam.TurnOff();
            return _closing ? null : await UsbCam.TurnOn(width);
        });
        _usbBusy = false;
        if (_closing) return;
        Note(err ?? $"Webcam USB reconectada: agora oferece até {width}×{width * 9 / 16}");
        if (_tab == PcTab) ShowTab(PcTab);
    }

    private void BuildPc()
    {
        UIElementCollection r = Rows.Children;
        bool inst = VirtualCam.Installed;
        r.Add(Head("Webcam virtual"));
        r.Add(Hint(inst ? "Instalada. Escolha \"OMC\" como câmera no Zoom, Meet, Discord, OBS etc. Se o programa já estava aberto, reinicie-o."
            : "Instale para o Windows enxergar o celular como webcam. Não precisa de administrador."));
        r.Add(ActionButton(inst ? "Remover webcam" : "Instalar webcam", () =>
        {
            Note((inst ? VirtualCam.Remove() : VirtualCam.Install()) ?? (inst ? "Webcam removida" : "Webcam instalada"));
            ShowTab(PcTab);
        }));

        BuildUsbCam(r);

        r.Add(Head("Desempenho"));
        var lt = new CheckBox { Content = "Modo leve (para PCs mais antigos)", IsChecked = _cfg.Light, Margin = new Thickness(0, 6, 0, 0) };
        lt.Checked += (_, _) => { _cfg.Light = true; _cfg.LightDone.Clear(); _cfg.Save(); ApplyLight(); };
        lt.Unchecked += (_, _) => { _cfg.Light = false; _cfg.Save(); };
        r.Add(lt);
        r.Add(Hint("Usa 720p a 30 fps e uma prévia mais simples no PC."));
        var gp = new CheckBox { Content = "Usar a placa de vídeo para decodificar", IsChecked = _cfg.Gpu, Margin = new Thickness(0, 6, 0, 0) };
        void SetGpu(bool on) { _phone.UseGpu = _cfg.Gpu = on; _cfg.Save(); Task.Run(_phone.RestartDecoder); }
        gp.Checked += (_, _) => SetGpu(true);
        gp.Unchecked += (_, _) => SetGpu(false);
        r.Add(gp);
        r.Add(Hint("Alivia o processador. Desligue se a imagem aparecer com defeito."));

        r.Add(Head("Som do celular"));
        var au = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
        au.Items.Add(new ComboBoxItem { Content = "Não reproduzir", Tag = "" });
        foreach (var (id, name) in AudioOut.Outputs()) au.Items.Add(new ComboBoxItem { Content = name, Tag = id });
        au.SelectedItem = au.Items.Cast<ComboBoxItem>().FirstOrDefault(i => (string)i.Tag == _cfg.AudioDevice) ?? au.Items[0];
        au.SelectionChanged += (_, _) =>
        {
            string id = (string)((ComboBoxItem)au.SelectedItem).Tag;
            try
            {
                _audio.Select(id);
                _cfg.AudioDevice = id;
                _cfg.Save();
            }
            catch (Exception e) { Note("Não foi possível abrir essa saída de som: " + e.Message); }
        };
        r.Add(Stack("Tocar o microfone do celular em", au));
        r.Add(Hint("Para usá-lo como microfone nas chamadas, instale um cabo de áudio virtual (como o VB-CABLE) e escolha-o aqui. Ligue o microfone na aba Áudio."));

        r.Add(Head("Perfis"));
        var pf = new ComboBox { IsEditable = true, HorizontalAlignment = HorizontalAlignment.Stretch };
        foreach (string n in _cfg.Profiles.Keys.Order()) pf.Items.Add(n);
        r.Add(Stack("Nome do perfil", pf));
        var pb = new WrapPanel();
        void Add(string t, Action a) { Button b = ActionButton(t, a); b.Margin = new Thickness(0, 4, 8, 4); pb.Children.Add(b); }
        Add("Aplicar", () =>
        {
            if (!_cfg.Profiles.TryGetValue(pf.Text.Trim(), out var p)) { Note("Escolha um perfil salvo."); return; }
            if (_controls.Count == 0) { Note("Conecte o celular para aplicar o perfil."); return; }
            foreach (var (k, v) in p.OrderBy(x => x.Key == "camera" ? 0 : 1)) _phone.Set(k, v);
            Note("Perfil aplicado");
        });
        Add("Salvar ajustes atuais", () =>
        {
            string n = pf.Text.Trim();
            if (n.Length == 0) { Note("Digite um nome para o perfil."); return; }
            if (_controls.Count == 0) { Note("Conecte o celular para salvar um perfil."); return; }
            _cfg.Profiles[n] = _controls.Where(c => Str(c, "type") is not ("button" or "image") && Str(c, "key") != "dim")
                .ToDictionary(c => Str(c, "key"), c => _values[Str(c, "key")]);
            _cfg.Save();
            ShowTab(PcTab);
            Note($"Perfil \"{n}\" salvo");
        });
        Add("Excluir", () =>
        {
            if (!_cfg.Profiles.Remove(pf.Text.Trim())) { Note("Escolha um perfil salvo."); return; }
            _cfg.Save();
            ShowTab(PcTab);
            Note("Perfil excluído");
        });
        r.Add(pb);

        r.Add(Head("App do celular"));
        r.Add(Hint("Com o cabo USB ligado e a depuração USB ativa, o PC instala o app para você."));
        r.Add(ActionButton("Instalar no celular", InstallApk));

        r.Add(Head("Janela"));
        var ac = new CheckBox { Content = "Conectar sozinho ao último celular", IsChecked = _cfg.AutoConnect, Margin = new Thickness(0, 6, 0, 0) };
        ac.Checked += (_, _) => { _cfg.AutoConnect = true; _cfg.Save(); };
        ac.Unchecked += (_, _) => { _cfg.AutoConnect = false; _cfg.Save(); };
        r.Add(ac);
        var tm = new CheckBox { Content = "Manter sempre na frente", IsChecked = _cfg.Topmost, Margin = new Thickness(0, 6, 0, 0) };
        tm.Checked += (_, _) => { Topmost = _cfg.Topmost = true; _cfg.Save(); };
        tm.Unchecked += (_, _) => { Topmost = _cfg.Topmost = false; _cfg.Save(); };
        r.Add(tm);

        r.Add(Head("Sobre"));
        r.Add(Hint($"OMC (Open Mobile Camera) {GetType().Assembly.GetName().Version?.ToString(3)}, por BLUE3DGE softwares. Uso pessoal livre, uso comercial com créditos, revenda proibida."));
        r.Add(ActionButton("Página do OMC", () => System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("https://rcadegames.com.br/softwares/") { UseShellExecute = true })));
    }

    private async void InstallApk()
    {
        string apk = Path.Combine(AppContext.BaseDirectory, "OMC.apk");
        if (!File.Exists(apk)) { Note("O arquivo OMC.apk não está ao lado do programa."); return; }
        Note("Procurando celular no USB…");
        try
        {
            List<Device> usb = await Adb.List();
            Device? d = usb.FirstOrDefault(x => x == DeviceBox.SelectedItem as Device) ?? usb.FirstOrDefault();
            if (d == null) { Note("Nenhum celular no USB. Confira o cabo e a depuração USB."); return; }
            if (!d.Ready) { Note("Aceite a depuração USB na tela do celular e tente de novo."); return; }
            Note("Instalando em " + d.Name + "…");
            var (code, text) = await Adb.Run(180000, "-s", d.Serial!, "install", "-r", apk);
            Note(code == 0 ? "App instalado. Agora é só conectar." : "A instalação falhou: " + text.Split('\n')[^1]);
        }
        catch (System.ComponentModel.Win32Exception e) { Note("Não foi possível executar o adb: " + e.Message); }
    }
}
