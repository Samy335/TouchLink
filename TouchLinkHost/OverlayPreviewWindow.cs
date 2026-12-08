using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Threading;
using TouchLinkHost.Models;
using TouchLinkHost.Services;

namespace TouchLinkHost;

/// <summary>
/// A transparent, click-through, always-on-top overlay parked exactly over the emulator/game
/// window. It draws each mapped button at the same normalized position that the tablet will
/// actually inject, so you can align the pad against the real on-screen HUD.
/// </summary>
public sealed class OverlayPreviewWindow : Window
{
    private const int GWL_EXSTYLE = -20;
    private const int WS_EX_TRANSPARENT = 0x00000020;
    private const int WS_EX_TOOLWINDOW = 0x00000080;

    private const int SM_CXSCREEN = 0;
    private const int SM_CYSCREEN = 1;

    private static readonly nint HWND_TOPMOST = new(-1);
    private const uint SWP_NOACTIVATE = 0x0010;
    private const uint SWP_SHOWWINDOW = 0x0040;

    [DllImport("user32.dll")]
    private static extern int GetWindowLong(nint hWnd, int nIndex);

    [DllImport("user32.dll")]
    private static extern int SetWindowLong(nint hWnd, int nIndex, int dwNewLong);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetWindowPos(nint hWnd, nint hWndInsertAfter, int x, int y, int cx, int cy, uint flags);

    [DllImport("user32.dll")]
    private static extern bool IsWindow(nint hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsIconic(nint hWnd);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    private readonly Canvas _canvas = new();
    private readonly TextBlock _hint = new();
    private readonly DispatcherTimer _followTimer;

    private CaptureTarget? _target;
    private ControllerProfile? _profile;
    private string? _selectedId;

    public OverlayPreviewWindow()
    {
        WindowStyle = WindowStyle.None;
        AllowsTransparency = true;
        Background = new SolidColorBrush(Color.FromArgb(1, 0, 0, 0));
        Topmost = true;
        ShowInTaskbar = false;
        ShowActivated = false;
        ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.Manual;
        Left = 0;
        Top = 0;
        Width = 1;
        Height = 1;
        Title = "TouchLink Layout Overlay";

        var root = new Grid { IsHitTestVisible = false };
        root.Children.Add(_canvas);

        _hint = new TextBlock
        {
            Text = "TouchLink button overlay",
            Foreground = new SolidColorBrush(Color.FromArgb(170, 148, 163, 184)),
            FontSize = 12,
            FontWeight = FontWeights.SemiBold,
            Margin = new Thickness(12, 8, 0, 0),
            HorizontalAlignment = HorizontalAlignment.Left,
            VerticalAlignment = VerticalAlignment.Top,
            IsHitTestVisible = false
        };
        root.Children.Add(_hint);
        Content = root;

        _followTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(350) };
        _followTimer.Tick += (_, _) => SyncToTarget();
        _followTimer.Start();

        SourceInitialized += (_, _) => MakeClickThrough();
        SizeChanged += (_, _) => Render();
    }

    private void MakeClickThrough()
    {
        var hwnd = new WindowInteropHelper(this).Handle;
        if (hwnd == 0) return;
        int ex = GetWindowLong(hwnd, GWL_EXSTYLE);
        ex |= WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW;
        SetWindowLong(hwnd, GWL_EXSTYLE, ex);
    }

    /// <summary>Select which window the overlay should sit on (null hides it).</summary>
    public void SetTarget(CaptureTarget? target)
    {
        _target = target;
        SyncToTarget();
    }

    /// <summary>Update the buttons shown by the overlay (uses the profile currently being edited).</summary>
    public void UpdateControls(ControllerProfile? profile, string? selectedId)
    {
        _profile = profile?.Clone();
        _selectedId = selectedId;
        Render();
    }

    private void SyncToTarget()
    {
        var target = _target;
        if (target == null)
        {
            if (IsVisible) Hide();
            return;
        }

        int x, y, w, h;
        if (target.IsFullScreen || target.Hwnd == 0)
        {
            x = 0;
            y = 0;
            w = GetSystemMetrics(SM_CXSCREEN);
            h = GetSystemMetrics(SM_CYSCREEN);
        }
        else
        {
            if (!IsWindow(target.Hwnd) || IsIconic(target.Hwnd))
            {
                if (IsVisible) Hide();
                return;
            }
            var rect = WindowEnumerator.GetWindowCaptureRect(target.Hwnd);
            if (rect == null)
            {
                if (IsVisible) Hide();
                return;
            }
            x = rect.X;
            y = rect.Y;
            w = rect.Width;
            h = rect.Height;
        }

        var hwnd = new WindowInteropHelper(this).Handle;
        if (hwnd == 0) return;

        SetWindowPos(hwnd, HWND_TOPMOST, x, y, w, h, SWP_NOACTIVATE | SWP_SHOWWINDOW);
        if (!IsVisible) Show();
    }

    private void Render()
    {
        _canvas.Children.Clear();
        var profile = _profile;
        if (profile == null) return;

        double w = ActualWidth;
        double h = ActualHeight;
        if (w <= 10 || h <= 10) return;

        _hint.Text = $"{profile.Name}  •  {profile.Controls.Count(c => c.Visible)} buttons";

        _canvas.Children.Add(new Rectangle
        {
            Width = w,
            Height = h,
            Stroke = new SolidColorBrush(Color.FromArgb(60, 96, 165, 250)),
            StrokeThickness = 1,
            IsHitTestVisible = false
        });

        // Thin guide lines at 25/50/75% help line the pad up with the game HUD.
        var guide = new SolidColorBrush(Color.FromArgb(38, 148, 163, 184));
        foreach (var fx in new[] { 0.25, 0.5, 0.75 })
            _canvas.Children.Add(new Line { X1 = w * fx, Y1 = 0, X2 = w * fx, Y2 = h, Stroke = guide, StrokeThickness = 1 });
        foreach (var fy in new[] { 0.25, 0.5, 0.75 })
            _canvas.Children.Add(new Line { X1 = 0, Y1 = h * fy, X2 = w, Y2 = h * fy, Stroke = guide, StrokeThickness = 1 });

        foreach (var c in profile.Controls)
        {
            if (!c.Visible) continue;
            bool selected = c.Id == _selectedId;
            var color = ParseColor(c.Color);
            double cx = c.Nx * w;
            double cy = c.Ny * h;
            double r = c.R * h;

            var fill = new SolidColorBrush(Color.FromArgb((byte)(selected ? 95 : 40), color.R, color.G, color.B));
            var stroke = new SolidColorBrush(Color.FromArgb((byte)(selected ? 255 : 205), color.R, color.G, color.B));
            double thickness = selected ? 3.5 : 2;

            if (c.Shape == ControlShapes.RectZone)
            {
                double rw = r * 2.3, rh = r * 1.8;
                var rect = new Rectangle
                {
                    Width = rw,
                    Height = rh,
                    RadiusX = 12,
                    RadiusY = 12,
                    Fill = fill,
                    Stroke = stroke,
                    StrokeThickness = thickness,
                    IsHitTestVisible = false
                };
                Canvas.SetLeft(rect, cx - rw / 2);
                Canvas.SetTop(rect, cy - rh / 2);
                _canvas.Children.Add(rect);
            }
            else
            {
                var ellipse = new Ellipse
                {
                    Width = r * 2,
                    Height = r * 2,
                    Fill = fill,
                    Stroke = stroke,
                    StrokeThickness = thickness,
                    IsHitTestVisible = false
                };
                Canvas.SetLeft(ellipse, cx - r);
                Canvas.SetTop(ellipse, cy - r);
                _canvas.Children.Add(ellipse);

                if (c.Shape == ControlShapes.Joystick)
                {
                    double inner = r * 0.7;
                    var knob = new Ellipse
                    {
                        Width = inner,
                        Height = inner,
                        Fill = new SolidColorBrush(Color.FromArgb(120, color.R, color.G, color.B)),
                        IsHitTestVisible = false
                    };
                    Canvas.SetLeft(knob, cx - inner / 2);
                    Canvas.SetTop(knob, cy - inner / 2);
                    _canvas.Children.Add(knob);
                }
            }

            AddLabel(cx, cy, r, c);

            // Crosshair marking the exact injected point.
            var dot = new Ellipse
            {
                Width = 7,
                Height = 7,
                Fill = new SolidColorBrush(selected ? Colors.Yellow : Colors.White),
                Opacity = 0.9,
                IsHitTestVisible = false
            };
            Canvas.SetLeft(dot, cx - 3.5);
            Canvas.SetTop(dot, cy - 3.5);
            _canvas.Children.Add(dot);
        }
    }

    private void AddLabel(double cx, double cy, double r, OverlayControlModel c)
    {
        var label = new TextBlock
        {
            Text = c.Label,
            Foreground = Brushes.White,
            FontSize = Math.Clamp(r * 0.42, 10, 22),
            FontWeight = FontWeights.Bold,
            IsHitTestVisible = false
        };
        label.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
        bool hasSub = !string.IsNullOrWhiteSpace(c.Sub);
        double top = cy - label.DesiredSize.Height / 2 - (hasSub ? label.DesiredSize.Height * 0.25 : 0);
        Canvas.SetLeft(label, cx - label.DesiredSize.Width / 2);
        Canvas.SetTop(label, top);
        _canvas.Children.Add(label);

        if (hasSub)
        {
            var sub = new TextBlock
            {
                Text = c.Sub,
                Foreground = new SolidColorBrush(Color.FromRgb(203, 213, 225)),
                FontSize = Math.Clamp(r * 0.24, 8, 14),
                IsHitTestVisible = false
            };
            sub.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
            Canvas.SetLeft(sub, cx - sub.DesiredSize.Width / 2);
            Canvas.SetTop(sub, cy + label.DesiredSize.Height * 0.2);
            _canvas.Children.Add(sub);
        }
    }

    private static Color ParseColor(string? hex)
    {
        try
        {
            var s = (hex ?? "").Trim();
            if (!s.StartsWith('#')) s = "#" + s;
            return (Color)ColorConverter.ConvertFromString(s);
        }
        catch
        {
            return Color.FromRgb(59, 130, 246);
        }
    }

    protected override void OnClosed(EventArgs e)
    {
        _followTimer.Stop();
        base.OnClosed(e);
    }
}
