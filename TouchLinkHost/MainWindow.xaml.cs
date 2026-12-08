using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using TouchLinkHost.Services;

namespace TouchLinkHost;

public partial class MainWindow : Window
{
    private readonly AdbManager _adb = new();
    private readonly VideoStreamServer _video = new();
    private readonly TouchBridgeServer _touch = new();
    private readonly AudioLoopbackStreamer _audio = new();
    private readonly DiscoveryBeacon _beacon = new();
    private readonly LayoutProfileStore _layoutStore = new();
    private readonly LayoutSyncServer _layoutSync;
    private LayoutEditorWindow? _layoutEditor;

    private bool _isStreaming;
    private string _primaryLanIp = "";
    private NetworkTestResult? _lastTest;

    public MainWindow()
    {
        InitializeComponent();

        _layoutSync = new LayoutSyncServer(_layoutStore);

        _adb.OnLog += Log;
        _video.OnLog += Log;
        _touch.OnLog += Log;
        _audio.OnLog += Log;
        _layoutStore.OnLog += Log;
        _layoutSync.OnLog += Log;

        _video.OnClientChanged += ip =>
        {
            _audio.SetTargetIp(ip);
            Dispatcher.Invoke(() =>
            {
                if (ip != null)
                {
                    StatusText.Text = $"Streaming to {ip}";
                    StatusDot.Fill = (Brush)FindResource("AccentGreen");
                }
                else if (_isStreaming)
                {
                    StatusText.Text = "Live — Waiting for tablet";
                    StatusDot.Fill = (Brush)FindResource("AccentBlue");
                }
                else
                {
                    StatusText.Text = "Standby (Ready for Test)";
                    StatusDot.Fill = (Brush)FindResource("AccentGreen");
                }
            });
        };

        _video.OnStats += (fps, mbps, proto) =>
        {
            Dispatcher.Invoke(() =>
            {
                if (_isStreaming && ControlsOnlyCheck.IsChecked == true)
                {
                    VideoStatsText.Text = "OFF";
                    BitrateStatsText.Text = "0ms Touch";
                    ActiveProtoText.Text = "• Controls Only (ADB)";
                    return;
                }
                VideoStatsText.Text = $"{fps} FPS";
                BitrateStatsText.Text = $"{mbps:F1} Mbps";
                ActiveProtoText.Text = _isStreaming ? $"• {proto}" : "";
            });
        };

        _video.OnNetworkTestCompleted += result =>
        {
            _lastTest = result;
            Dispatcher.Invoke(() => RenderNetworkTestResult(result));
        };

        _touch.OnTouchRate += rate =>
        {
            Dispatcher.Invoke(() => TouchStatsText.Text = $"{rate} ev/s");
        };

        Loaded += async (_, _) =>
        {
            var ips = DiscoveryBeacon.GetLocalLanIps();
            _primaryLanIp = ips.FirstOrDefault() ?? "";
            LanIpText.Text = ips.Count > 0 ? string.Join(" / ", ips) : "No LAN IP";
            RefreshWindows();

            var adbPath = _adb.FindAdb();
            AdbStatusTag.Text = adbPath != null ? "ADB Ready" : "ADB Not Found";
            AdbStatusTag.Foreground = adbPath != null
                ? (Brush)FindResource("AccentGreen")
                : (Brush)FindResource("AccentAmber");
            Log(adbPath != null ? $"Found ADB: {adbPath}" : "ADB not found yet. Open MuMu/LDPlayer or install Android SDK.");

            // Start standby TCP listener + LAN discovery immediately so the tablet can discover this PC
            // and run a Steam-Link-style Network Test even before clicking Start Streaming!
            _video.StartListenerStandby();
            _layoutSync.Start();
            _beacon.Start("Ready (Tap Test or Start Host)", VideoStreamServer.VideoPort, TouchBridgeServer.TouchPort, AudioLoopbackStreamer.AudioPort);

            await RefreshFirewallStatusAsync();
            await ScanDevicesAsync();
        };

        Closed += (_, _) =>
        {
            StopStreaming();
            _layoutSync.Dispose();
            _beacon.Dispose();
            _video.Dispose();
            _adb.Dispose();
            _touch.Dispose();
            _audio.Dispose();
        };
    }

    private void LayoutEditorBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_layoutEditor is { IsVisible: true })
        {
            _layoutEditor.Activate();
            return;
        }

        _layoutEditor = new LayoutEditorWindow(_layoutStore, Log) { Owner = this };
        _layoutEditor.Closed += (_, _) => _layoutEditor = null;
        _layoutEditor.Show();
    }

    private void RenderNetworkTestResult(NetworkTestResult r)
    {
        NetTestSubtitle.Text = $"Tablet {r.TabletIp} • {r.Transport} • {r.TestedAt:HH:mm:ss}";
        NetSpeedText.Text = $"{r.MaxCleanMbps:F1} Mbps";
        NetPingText.Text = $"{r.AvgPingMs:F1} ms";
        NetJitterText.Text = $"{r.JitterMs:F1} ms";
        NetLossText.Text = $"{r.PacketLossPct:F1}%";

        var (label, bgHex, fgHex) = r.Rating switch
        {
            NetworkRating.Excellent => ("EXCELLENT", "#064E3B", "#34D399"),
            NetworkRating.Good => ("GOOD", "#1E3A8A", "#60A5FA"),
            NetworkRating.Fair => ("FAIR", "#78350F", "#FBBF24"),
            _ => ("POOR", "#7F1D1D", "#F87171")
        };

        RatingText.Text = label;
        RatingText.Foreground = new SolidColorBrush((Color)ColorConverter.ConvertFromString(fgHex));
        RatingBadge.Background = new SolidColorBrush((Color)ColorConverter.ConvertFromString(bgHex));

        NetRecConfigText.Text = $"Best Config: {r.RecommendedBitrateMbps} Mbps • {r.RecommendedWidth}px • {r.RecommendedFps} FPS • {r.Transport}";
        NetRecTipText.Text = r.SummaryTip;
        ApplyRecBtn.IsEnabled = true;
    }

    private void ApplyRecBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_lastTest == null) return;

        // Match closest FPS option
        SelectComboByTag(FpsCombo, _lastTest.RecommendedFps.ToString());
        // Keep Bitrate on Auto (or closest unlocked tier) so dynamic tested bitrate applies cleanly
        BitrateCombo.SelectedIndex = 0;
        WidthCombo.SelectedIndex = 0;

        Log($"Applied optimal settings from Network Test ({_lastTest.RecommendedFps} FPS, Auto {_lastTest.RecommendedBitrateMbps} Mbps, {_lastTest.RecommendedWidth}px).");
    }

    private static void SelectComboByTag(ComboBox combo, string tag)
    {
        for (int i = 0; i < combo.Items.Count; i++)
        {
            if (combo.Items[i] is ComboBoxItem item && item.Tag?.ToString() == tag)
            {
                combo.SelectedIndex = i;
                return;
            }
        }
    }

    private async Task RefreshFirewallStatusAsync()
    {
        bool installed = await FirewallHelper.AreRulesInstalledAsync();
        if (installed)
        {
            FirewallDot.Fill = (Brush)FindResource("AccentGreen");
            FirewallBtnText.Text = "Firewall OK";
        }
        else
        {
            FirewallDot.Fill = (Brush)FindResource("AccentAmber");
            FirewallBtnText.Text = "Allow Firewall";
            Log("Windows Firewall rule not detected yet — click 'Allow Firewall' in the top bar for Wi-Fi / Hotspot.");
        }
    }

    private async void FirewallBtn_Click(object sender, RoutedEventArgs e)
    {
        FirewallBtn.IsEnabled = false;
        FirewallBtnText.Text = "Configuring...";
        try
        {
            var (ok, msg) = await FirewallHelper.AllowFirewallElevatedAsync();
            Log(msg);
            await RefreshFirewallStatusAsync();
        }
        finally
        {
            FirewallBtn.IsEnabled = true;
        }
    }

    private void CopyIpBtn_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_primaryLanIp)) return;
        try
        {
            Clipboard.SetText(_primaryLanIp);
            Log($"Copied LAN IP {_primaryLanIp} to clipboard.");
        }
        catch { }
    }

    private void ClearLogBtn_Click(object sender, RoutedEventArgs e)
    {
        LogBox.Clear();
    }

    private void RefreshWindows()
    {
        var targets = WindowEnumerator.GetCaptureTargets();
        WindowCombo.ItemsSource = targets;
        int emuIdx = targets.FindIndex(t => t.DisplayName.StartsWith("[Emulator]"));
        WindowCombo.SelectedIndex = emuIdx >= 0 ? emuIdx : 0;
    }

    private async Task ScanDevicesAsync()
    {
        ScanDevicesBtn.IsEnabled = false;
        try
        {
            Log("Scanning for emulators and ADB devices...");
            var devices = await _adb.ScanAndListDevicesAsync(probeEmulators: true);
            DeviceCombo.ItemsSource = devices;
            if (devices.Count > 0)
            {
                DeviceCombo.SelectedIndex = 0;
                AdbStatusTag.Text = $"{devices.Count} Device(s)";
                AdbStatusTag.Foreground = (Brush)FindResource("AccentGreen");
                Log($"Found {devices.Count} ADB device(s).");
            }
            else
            {
                AdbStatusTag.Text = "No Emulator";
                AdbStatusTag.Foreground = (Brush)FindResource("AccentAmber");
                Log("No ADB devices found. Start your emulator with ADB enabled and click Scan.");
            }
        }
        finally
        {
            ScanDevicesBtn.IsEnabled = true;
        }
    }

    private async void ScanDevicesBtn_Click(object sender, RoutedEventArgs e) => await ScanDevicesAsync();

    private async void ConnectAdbBtn_Click(object sender, RoutedEventArgs e)
    {
        var ep = ManualAdbBox.Text.Trim();
        if (string.IsNullOrEmpty(ep)) return;
        ConnectAdbBtn.IsEnabled = false;
        try
        {
            await _adb.ConnectEndpointAsync(ep);
            await ScanDevicesAsync();
        }
        finally
        {
            ConnectAdbBtn.IsEnabled = true;
        }
    }

    private async void UsbReverseBtn_Click(object sender, RoutedEventArgs e)
    {
        var devices = await _adb.ScanAndListDevicesAsync(probeEmulators: false);
        var usbTablet = devices.FirstOrDefault(d => !d.Serial.StartsWith("127.0.0.1:") && !d.Serial.StartsWith("emulator-") && d.State == "device");
        if (usbTablet == null)
        {
            Log("No USB-connected tablet found via ADB. Enable USB Debugging on your tablet first.");
            return;
        }
        var msg = await _adb.SetupUsbReverseForTabletAsync(usbTablet.Serial);
        Log(msg);
    }

    private void RefreshWindowsBtn_Click(object sender, RoutedEventArgs e) => RefreshWindows();

    private void ControlsOnlyCheck_Changed(object sender, RoutedEventArgs e)
    {
        bool controlsOnly = ControlsOnlyCheck.IsChecked == true;
        WindowCombo.IsEnabled = !controlsOnly;
        RefreshWindowsBtn.IsEnabled = !controlsOnly;
        FpsCombo.IsEnabled = !controlsOnly;
        BitrateCombo.IsEnabled = !controlsOnly;
        WidthCombo.IsEnabled = !controlsOnly;
        EncoderCombo.IsEnabled = !controlsOnly;
    }

    private void AudioCheck_Changed(object sender, RoutedEventArgs e)
    {
        _audio.Enabled = AudioCheck.IsChecked == true;
    }

    private async void StartStopBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_isStreaming)
        {
            StopStreaming();
            return;
        }

        bool controlsOnly = ControlsOnlyCheck.IsChecked == true;

        if (!controlsOnly && WindowCombo.SelectedItem is not CaptureTarget)
        {
            Log("Please select a capture window or monitor.");
            return;
        }

        StartStopBtn.IsEnabled = false;
        try
        {
            string emuLabel = controlsOnly ? "Controls Only" : ((CaptureTarget)WindowCombo.SelectedItem).DisplayName;
            if (DeviceCombo.SelectedItem is AdbDeviceInfo device && device.State == "device")
            {
                emuLabel = device.Label;
                bool ok = await _adb.StartTouchAgentAsync(device.Serial);
                if (!ok)
                {
                    Log("Warning: Touch agent did not start. Multitouch requires an active ADB emulator.");
                }
            }
            else
            {
                Log(controlsOnly
                    ? "Warning: No ADB emulator selected! Click Scan and select your emulator for touch controls."
                    : "No active ADB emulator selected — starting video-only mode.");
            }

            _touch.Start();

            if (!controlsOnly)
            {
                var target = (CaptureTarget)WindowCombo.SelectedItem;
                int fps = int.Parse(((ComboBoxItem)FpsCombo.SelectedItem).Tag?.ToString() ?? "60");
                int bitrate = int.Parse(((ComboBoxItem)BitrateCombo.SelectedItem).Tag?.ToString() ?? "0");
                int maxWidth = int.Parse(((ComboBoxItem)WidthCombo.SelectedItem).Tag?.ToString() ?? "-1");
                string encoder = ((ComboBoxItem)EncoderCombo.SelectedItem).Tag?.ToString() ?? "auto";
                await _video.StartAsync(new StreamConfig(target, fps, bitrate, maxWidth, encoder));
            }
            else
            {
                VideoStatsText.Text = "OFF";
                BitrateStatsText.Text = "0ms Touch";
                ActiveProtoText.Text = "• Controls Only (ADB)";
                Log("Controls Only mode active — zero video capture overhead! Connect from your phone/tablet.");
            }

            _audio.Enabled = AudioCheck.IsChecked == true && !controlsOnly;
            if (!controlsOnly) _audio.Start();

            string modeTag = controlsOnly ? "Controls Only" : "Live";
            _beacon.Start($"{modeTag} • {emuLabel}", VideoStreamServer.VideoPort, TouchBridgeServer.TouchPort, AudioLoopbackStreamer.AudioPort);

            _isStreaming = true;
            StartStopBtn.Content = controlsOnly ? "Stop Controls Host" : "Stop Streaming";
            StartStopBtn.Background = new LinearGradientBrush(
                (Color)ColorConverter.ConvertFromString("#DC2626"),
                (Color)ColorConverter.ConvertFromString("#EF4444"),
                0);
            StatusText.Text = controlsOnly ? "Controls Only — Ready" : "Live — Waiting for tablet";
            StatusDot.Fill = (Brush)FindResource(controlsOnly ? "AccentGreen" : "AccentBlue");
            if (!controlsOnly)
                Log("TouchLink Host is live! Open TouchLink on your tablet and tap Play.");
        }
        catch (Exception ex)
        {
            Log($"Failed to start streaming: {ex.Message}");
            StopStreaming();
        }
        finally
        {
            StartStopBtn.IsEnabled = true;
        }
    }

    private void StopStreaming()
    {
        _isStreaming = false;
        _video.StopStreamingOnly();
        _touch.Stop();
        _audio.Stop();
        _adb.StopTouchAgent();
        _beacon.Start("Ready (Tap Test or Start Host)", VideoStreamServer.VideoPort, TouchBridgeServer.TouchPort, AudioLoopbackStreamer.AudioPort);

        Dispatcher.Invoke(() =>
        {
            StartStopBtn.Content = "Start Streaming";
            StartStopBtn.Background = new LinearGradientBrush(
                (Color)ColorConverter.ConvertFromString("#2563EB"),
                (Color)ColorConverter.ConvertFromString("#0EA5E9"),
                0);
            StatusText.Text = "Standby (Ready for Test)";
            StatusDot.Fill = (Brush)FindResource("AccentGreen");
            VideoStatsText.Text = "0 FPS";
            BitrateStatsText.Text = "0.0 Mbps";
            TouchStatsText.Text = "0 ev/s";
            ActiveProtoText.Text = "";
        });
        Log("Streaming stopped (Host remains ready for Network Tests).");
    }

    private void Log(string msg)
    {
        Dispatcher.Invoke(() =>
        {
            LogBox.AppendText($"[{DateTime.Now:HH:mm:ss}] {msg}\n");
            LogBox.ScrollToEnd();
        });
    }
}
