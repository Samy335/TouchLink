using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace TouchLinkHost.Services;

public sealed class DiscoveryBeacon : IDisposable
{
    public const int DiscoveryPort = 27186;
    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    public void Start(string label, int videoPort, int touchPort, int audioPort)
    {
        Stop();
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _loopTask = Task.Run(async () =>
        {
            using var udp = new UdpClient();
            udp.EnableBroadcast = true;
            var hostName = Environment.MachineName;
            var payload = Encoding.UTF8.GetBytes($"TOUCHLINK_HOST|{hostName}|{videoPort}|{touchPort}|{audioPort}|{label}");
            var broadcastEp = new IPEndPoint(IPAddress.Broadcast, DiscoveryPort);

            while (!token.IsCancellationRequested)
            {
                try
                {
                    await udp.SendAsync(payload, payload.Length, broadcastEp);
                }
                catch { }

                try { await Task.Delay(1500, token); }
                catch (OperationCanceledException) { break; }
            }
        }, token);
    }

    public void Stop()
    {
        _cts?.Cancel();
        _cts?.Dispose();
        _cts = null;
    }

    public static List<string> GetLocalLanIps()
    {
        var ips = new List<string>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                {
                    var ip = ua.Address.ToString();
                    if (!ip.StartsWith("169.254."))
                        ips.Add(ip);
                }
            }
        }
        return ips;
    }

    public void Dispose() => Stop();
}
