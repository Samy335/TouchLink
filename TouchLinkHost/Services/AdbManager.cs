using System.Diagnostics;
using System.IO;
using System.Text;

namespace TouchLinkHost.Services;

public sealed record AdbDeviceInfo(string Serial, string State, string Label)
{
    public override string ToString() => $"{Label} ({Serial}) [{State}]";
}

public sealed class AdbManager : IDisposable
{
    public const int AgentPort = 27190;
    private const string RemoteDexPath = "/data/local/tmp/touchlink-agent.dex";

    private Process? _agentProcess;
    public string? AdbPath { get; private set; }
    public event Action<string>? OnLog;

    private static readonly string[] CommonEmulatorEndpoints =
    {
        "127.0.0.1:16384", // MuMu Player 12 (instance 0)
        "127.0.0.1:16416", // MuMu Player 12 (instance 1)
        "127.0.0.1:7555",  // MuMu Player 6
        "127.0.0.1:5555",  // LDPlayer 9 / BlueStacks 5
        "127.0.0.1:5554",  // Emulator / LDPlayer
        "127.0.0.1:5556",  // LDPlayer / BlueStacks
        "127.0.0.1:5557"
    };

    public string? FindAdb()
    {
        var candidates = new List<string>
        {
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Android\Sdk\platform-tools\adb.exe"),
            @"C:\Program Files\Netease\MuMuPlayerGlobal-12.0\shell\adb.exe",
            @"C:\Program Files\Netease\MuMu Player 12\shell\adb.exe",
            @"C:\LDPlayer\LDPlayer9\adb.exe",
            @"C:\Program Files\BlueStacks_nxt\HD-Adb.exe"
        };

        var pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (var dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            candidates.Add(Path.Combine(dir.Trim(), "adb.exe"));
        }

        foreach (var c in candidates)
        {
            if (File.Exists(c))
            {
                AdbPath = c;
                return c;
            }
        }
        return null;
    }

    public async Task<(int ExitCode, string Output)> RunAdbAsync(string args, int timeoutMs = 8000)
    {
        var adb = AdbPath ?? FindAdb();
        if (adb == null)
        {
            return (-1, "adb.exe not found. Install Android SDK Platform-Tools or MuMu/LDPlayer.");
        }

        var psi = new ProcessStartInfo
        {
            FileName = adb,
            Arguments = args,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true
        };

        using var proc = Process.Start(psi);
        if (proc == null)
            return (-1, "Failed to start adb.");

        var sb = new StringBuilder();
        var outTask = proc.StandardOutput.ReadToEndAsync();
        var errTask = proc.StandardError.ReadToEndAsync();

        using var cts = new CancellationTokenSource(timeoutMs);
        try
        {
            await proc.WaitForExitAsync(cts.Token);
        }
        catch (OperationCanceledException)
        {
            try { proc.Kill(true); } catch { }
            return (-2, "ADB command timed out.");
        }

        sb.Append(await outTask);
        var err = await errTask;
        if (!string.IsNullOrWhiteSpace(err))
        {
            if (sb.Length > 0) sb.AppendLine();
            sb.Append(err);
        }
        return (proc.ExitCode, sb.ToString().Trim());
    }

    public async Task<List<AdbDeviceInfo>> ScanAndListDevicesAsync(bool probeEmulators = true)
    {
        if (AdbPath == null && FindAdb() == null)
        {
            OnLog?.Invoke("ADB not found on this PC.");
            return new List<AdbDeviceInfo>();
        }

        if (probeEmulators)
        {
            // Probe common emulator ports in parallel (fast timeout)
            var tasks = CommonEmulatorEndpoints.Select(ep => RunAdbAsync($"connect {ep}", 1500));
            await Task.WhenAll(tasks);
        }

        var (_, output) = await RunAdbAsync("devices -l", 5000);
        var devices = new List<AdbDeviceInfo>();

        foreach (var rawLine in output.Split('\n', StringSplitOptions.RemoveEmptyEntries))
        {
            var line = rawLine.Trim();
            if (line.StartsWith("List of devices") || line.StartsWith("*") || string.IsNullOrWhiteSpace(line))
                continue;

            var parts = line.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 2) continue;

            var serial = parts[0];
            var state = parts[1];
            string label = serial switch
            {
                "127.0.0.1:16384" or "127.0.0.1:16416" => "MuMu Player 12",
                "127.0.0.1:7555" => "MuMu Player",
                _ when serial.StartsWith("127.0.0.1:555") || serial.StartsWith("emulator-") => "Android Emulator",
                _ => "Android Device"
            };

            foreach (var p in parts.Skip(2))
            {
                if (p.StartsWith("model:"))
                {
                    label = p["model:".Length..].Replace('_', ' ');
                    break;
                }
            }

            devices.Add(new AdbDeviceInfo(serial, state, label));
        }

        return devices;
    }

    public async Task<bool> ConnectEndpointAsync(string endpoint)
    {
        var (code, output) = await RunAdbAsync($"connect {endpoint.Trim()}", 4000);
        OnLog?.Invoke($"ADB connect {endpoint}: {output}");
        return code == 0 && output.Contains("connected", StringComparison.OrdinalIgnoreCase);
    }

    public async Task<bool> StartTouchAgentAsync(string serial)
    {
        StopTouchAgent();

        var localDex = Path.Combine(AppContext.BaseDirectory, "touchlink-agent.dex");
        if (!File.Exists(localDex))
        {
            OnLog?.Invoke($"Missing touchlink-agent.dex at {localDex}");
            return false;
        }

        OnLog?.Invoke($"Pushing touch agent to {serial}...");
        var (pushCode, pushOut) = await RunAdbAsync($"-s {serial} push \"{localDex}\" {RemoteDexPath}", 8000);
        if (pushCode != 0)
        {
            OnLog?.Invoke($"ADB push failed: {pushOut}");
            return false;
        }

        // Kill any previous agent instance
        await RunAdbAsync($"-s {serial} shell \"pkill -f com.touchlink.agent.Main\"", 3000);

        // Forward local port to emulator's loopback port
        var (fwdCode, fwdOut) = await RunAdbAsync($"-s {serial} forward tcp:{AgentPort} tcp:{AgentPort}", 5000);
        if (fwdCode != 0)
        {
            OnLog?.Invoke($"ADB forward failed: {fwdOut}");
            return false;
        }

        var adb = AdbPath ?? FindAdb();
        if (adb == null) return false;

        var readyTcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);

        var psi = new ProcessStartInfo
        {
            FileName = adb,
            Arguments = $"-s {serial} shell \"CLASSPATH={RemoteDexPath} app_process /system/bin com.touchlink.agent.Main {AgentPort}\"",
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true
        };

        var proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
        proc.OutputDataReceived += (_, e) =>
        {
            if (string.IsNullOrEmpty(e.Data)) return;
            OnLog?.Invoke($"[Agent] {e.Data}");
            if (e.Data.Contains("TOUCHLINK_AGENT_READY"))
                readyTcs.TrySetResult(true);
        };
        proc.ErrorDataReceived += (_, e) =>
        {
            if (string.IsNullOrEmpty(e.Data)) return;
            OnLog?.Invoke($"[Agent ERR] {e.Data}");
            if (e.Data.Contains("TOUCHLINK_AGENT_FATAL"))
                readyTcs.TrySetResult(false);
        };
        proc.Exited += (_, _) => readyTcs.TrySetResult(false);

        proc.Start();
        proc.BeginOutputReadLine();
        proc.BeginErrorReadLine();
        _agentProcess = proc;

        using var cts = new CancellationTokenSource(6000);
        var completed = await Task.WhenAny(readyTcs.Task, Task.Delay(6000, cts.Token));
        if (completed == readyTcs.Task && await readyTcs.Task)
        {
            OnLog?.Invoke($"Touch agent ready on {serial} (port {AgentPort}).");
            return true;
        }

        OnLog?.Invoke("Touch agent failed to report ready in time.");
        return false;
    }

    public async Task<string> SetupUsbReverseForTabletAsync(string tabletSerial)
    {
        var r1 = await RunAdbAsync($"-s {tabletSerial} reverse tcp:27183 tcp:27183", 4000);
        var r2 = await RunAdbAsync($"-s {tabletSerial} reverse tcp:27185 tcp:27185", 4000);
        var r3 = await RunAdbAsync($"-s {tabletSerial} reverse tcp:27188 tcp:27188", 4000);
        if (r1.ExitCode == 0 && r2.ExitCode == 0 && r3.ExitCode == 0)
            return $"USB reverse active on {tabletSerial}. Connect to 127.0.0.1 in TouchLink app!";
        return $"USB reverse failed: {r1.Output} {r2.Output}";
    }

    public void StopTouchAgent()
    {
        if (_agentProcess != null)
        {
            try
            {
                if (!_agentProcess.HasExited)
                    _agentProcess.Kill(true);
            }
            catch { }
            _agentProcess.Dispose();
            _agentProcess = null;
        }
    }

    public void Dispose() => StopTouchAgent();
}
