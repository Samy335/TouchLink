using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using TouchLinkHost.Models;

namespace TouchLinkHost.Services;

/// <summary>
/// Tiny TCP server that lets the Android app read/write the shared controller layout.
/// Framing: 4-byte magic "LAY1" + int32 big-endian payload length + UTF-8 JSON.
/// One request per connection (get / put / ping), which keeps the wire protocol trivial.
/// </summary>
public sealed class LayoutSyncServer : IDisposable
{
    public const int LayoutPort = 27188;
    private const uint MaxPayload = 4 * 1024 * 1024;

    private readonly LayoutProfileStore _store;
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;

    public event Action<string>? OnLog;

    public LayoutSyncServer(LayoutProfileStore store)
    {
        _store = store;
    }

    public void Start()
    {
        if (_listener != null) return;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        try
        {
            var listener = new TcpListener(IPAddress.Any, LayoutPort);
            listener.Start();
            _listener = listener;
            OnLog?.Invoke($"Layout sync server listening on TCP :{LayoutPort}");
            _ = Task.Run(() => AcceptLoopAsync(token), token);
        }
        catch (Exception ex)
        {
            _listener = null;
            OnLog?.Invoke($"Layout sync port {LayoutPort} bind error: {ex.Message}");
        }
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener != null)
        {
            try
            {
                var tcp = await _listener.AcceptTcpClientAsync(token);
                tcp.NoDelay = true;
                _ = Task.Run(() => HandleClientAsync(tcp, token), token);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex)
            {
                OnLog?.Invoke($"Layout sync accept error: {ex.Message}");
            }
        }
    }

    private async Task HandleClientAsync(TcpClient tcp, CancellationToken token)
    {
        var remoteIp = ((IPEndPoint?)tcp.Client.RemoteEndPoint)?.Address.ToString() ?? "unknown";
        try
        {
            using (tcp)
            {
                tcp.NoDelay = true;
                var stream = tcp.GetStream();

                var magic = new byte[4];
                var lenBuf = new byte[4];
                await ReadExactAsync(stream, magic, token);
                await ReadExactAsync(stream, lenBuf, token);

                if (Encoding.ASCII.GetString(magic) != "LAY1")
                {
                    OnLog?.Invoke($"Rejected layout client with bad magic from {remoteIp}.");
                    return;
                }

                uint length = BinaryPrimitives.ReadUInt32BigEndian(lenBuf);
                if (length == 0 || length > MaxPayload) return;

                var payload = new byte[length];
                await ReadExactAsync(stream, payload, token);

                SyncRequest? request;
                try
                {
                    request = JsonSerializer.Deserialize<SyncRequest>(
                        Encoding.UTF8.GetString(payload), LayoutProfileStore.JsonOptions);
                }
                catch (Exception ex)
                {
                    await WriteAsync(stream, new SyncReply { Ok = false, Error = $"Bad JSON: {ex.Message}" }, token);
                    return;
                }

                var reply = HandleRequest(request, remoteIp);
                await WriteAsync(stream, reply, token);
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            if (!token.IsCancellationRequested)
                OnLog?.Invoke($"Layout sync session ({remoteIp}) closed: {ex.Message}");
        }
    }

    private SyncReply HandleRequest(SyncRequest? request, string remoteIp)
    {
        var cmd = request?.Cmd?.Trim().ToLowerInvariant();
        switch (cmd)
        {
            case "ping":
                return new SyncReply { Ok = true };

            case "get":
                return new SyncReply { Ok = true, Layout = _store.Snapshot() };

            case "put":
                if (request?.Layout == null)
                    return new SyncReply { Ok = false, Error = "Missing layout payload." };

                bool adopted = _store.TryPush(request.Layout, out var current);
                OnLog?.Invoke($"Layout sync with {remoteIp}: {(adopted ? "accepted" : "kept host version")} (rev {current.Rev}).");
                return new SyncReply { Ok = true, Adopted = adopted, Layout = current };

            default:
                return new SyncReply { Ok = false, Error = $"Unknown command '{request?.Cmd}'." };
        }
    }

    private static async Task WriteAsync(NetworkStream stream, SyncReply reply, CancellationToken token)
    {
        var json = JsonSerializer.SerializeToUtf8Bytes(reply, LayoutProfileStore.JsonOptions);
        var header = new byte[8];
        header[0] = (byte)'L'; header[1] = (byte)'A'; header[2] = (byte)'Y'; header[3] = (byte)'1';
        BinaryPrimitives.WriteUInt32BigEndian(header.AsSpan(4, 4), (uint)json.Length);
        await stream.WriteAsync(header, token);
        await stream.WriteAsync(json, token);
        await stream.FlushAsync(token);
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] buffer, CancellationToken token)
    {
        int read = 0;
        while (read < buffer.Length)
        {
            int n = await stream.ReadAsync(buffer.AsMemory(read, buffer.Length - read), token);
            if (n <= 0) throw new EndOfStreamException("Layout client closed connection.");
            read += n;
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

    private sealed class SyncRequest
    {
        public string? Cmd { get; set; }
        public LayoutDocument? Layout { get; set; }
    }

    private sealed class SyncReply
    {
        public bool Ok { get; set; }
        public bool Adopted { get; set; }
        public string? Error { get; set; }
        public LayoutDocument? Layout { get; set; }
    }
}
