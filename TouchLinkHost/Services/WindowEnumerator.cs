using System.Runtime.InteropServices;
using System.Text;

namespace TouchLinkHost.Services;

public sealed record CaptureTarget(string DisplayName, string? WindowTitle, nint Hwnd, bool IsFullScreen)
{
    public override string ToString() => DisplayName;
}

public sealed record PhysicalRect(int X, int Y, int Width, int Height);

public static class WindowEnumerator
{
    private delegate bool EnumWindowsProc(nint hWnd, nint lParam);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, nint lParam);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(nint hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsIconic(nint hWnd);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(nint hWnd, int nCmdShow);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(nint hWnd, StringBuilder lpString, int nMaxCount);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowTextLength(nint hWnd);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(nint hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(nint hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool ClientToScreen(nint hWnd, ref POINT lpPoint);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(nint dpiContext);

    private const int SM_CXSCREEN = 0;
    private const int SM_CYSCREEN = 1;
    private const int SW_RESTORE = 9;
    private static readonly nint DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = new(-4);

    static WindowEnumerator()
    {
        try { SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2); } catch { }
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct RECT
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
        public int Width => Right - Left;
        public int Height => Bottom - Top;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct POINT
    {
        public int X;
        public int Y;
    }

    private static readonly string[] EmulatorKeywords =
    {
        "MuMu", "LDPlayer", "BlueStacks", "Nox", "MEmu", "scrcpy", "Android Emulator"
    };

    public static (int Width, int Height) GetPrimaryScreenSize()
    {
        return (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN));
    }

    /// <summary>
    /// Returns the window's client area in physical primary-monitor coordinates, clamped
    /// to screen bounds and rounded to even dimensions for GPU ddagrab capture.
    /// </summary>
    public static PhysicalRect? GetWindowCaptureRect(nint hwnd)
    {
        if (hwnd == 0) return null;
        if (IsIconic(hwnd))
        {
            ShowWindow(hwnd, SW_RESTORE);
            Thread.Sleep(150);
        }

        if (!GetClientRect(hwnd, out var client) || client.Width < 100 || client.Height < 100)
            return null;

        var topLeft = new POINT { X = 0, Y = 0 };
        if (!ClientToScreen(hwnd, ref topLeft))
            return null;

        var (screenW, screenH) = GetPrimaryScreenSize();
        int x = Math.Clamp(topLeft.X, 0, Math.Max(0, screenW - 64));
        int y = Math.Clamp(topLeft.Y, 0, Math.Max(0, screenH - 64));
        int w = Math.Min(client.Width, screenW - x);
        int h = Math.Min(client.Height, screenH - y);

        // H.264 & ddagrab require even dimensions
        w = (w / 2) * 2;
        h = (h / 2) * 2;
        if (w < 64 || h < 64) return null;

        return new PhysicalRect(x, y, w, h);
    }

    public static List<CaptureTarget> GetCaptureTargets()
    {
        var (screenW, screenH) = GetPrimaryScreenSize();
        var results = new List<CaptureTarget>
        {
            new($"Full Primary Monitor — {screenW}x{screenH} (DXGI Fast Capture)", null, 0, true)
        };

        var emulatorWindows = new List<CaptureTarget>();
        var otherWindows = new List<CaptureTarget>();

        EnumWindows((hwnd, _) =>
        {
            if (!IsWindowVisible(hwnd)) return true;
            int len = GetWindowTextLength(hwnd);
            if (len <= 0) return true;

            var sb = new StringBuilder(len + 1);
            GetWindowText(hwnd, sb, sb.Capacity);
            var title = sb.ToString().Trim();
            if (string.IsNullOrWhiteSpace(title)) return true;
            if (title.StartsWith("TouchLink Host") || title == "Program Manager") return true;

            if (!GetWindowRect(hwnd, out var rect) || rect.Width < 200 || rect.Height < 200)
                return true;

            bool isEmulator = EmulatorKeywords.Any(k => title.Contains(k, StringComparison.OrdinalIgnoreCase));
            var target = new CaptureTarget(
                isEmulator ? $"[Emulator] {title} ({rect.Width}x{rect.Height})" : $"{title} ({rect.Width}x{rect.Height})",
                title,
                hwnd,
                false
            );

            if (isEmulator) emulatorWindows.Add(target);
            else otherWindows.Add(target);
            return true;
        }, 0);

        results.AddRange(emulatorWindows);
        results.AddRange(otherWindows);
        return results;
    }
}
