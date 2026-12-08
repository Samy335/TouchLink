using System.Diagnostics;

namespace TouchLinkHost.Services;

public static class FirewallHelper
{
    private const string TcpRuleName = "TouchLink TCP";
    private const string UdpRuleName = "TouchLink UDP";
    private const string AppRuleName = "TouchLink Host App";

    /// <summary>
    /// Checks (without needing admin) if the TouchLink inbound firewall rules already exist.
    /// </summary>
    public static async Task<bool> AreRulesInstalledAsync()
    {
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "netsh",
                Arguments = $"advfirewall firewall show rule name=\"{TcpRuleName}\"",
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };
            using var p = Process.Start(psi);
            if (p == null) return false;
            var output = await p.StandardOutput.ReadToEndAsync();
            await p.WaitForExitAsync();
            return p.ExitCode == 0 && output.Contains(TcpRuleName, StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Prompts for UAC elevation once and adds Private + Public (Hotspot) inbound firewall rules
    /// for TouchLink TCP/UDP ports and the current TouchLinkHost executable.
    /// </summary>
    public static async Task<(bool Success, string Message)> AllowFirewallElevatedAsync()
    {
        try
        {
            var exePath = Environment.ProcessPath ?? "";
            var cmds = new List<string>
            {
                $"netsh advfirewall firewall delete rule name=\"{TcpRuleName}\" >nul 2>&1",
                $"netsh advfirewall firewall delete rule name=\"{UdpRuleName}\" >nul 2>&1",
                $"netsh advfirewall firewall delete rule name=\"{AppRuleName}\" >nul 2>&1",
                $"netsh advfirewall firewall add rule name=\"{TcpRuleName}\" dir=in action=allow protocol=TCP localport=27183,27185,27188 profile=any",
                $"netsh advfirewall firewall add rule name=\"{UdpRuleName}\" dir=in action=allow protocol=UDP localport=27184,27186,27187 profile=any"
            };

            if (!string.IsNullOrEmpty(exePath))
            {
                cmds.Add($"netsh advfirewall firewall add rule name=\"{AppRuleName}\" dir=in action=allow program=\"{exePath}\" profile=any");
            }

            var psi = new ProcessStartInfo
            {
                FileName = "cmd.exe",
                Arguments = "/c " + string.Join(" & ", cmds),
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden
            };

            using var proc = Process.Start(psi);
            if (proc == null)
                return (false, "Could not launch elevated firewall command.");

            await proc.WaitForExitAsync();
            bool ok = await AreRulesInstalledAsync();
            return ok
                ? (true, "Windows Firewall configured! TCP 27183,27185,27188 & UDP 27184,27186,27187 allowed on Wi-Fi + Hotspot.")
                : (false, $"Firewall command exited with code {proc.ExitCode}.");
        }
        catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            return (false, "Firewall setup cancelled (UAC prompt declined).");
        }
        catch (Exception ex)
        {
            return (false, $"Firewall setup failed: {ex.Message}");
        }
    }
}
