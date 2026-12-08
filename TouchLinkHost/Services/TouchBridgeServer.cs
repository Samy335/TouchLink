using System.Net;
using System.Net.Sockets;

namespace TouchLinkHost.Services;

/// <summary>
/// Accepts 16-byte binary multitouch & key packets from the Android tablet on TCP 27185
/// and forwards them immediately (TCP_NODELAY) to the ADB-forwarded TouchLinkAgent on 127.0.0.1:27190.
/// </summary>
public sealed class TouchBridgeServer : IDisposable
{
    public const int TouchPort = 27185;

    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private int _eventsPerSecond;

    public event Action<string>? OnLog;
    public event Action<int>? OnTouchRate;

    public void Start()
    {
        Stop();
        _cts = new CancellationTokenSource();
        var token = _cts.Token;

        _listener = new TcpListener(IPAddress.Any, TouchPort);
        _listener.Start();
        OnLog?.Invoke($"Touch bridge listening on TCP :{TouchPort}");

        _ = Task.Run(() => AcceptLoopAsync(token), token);
        _ = Task.Run(async () =>
        {
            while (!token.IsCancellationRequested)
            {
                try { await Task.Delay(1000, token); }
                catch (OperationCanceledException) { break; }
                OnTouchRate?.Invoke(Interlocked.Exchange(ref _eventsPerSecond, 0));
            }
        }, token);
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener != null)
        {
            try
            {
                var tabletClient = await _listener.AcceptTcpClientAsync(token);
                tabletClient.NoDelay = true;
                _ = Task.Run(() => RelayClientAsync(tabletClient, token), token);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex)
            {
                OnLog?.Invoke($"Touch bridge accept error: {ex.Message}");
            }
        }
    }

    private async Task RelayClientAsync(TcpClient tabletClient, CancellationToken token)
    {
        using (tabletClient)
        using (var agentClient = new TcpClient())
        {
            agentClient.NoDelay = true;
            try
            {
                await agentClient.ConnectAsync(IPAddress.Loopback, AdbManager.AgentPort, token);
                OnLog?.Invoke("Tablet touch channel bridged to emulator agent.");
            }
            catch (Exception ex)
            {
                OnLog?.Invoke($"Failed to connect to emulator touch agent (127.0.0.1:{AdbManager.AgentPort}): {ex.Message}");
                return;
            }

            var tabletStream = tabletClient.GetStream();
            var agentStream = agentClient.GetStream();
            var buf = new byte[1024];

            try
            {
                while (!token.IsCancellationRequested)
                {
                    int read = await tabletStream.ReadAsync(buf, token);
                    if (read <= 0) break;
                    await agentStream.WriteAsync(buf.AsMemory(0, read), token);
                    Interlocked.Add(ref _eventsPerSecond, Math.Max(1, read / 16));
                }
            }
            catch
            {
                // Tablet disconnected or agent closed
            }
        }
    }

    public void Stop()
    {
        _cts?.Cancel();
        _cts?.Dispose();
        _cts = null;
        try { _listener?.Stop(); } catch { }
        _listener = null;
    }

    public void Dispose() => Stop();
}
