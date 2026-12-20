using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shapes;
using TouchLinkHost.Models;
using TouchLinkHost.Services;

namespace TouchLinkHost;

/// <summary>
/// Visual editor for the shared controller layout. Every committed change goes straight into
/// <see cref="LayoutProfileStore"/>, which the tablet pulls over the LAN (TCP 27188).
/// </summary>
public partial class LayoutEditorWindow : Window
{
    private const double CanvasW = 960;
    private const double CanvasH = 540;

    private readonly LayoutProfileStore _store;
    private readonly Action<string>? _log;

    private LayoutDocument _doc = LayoutDocument.CreateDefault();
    private OverlayControlModel? _selected;
    private int _profileIndex;

    private readonly Dictionary<string, FrameworkElement> _elements = new(StringComparer.Ordinal);
    private bool _syncingProps;
    private bool _dragging;
    private double _dragOffsetX;
    private double _dragOffsetY;

    private OverlayPreviewWindow? _overlay;
    private List<CaptureTarget> _overlayTargets = new();

    public LayoutEditorWindow(LayoutProfileStore store, Action<string>? log = null)
    {
        _store = store;
        _log = log;
        InitializeComponent();

        _doc = _store.Snapshot();
        _profileIndex = Math.Max(0, _doc.Profiles.FindIndex(p => p.Name == _doc.Active));
        if (_profileIndex < 0) _profileIndex = 0;

        RefreshOverlayTargets();
        ReloadFromStore();
    }

    // ---------------------------------------------------------------- emulator overlay

    private void RefreshOverlayTargets()
    {
        _overlayTargets = WindowEnumerator.GetCaptureTargets();
        _syncingProps = true;
        OverlayTargetCombo.ItemsSource = null;
        OverlayTargetCombo.ItemsSource = _overlayTargets;
        int emuIdx = _overlayTargets.FindIndex(t => t.DisplayName.StartsWith("[Emulator]"));
        OverlayTargetCombo.SelectedIndex = emuIdx >= 0 ? emuIdx : 0;
        _syncingProps = false;

        if (OverlayCheck.IsChecked == true)
            ApplyOverlayTarget();
    }

    private void OverlayTargetCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_syncingProps) return;
        ApplyOverlayTarget();
    }

    private void RefreshTargetsBtn_Click(object sender, RoutedEventArgs e) => RefreshOverlayTargets();

    private void OverlayCheck_Changed(object sender, RoutedEventArgs e)
    {
        bool on = OverlayCheck.IsChecked == true;
        if (on)
        {
            if (_overlay == null)
                _overlay = new OverlayPreviewWindow();

            _overlay.Show();
            ApplyOverlayTarget();
            SyncOverlay();
        }
        else
        {
            _overlay?.Hide();
        }
    }

    private void ApplyOverlayTarget()
    {
        if (_overlay == null) return;
        _overlay.SetTarget(OverlayTargetCombo.SelectedItem as CaptureTarget);
    }

    private void SyncOverlay()
    {
        if (_overlay == null || OverlayCheck.IsChecked != true) return;
        _overlay.UpdateControls(CurrentProfile, _selected?.Id);
    }

    protected override void OnClosed(EventArgs e)
    {
        try
        {
            _overlay?.Close();
            _overlay = null;
        }
        catch { }
        base.OnClosed(e);
    }

    private ControllerProfile? CurrentProfile =>
        _profileIndex >= 0 && _profileIndex < _doc.Profiles.Count ? _doc.Profiles[_profileIndex] : null;

    private void ReloadFromStore()
    {
        _doc = _store.Snapshot();
        int idx = _doc.Profiles.FindIndex(p => p.Name == _doc.Active);
        _profileIndex = idx >= 0 ? idx : 0;
        RefreshProfileList();
        _selected = null;
        RenderCanvas();
        UpdatePropertyPanel();
    }

    // ---------------------------------------------------------------- profiles

    private void RefreshProfileList()
    {
        _syncingProps = true;
        ProfileList.Items.Clear();
        for (int i = 0; i < _doc.Profiles.Count; i++)
        {
            var p = _doc.Profiles[i];
            var label = p.Name == _doc.Active ? $"● {p.Name}" : p.Name;
            ProfileList.Items.Add(label);
        }
        if (_profileIndex >= 0 && _profileIndex < ProfileList.Items.Count)
            ProfileList.SelectedIndex = _profileIndex;
        _syncingProps = false;
        PreviewTitle.Text = CurrentProfile?.Name ?? "—";
    }

    private void ProfileList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_syncingProps) return;
        if (ProfileList.SelectedIndex < 0) return;
        _profileIndex = ProfileList.SelectedIndex;
        _selected = null;
        RenderCanvas();
        UpdatePropertyPanel();
        PreviewTitle.Text = CurrentProfile?.Name ?? "—";
    }

    private void AddProfileBtn_Click(object sender, RoutedEventArgs e)
    {
        var name = Prompt("New game profile", "Profile name:", UniqueName("New Profile"));
        if (string.IsNullOrWhiteSpace(name)) return;
        var profile = new ControllerProfile
        {
            Name = UniqueName(name.Trim()),
            Controls = CurrentProfile?.Controls.Select(c => c.Clone()).ToList() ?? new List<OverlayControlModel>()
        };
        _doc.Profiles.Add(profile);
        _profileIndex = _doc.Profiles.Count - 1;
        RefreshProfileList();
        RenderCanvas();
        Commit($"Profile '{profile.Name}' created.");
    }

    private void SetActiveBtn_Click(object sender, RoutedEventArgs e)
    {
        var p = CurrentProfile;
        if (p == null) return;
        _doc.Active = p.Name;
        RefreshProfileList();
        Commit($"Active profile = '{p.Name}'.");
    }

    private void RenameProfileBtn_Click(object sender, RoutedEventArgs e)
    {
        var p = CurrentProfile;
        if (p == null) return;
        var name = Prompt("Rename profile", "New name:", p.Name);
        if (string.IsNullOrWhiteSpace(name)) return;
        var trimmed = UniqueName(name.Trim(), p);
        if (_doc.Active == p.Name) _doc.Active = trimmed;
        p.Name = trimmed;
        RefreshProfileList();
        Commit($"Profile renamed to '{trimmed}'.");
    }

    private void DeleteProfileBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_doc.Profiles.Count <= 1)
        {
            StatusText.Text = "At least one profile must remain.";
            return;
        }
        var p = CurrentProfile;
        if (p == null) return;
        if (MessageBox.Show($"Delete profile '{p.Name}'?", "TouchLink",
                MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes)
            return;

        _doc.Profiles.RemoveAt(_profileIndex);
        _profileIndex = Math.Clamp(_profileIndex, 0, _doc.Profiles.Count - 1);
        if (_doc.Active == p.Name) _doc.Active = _doc.Profiles[0].Name;
        RefreshProfileList();
        _selected = null;
        RenderCanvas();
        UpdatePropertyPanel();
        Commit($"Profile '{p.Name}' deleted.");
    }

    private string UniqueName(string baseName, ControllerProfile? ignore = null)
    {
        var name = baseName;
        int n = 2;
        while (_doc.Profiles.Any(p => p != ignore && string.Equals(p.Name, name, StringComparison.OrdinalIgnoreCase)))
            name = $"{baseName} {n++}";
        return name;
    }

    // ---------------------------------------------------------------- canvas

    private void RenderCanvas()
    {
        DesignCanvas.Children.Clear();
        _elements.Clear();
        var profile = CurrentProfile;
        if (profile == null) return;

        foreach (var c in profile.Controls)
        {
            var el = BuildControlElement(c);
            _elements[c.Id] = el;
            DesignCanvas.Children.Add(el);
            PositionElement(c, el);
        }

        SyncOverlay();
    }

    private FrameworkElement BuildControlElement(OverlayControlModel c)
    {
        var color = ParseColor(c.Color);
        var fill = new SolidColorBrush(Color.FromArgb(46, color.R, color.G, color.B));
        var stroke = new SolidColorBrush(Color.FromArgb(215, color.R, color.G, color.B));
        bool selected = _selected != null && _selected.Id == c.Id;

        var content = new Grid();
        var label = new TextBlock
        {
            Text = string.IsNullOrWhiteSpace(c.Label) ? "?" : c.Label,
            Foreground = Brushes.White,
            FontWeight = FontWeights.Bold,
            FontSize = 20,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            TextAlignment = TextAlignment.Center
        };
        if (!string.IsNullOrWhiteSpace(c.Sub))
        {
            var stack = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
            label.FontSize = 18;
            stack.Children.Add(label);
            stack.Children.Add(new TextBlock
            {
                Text = c.Sub,
                Foreground = new SolidColorBrush(Color.FromRgb(203, 213, 225)),
                FontSize = 10,
                HorizontalAlignment = HorizontalAlignment.Center,
                TextAlignment = TextAlignment.Center
            });
            content.Children.Add(stack);
        }
        else
        {
            content.Children.Add(label);
        }

        double r = c.R * CanvasH;
        double width, height;
        CornerRadius corner;
        if (c.Shape == ControlShapes.RectZone)
        {
            width = r * 2.3;
            height = r * 1.8;
            corner = new CornerRadius(16);
        }
        else
        {
            width = r * 2;
            height = r * 2;
            corner = new CornerRadius(r);
        }

        var border = new Border
        {
            Width = width,
            Height = height,
            Background = fill,
            BorderBrush = selected ? new SolidColorBrush(Color.FromRgb(251, 191, 36)) : stroke,
            BorderThickness = new Thickness(selected ? 3 : 2),
            CornerRadius = corner,
            Child = content,
            Tag = c.Id,
            Cursor = Cursors.Hand,
            Opacity = c.Visible ? 1.0 : 0.35
        };

        if (c.Shape == ControlShapes.Joystick)
        {
            var knob = new Ellipse
            {
                Width = r * 0.68,
                Height = r * 0.68,
                Fill = new SolidColorBrush(Color.FromArgb(140, color.R, color.G, color.B)),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                IsHitTestVisible = false
            };
            ((Grid)border.Child).Children.Insert(0, knob);
        }

        if (selected)
        {
            border.Effect = new System.Windows.Media.Effects.DropShadowEffect
            {
                Color = Colors.Black,
                ShadowDepth = 0,
                BlurRadius = 10,
                Opacity = 0.6
            };
        }

        return border;
    }

    private static void PositionElement(OverlayControlModel c, FrameworkElement el)
    {
        double cx = c.Nx * CanvasW;
        double cy = c.Ny * CanvasH;
        Canvas.SetLeft(el, cx - el.Width / 2);
        Canvas.SetTop(el, cy - el.Height / 2);
    }

    private OverlayControlModel? HitTestControl(Point p)
    {
        var profile = CurrentProfile;
        if (profile == null) return null;
        OverlayControlModel? best = null;
        double bestDist = double.MaxValue;
        foreach (var c in profile.Controls)
        {
            double cx = c.Nx * CanvasW;
            double cy = c.Ny * CanvasH;
            double r = c.R * CanvasH;
            if (c.Shape == ControlShapes.RectZone)
            {
                if (Math.Abs(p.X - cx) <= r * 1.15 && Math.Abs(p.Y - cy) <= r * 0.9)
                    return c;
                continue;
            }
            double dist = Math.Sqrt((p.X - cx) * (p.X - cx) + (p.Y - cy) * (p.Y - cy));
            if (dist <= r * 1.1 && dist < bestDist)
            {
                best = c;
                bestDist = dist;
            }
        }
        return best;
    }

    private void Canvas_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        var p = e.GetPosition(DesignCanvas);
        var hit = HitTestControl(p);
        _selected = hit;
        if (hit != null)
        {
            _dragging = true;
            _dragOffsetX = p.X - hit.Nx * CanvasW;
            _dragOffsetY = p.Y - hit.Ny * CanvasH;
            DesignCanvas.CaptureMouse();
        }
        SelectControl(hit);
        RenderCanvas();
    }

    private void Canvas_MouseMove(object sender, MouseEventArgs e)
    {
        if (!_dragging || _selected == null) return;
        var p = e.GetPosition(DesignCanvas);
        _selected.Nx = Math.Clamp((p.X - _dragOffsetX) / CanvasW, 0.02, 0.98);
        _selected.Ny = Math.Clamp((p.Y - _dragOffsetY) / CanvasH, 0.03, 0.97);
        if (_elements.TryGetValue(_selected.Id, out var el))
            PositionElement(_selected, el);
        SyncPositionBoxes();
        SyncOverlay();
    }

    private void Canvas_MouseUp(object sender, MouseButtonEventArgs e)
    {
        if (!_dragging) return;
        _dragging = false;
        DesignCanvas.ReleaseMouseCapture();
        Commit($"Moved '{_selected?.Label}' to {_selected?.Nx * 100:F0}%, {_selected?.Ny * 100:F0}%.");
    }

    private void Canvas_MouseWheel(object sender, MouseWheelEventArgs e)
    {
        if (_selected == null) return;
        _selected.R = Math.Clamp(_selected.R + (e.Delta > 0 ? 0.006 : -0.006), 0.02, 0.25);
        _syncingProps = true;
        RadiusSlider.Value = _selected.R;
        _syncingProps = false;
        RadiusText.Text = $"{_selected.R * 100:F0}%";
        RenderCanvas();
        Commit($"Resized '{_selected.Label}'.");
        e.Handled = true;
    }

    // ---------------------------------------------------------------- properties

    private void SelectControl(OverlayControlModel? c)
    {
        _selected = c;
        UpdatePropertyPanel();
    }

    private void UpdatePropertyPanel()
    {
        _syncingProps = true;
        bool has = _selected != null;
        PropPanel.IsEnabled = has;

        if (!has)
        {
            SelectedNameText.Text = "No button selected";
            LabelBox.Text = "";
            SubBox.Text = "";
            NxBox.Text = "";
            NyBox.Text = "";
            RadiusSlider.Value = 0.07;
            RadiusText.Text = "7%";
            ShapeCombo.SelectedIndex = 0;
            ColorBox.Text = "";
            VisibleCheck.IsChecked = false;
            IdBox.Text = "";
            PhonePlacementText.Text = "—";
            _syncingProps = false;
            return;
        }

        var c = _selected!;
        SelectedNameText.Text = $"{c.Label}  •  {c.Id}";
        LabelBox.Text = c.Label;
        SubBox.Text = c.Sub;
        NxBox.Text = $"{c.Nx * 100:F1}";
        NyBox.Text = $"{c.Ny * 100:F1}";
        RadiusSlider.Value = c.R;
        RadiusText.Text = $"{c.R * 100:F0}%";
        ShapeCombo.SelectedIndex = c.Shape switch
        {
            ControlShapes.Joystick => 1,
            ControlShapes.RectZone => 2,
            _ => 0
        };
        ColorBox.Text = c.Color;
        VisibleCheck.IsChecked = c.Visible;
        IdBox.Text = c.Id;
        PhonePlacementText.Text = FormatPhonePlacement(c);
        _syncingProps = false;
    }

    /// <summary>Read-only summary of where the button sits on the phone (edited on Android).</summary>
    private static string FormatPhonePlacement(OverlayControlModel c)
    {
        double px = c.PhoneNx >= 0 ? c.PhoneNx : c.Nx;
        double py = c.PhoneNy >= 0 ? c.PhoneNy : c.Ny;
        double pr = c.PhoneR >= 0 ? c.PhoneR : c.R;
        return $"phone {px * 100:F0}%, {py * 100:F0}%  •  size {pr * 100:F0}%\n" +
               $"presses PC {c.Nx * 100:F0}%, {c.Ny * 100:F0}%  •  size {c.R * 100:F0}%";
    }

    private void SyncPositionBoxes()
    {
        if (_selected == null) return;
        _syncingProps = true;
        NxBox.Text = $"{_selected.Nx * 100:F1}";
        NyBox.Text = $"{_selected.Ny * 100:F1}";
        _syncingProps = false;
    }

    private void PropText_Changed(object sender, TextChangedEventArgs e)
    {
        if (_syncingProps || _selected == null) return;
        var c = _selected;

        if (ReferenceEquals(sender, LabelBox)) c.Label = LabelBox.Text;
        else if (ReferenceEquals(sender, SubBox)) c.Sub = SubBox.Text;
        else if (ReferenceEquals(sender, NxBox)) TrySetNorm(NxBox.Text, v => c.Nx = v);
        else if (ReferenceEquals(sender, NyBox)) TrySetNorm(NyBox.Text, v => c.Ny = v);
        else if (ReferenceEquals(sender, ColorBox))
        {
            if (IsHex(ColorBox.Text)) c.Color = NormalizeHex(ColorBox.Text);
        }

        RenderCanvas();
        if (!ReferenceEquals(sender, ColorBox))
            SelectedNameText.Text = $"{c.Label}  •  {c.Id}";
    }

    private static bool TrySetNorm(string text, Action<double> set)
    {
        var t = text.Trim().TrimEnd('%');
        if (!double.TryParse(t, out var v)) return false;
        if (v > 1.5) v /= 100.0;
        set(Math.Clamp(v, 0.0, 1.0));
        return true;
    }

    private void PropText_LostFocus(object sender, RoutedEventArgs e) => Commit("Text updated.");

    private void PropText_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Enter) return;
        Commit("Text updated.");
        Keyboard.ClearFocus();
    }

    private void RadiusSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        RadiusText.Text = $"{e.NewValue * 100:F0}%";
        if (_syncingProps || _selected == null) return;
        _selected.R = e.NewValue;
        RenderCanvas();
        Commit("Size updated.");
    }

    private void ShapeCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_syncingProps || _selected == null) return;
        _selected.Shape = ShapeCombo.SelectedIndex switch
        {
            1 => ControlShapes.Joystick,
            2 => ControlShapes.RectZone,
            _ => ControlShapes.Circle
        };
        RenderCanvas();
        Commit("Shape updated.");
    }

    private void VisibleCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_syncingProps || _selected == null) return;
        _selected.Visible = VisibleCheck.IsChecked == true;
        RenderCanvas();
        Commit("Visibility updated.");
    }

    private void ColorPreset_Click(object sender, RoutedEventArgs e)
    {
        if (_selected == null || sender is not Button b || b.Tag is not string hex) return;
        _selected.Color = hex;
        _syncingProps = true;
        ColorBox.Text = hex;
        _syncingProps = false;
        RenderCanvas();
        Commit("Color updated.");
    }

    private void AddControlBtn_Click(object sender, RoutedEventArgs e)
    {
        var profile = CurrentProfile;
        if (profile == null) return;
        var id = UniqueControlId(profile, "btn");
        var c = new OverlayControlModel
        {
            Id = id,
            Label = "NEW",
            Sub = "",
            Nx = 0.5,
            Ny = 0.5,
            R = 0.07,
            Color = "#3B82F6",
            Shape = ControlShapes.Circle,
            Visible = true
        };
        profile.Controls.Add(c);
        _selected = c;
        RefreshProfileList();
        SelectControl(c);
        RenderCanvas();
        Commit($"Added button '{id}'.");
    }

    private void DuplicateControlBtn_Click(object sender, RoutedEventArgs e)
    {
        var profile = CurrentProfile;
        if (profile == null || _selected == null) return;
        var copy = _selected.Clone();
        copy.Id = UniqueControlId(profile, _selected.Id);
        copy.Nx = Math.Clamp(_selected.Nx + 0.03, 0.02, 0.98);
        copy.Ny = Math.Clamp(_selected.Ny + 0.03, 0.03, 0.97);
        // Keep the duplicate from stacking exactly on the original on the phone too.
        double selPnx = _selected.PhoneNx >= 0 ? _selected.PhoneNx : _selected.Nx;
        double selPny = _selected.PhoneNy >= 0 ? _selected.PhoneNy : _selected.Ny;
        copy.PhoneNx = Math.Clamp(selPnx + 0.03, 0.02, 0.98);
        copy.PhoneNy = Math.Clamp(selPny + 0.03, 0.03, 0.97);
        profile.Controls.Add(copy);
        _selected = copy;
        SelectControl(copy);
        RenderCanvas();
        Commit($"Duplicated to '{copy.Id}'.");
    }

    private void DeleteControlBtn_Click(object sender, RoutedEventArgs e)
    {
        var profile = CurrentProfile;
        if (profile == null || _selected == null) return;
        var id = _selected.Id;
        profile.Controls.Remove(_selected);
        _selected = null;
        SelectControl(null);
        RenderCanvas();
        Commit($"Deleted button '{id}'.");
    }

    private static string UniqueControlId(ControllerProfile profile, string baseId)
    {
        string id = baseId;
        int n = 2;
        while (profile.Controls.Any(c => c.Id == id)) id = $"{baseId}{n++}";
        return id;
    }

    // ---------------------------------------------------------------- footer

    private void ReloadBtn_Click(object sender, RoutedEventArgs e) => ReloadFromStore();

    private void SendBtn_Click(object sender, RoutedEventArgs e)
    {
        Commit("Saved. Tablet picks this up the next time it opens or taps Sync.");
        StatusText.Text = "Layout saved — tablet will sync on its next pull.";
    }

    private void Commit(string status)
    {
        try
        {
            var selectedId = _selected?.Id;
            var profileName = CurrentProfile?.Name;

            // Store.Replace normalizes into a fresh clone, so re-bind our working references.
            _doc = _store.Replace(_doc);

            if (profileName != null)
            {
                int idx = _doc.Profiles.FindIndex(p => p.Name == profileName);
                if (idx >= 0) _profileIndex = idx;
            }
            _profileIndex = Math.Clamp(_profileIndex, 0, _doc.Profiles.Count - 1);
            _selected = selectedId == null
                ? null
                : CurrentProfile?.Controls.FirstOrDefault(c => c.Id == selectedId);

            PhonePlacementText.Text = _selected == null ? "—" : FormatPhonePlacement(_selected);
            SyncOverlay();
            AutoSaveText.Text = $"Saved {DateTime.Now:HH:mm:ss}";
            StatusText.Text = status;
            _log?.Invoke($"[Layout] {status} (rev {_doc.Rev})");
        }
        catch (Exception ex)
        {
            StatusText.Text = $"Save failed: {ex.Message}";
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Color ParseColor(string? hex)
    {
        try { return (Color)ColorConverter.ConvertFromString(NormalizeHex(hex)); }
        catch { return Color.FromRgb(59, 130, 246); }
    }

    private static bool IsHex(string? value) =>
        !string.IsNullOrWhiteSpace(value) && NormalizeHex(value).Length == 7;

    private static string NormalizeHex(string? value)
    {
        var s = (value ?? "").Trim();
        if (!s.StartsWith('#')) s = "#" + s;
        return s.PadRight(7, '0')[..7];
    }

    private static string? Prompt(string title, string label, string initial)
    {
        var win = new Window
        {
            Title = title,
            Width = 380,
            Height = 160,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Owner = Application.Current?.MainWindow,
            ResizeMode = ResizeMode.NoResize,
            Background = new SolidColorBrush(Color.FromRgb(11, 14, 20)),
            Foreground = Brushes.White
        };
        var panel = new StackPanel { Margin = new Thickness(16) };
        panel.Children.Add(new TextBlock
        {
            Text = label,
            Foreground = new SolidColorBrush(Color.FromRgb(203, 213, 225)),
            Margin = new Thickness(0, 0, 0, 8)
        });
        var box = new TextBox { Text = initial };
        panel.Children.Add(box);

        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 14, 0, 0)
        };
        string? result = null;
        var ok = new Button { Content = "OK", Width = 80, Margin = new Thickness(0, 0, 8, 0), IsDefault = true };
        ok.Click += (_, _) => { result = box.Text; win.DialogResult = true; };
        var cancel = new Button { Content = "Cancel", Width = 80, IsCancel = true };
        buttons.Children.Add(ok);
        buttons.Children.Add(cancel);
        panel.Children.Add(buttons);
        win.Content = panel;

        box.Focus();
        box.SelectAll();
        return win.ShowDialog() == true ? result : null;
    }
}
