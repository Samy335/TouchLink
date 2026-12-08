using System.Diagnostics;
using System.Windows;

namespace TouchLinkHost;

public partial class App : Application
{
    protected override void OnStartup(StartupEventArgs e)
    {
        // Close any older TouchLinkHost instance so ports 27183-27186 are never blocked by a stale host
        try
        {
            var current = Process.GetCurrentProcess();
            foreach (var proc in Process.GetProcessesByName(current.ProcessName))
            {
                if (proc.Id != current.Id)
                {
                    try { proc.Kill(); proc.WaitForExit(1500); } catch { }
                }
            }
        }
        catch { }

        base.OnStartup(e);
    }
}
