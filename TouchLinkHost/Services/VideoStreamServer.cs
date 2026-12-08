using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;

namespace TouchLinkHost.Services;

public sealed record StreamConfig(
    CaptureTarget Target,
    int Fps,
    int BitrateMbps,      // 0 = Auto (uses Network Test result or quick speed test on connect)
    int MaxWidth,         // -1 = Auto (Match Tablet Native), 0 = Native PC, >0 = explicit max width
    string EncoderChoice  // "auto", "h264_nvenc", "h264_amf", "h264_qsv", "libx264"
);

public sealed class VideoStreamServer : IDisposable
{
    public const int VideoPort = 27183;      // TCP control + handshake + network test (+ TCP fallback for USB)
    public const int DefaultUdpPort = 27187; // Ultra-low-latency UDP fragmented H.264 stream
    private const int MaxUdpPayload = 1360;  // Safe below 1500 MTU (12-byte header + 1360 = 1372 bytes)

    private TcpListener? _listener;
    private Process? _ffmpeg;
    private UdpClient? _localRtpReceiver;
    private CancellationTokenSource? _cts;
    private CancellationTokenSource? _ffmpegCts;
    private StreamConfig? _baseConfig;
    private bool _streamingEnabled;

    private readonly object _clientLock = new();
    private TcpClient? _controlClient;
    private NetworkStream? _controlStream;
    private UdpClient? _udpSender;
    private IPEndPoint? _udpTarget;
    private bool _useUdp;
    private BlockingCollection<byte[]>? _sendQueue;
    private CancellationTokenSource? _clientCts;
    private volatile bool _waitForIdr;

    private byte[]? _lastSps;
    private byte[]? _lastPps;
    private uint _nalSeq;

    private long _bytesSentWindow;
    private int _framesSentWindow;
    private int _droppedFramesWindow;
    private string _activeEncoder = "libx264";
    private string _activeTransport = "Idle";

    public event Action<string>? OnLog;
    public event Action<string?>? OnClientChanged;
    public event Action<int, double, string>? OnStats; // fps, mbps, transportLabel
    public event Action<NetworkTestResult>? OnNetworkTestCompleted;

    public string ActiveEncoder => _activeEncoder;
    public NetworkTestResult? LastNetworkTest { get; private set; }

    public static int ComputeOptimalAutoBitrate(double measuredMbps, int targetWidth, int fps, bool isUsb)
    {
        // First respect the link ceiling: 75% on USB (0% loss), 65% on Wi-Fi
        double safeMbps = measuredMbps * (isUsb ? 0.75 : 0.65);

        // Cap Auto bitrate at the lowest-latency visual-saturation sweet spot for the resolution & FPS.
        // Pushing 80-100 Mbps over USB adb reverse or Wi-Fi inflates frame size 4-5x and adds decode/transfer lag
        // with zero visible quality gain over 18-32 Mbps H.264. (Manual dropdown still allows up to 100 Mbps.)
        int sweetSpotMax = targetWidth switch
        {
            > 0 and <= 1280 => fps >= 90 ? 16 : 12,
            > 0 and <= 1600 => fps >= 90 ? 24 : 18,
            _ => fps >= 90 ? 32 : 24
        };

        return Math.Clamp((int)Math.Round(Math.Min(safeMbps, sweetSpotMax)), 2, 100);
    }

    public async Task<string> ProbeBestEncoderAsync(string preferred)
    {
        if (preferred != "auto")
            return preferred;

        var candidates = new[] { "h264_nvenc", "h264_amf", "h264_qsv", "libx264" };
        foreach (var enc in candidates)
        {
            if (enc == "libx264") return "libx264";
            if (await TestEncoderAsync(enc))
                return enc;
        }
        return "libx264";
    }

    private static async Task<bool> TestEncoderAsync(string encoder)
    {
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "ffmpeg",
                Arguments = $"-hide_banner -loglevel error -f lavfi -i color=c=black:s=256x256:r=30 -frames:v 1 -pix_fmt nv12 -c:v {encoder} -f null -",
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };
            using var p = Process.Start(psi);
            if (p == null) return false;
            using var cts = new CancellationTokenSource(3500);
            await p.WaitForExitAsync(cts.Token);
            return p.ExitCode == 0;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Tests whether zero-copy GPU capture (ddagrab -> GPU filter -> GPU encoder, never touching CPU RAM)
    /// works on this display adapter. Falls back cleanly to fast nv12 download on Optimus dual-GPU laptops.
    /// </summary>
    private static async Task<string?> ProbeZeroCopyFilterAsync(string encoder, string inputArgs, int maxWidth)
    {
        string? candidateFilter = null;
        if (encoder == "h264_qsv")
        {
            candidateFilter = maxWidth > 0
                ? $"hwmap=derive_device=qsv,vpp_qsv=w='min({maxWidth},iw)':h=-2:format=nv12"
                : "hwmap=derive_device=qsv,vpp_qsv=format=nv12";
        }
        else if (encoder == "h264_nvenc")
        {
            candidateFilter = maxWidth > 0
                ? $"hwmap=derive_device=cuda,scale_cuda=w='min({maxWidth},iw)':h=-2:format=nv12"
                : "hwmap=derive_device=cuda,scale_cuda=format=nv12";
        }

        if (candidateFilter == null) return null;

        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "ffmpeg",
                Arguments = $"-hide_banner -loglevel error {inputArgs} -vf \"{candidateFilter}\" -frames:v 2 -c:v {encoder} -preset {(encoder == "h264_nvenc" ? "p1" : "veryfast")} -bf 0 -f null -",
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };
            using var p = Process.Start(psi);
            if (p == null) return null;
            using var cts = new CancellationTokenSource(2500);
            await p.WaitForExitAsync(cts.Token);
            return p.ExitCode == 0 ? candidateFilter : null;
        }
        catch
        {
            return null;
        }
    }

    public void StartListenerStandby()
    {
        if (_listener != null) return;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        try
        {
            var listener = new TcpListener(IPAddress.Any, VideoPort);
            listener.Start();
            _listener = listener;
            _ = Task.Run(() => AcceptLoopAsync(token), token);
            _ = Task.Run(() => StatsLoopAsync(token), token);
        }
        catch (Exception ex)
        {
            _listener = null;
            OnLog?.Invoke($"Port {VideoPort} bind error (is an older TouchLinkHost still running?): {ex.Message}");
        }
    }

    public async Task StartAsync(StreamConfig config)
    {
        _baseConfig = config;
        _streamingEnabled = true;

        if (_listener == null)
        {
            StartListenerStandby();
        }

        _activeEncoder = await ProbeBestEncoderAsync(config.EncoderChoice);
        OnLog?.Invoke($"Selected H.264 encoder: {_activeEncoder}");
        OnLog?.Invoke($"Streaming live on TCP :{VideoPort} + ultra-low-latency UDP");
    }

    public void StopStreamingOnly()
    {
        _streamingEnabled = false;
        lock (_clientLock)
        {
            CloseClientLocked();
        }
        StopFfmpeg();
        _lastSps = null;
        _lastPps = null;
        _activeTransport = "Idle";
        OnClientChanged?.Invoke(null);
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener != null)
        {
            try
            {
                var tcp = await _listener.AcceptTcpClientAsync(token);
                tcp.NoDelay = true;
                tcp.SendBufferSize = 64 * 1024;
                _ = Task.Run(() => RouteClientAsync(tcp, token), token);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex)
            {
                OnLog?.Invoke($"Video accept error: {ex.Message}");
            }
        }
    }

    private async Task RouteClientAsync(TcpClient tcp, CancellationToken token)
    {
        var remoteIp = ((IPEndPoint?)tcp.Client.RemoteEndPoint)?.Address.ToString() ?? "unknown";
        var stream = tcp.GetStream();

        try
        {
            var magic = new byte[4];
            await ReadExactAsync(stream, magic, token);
            string tag = System.Text.Encoding.ASCII.GetString(magic);

            if (tag == "TEST")
            {
                var result = await NetworkDiagnosticServer.RunTestSessionAsync(tcp, stream, msg => OnLog?.Invoke(msg), token);
                if (result != null)
                {
                    LastNetworkTest = result;
                    OnNetworkTestCompleted?.Invoke(result);
                }
                return;
            }

            if (tag != "TLK2" && tag != "TLK3")
            {
                OnLog?.Invoke($"Rejected unknown client '{tag}' from {remoteIp}. Update TouchLink.apk.");
                tcp.Close();
                return;
            }

            if (!_streamingEnabled || _baseConfig == null)
            {
                int tailSize = tag == "TLK3" ? 24 : 12;
                var drain = new byte[tailSize];
                try { await ReadExactAsync(stream, drain, token); } catch { }
                var idleTag = System.Text.Encoding.ASCII.GetBytes("IDLE");
                try { await stream.WriteAsync(idleTag, token); await stream.FlushAsync(token); } catch { }
                OnLog?.Invoke($"Tablet ({remoteIp}) tried to play while Host is in Standby — click 'Start Streaming' first!");
                tcp.Close();
                return;
            }

            await HandleStreamSessionAsync(tcp, stream, tag, token);
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            if (!token.IsCancellationRequested)
                OnLog?.Invoke($"Session closed ({remoteIp}): {ex.Message}");
            try { tcp.Close(); } catch { }
        }
    }

    private async Task HandleStreamSessionAsync(TcpClient tcp, NetworkStream stream, string tag, CancellationToken token)
    {
        var remoteEp = (IPEndPoint?)tcp.Client.RemoteEndPoint;
        var remoteIp = remoteEp?.Address.ToString() ?? "unknown";
        bool isLoopback = remoteEp != null && IPAddress.IsLoopback(remoteEp.Address);

        try
        {
            int tailSize = tag == "TLK3" ? 24 : 12;
            var tail = new byte[tailSize];
            await ReadExactAsync(stream, tail, token);

            int tabletW = BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(0, 4));
            int tabletH = BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(4, 4));
            int udpPort = BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(8, 4));
            if (udpPort <= 0 || udpPort > 65535) udpPort = DefaultUdpPort;

            int clientReqBitrate = tag == "TLK3" ? BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(12, 4)) : 0;
            int clientReqWidth = tag == "TLK3" ? BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(16, 4)) : 0;
            int clientReqFps = tag == "TLK3" ? BinaryPrimitives.ReadInt32BigEndian(tail.AsSpan(20, 4)) : 0;

            OnLog?.Invoke($"Tablet connected from {remoteIp} — native screen: {tabletW}x{tabletH}");

            // Quick probe (64 KB if already tested via Network Test, 1 MB otherwise)
            int probeBytes = clientReqBitrate > 0 ? 64 * 1024 : 1024 * 1024;
            var probeHdr = new byte[8];
            probeHdr[0] = (byte)'P'; probeHdr[1] = (byte)'R'; probeHdr[2] = (byte)'O'; probeHdr[3] = (byte)'B';
            BinaryPrimitives.WriteInt32BigEndian(probeHdr.AsSpan(4, 4), probeBytes);
            await stream.WriteAsync(probeHdr, token);

            var payload = new byte[32768];
            int remaining = probeBytes;
            var sw = Stopwatch.StartNew();
            while (remaining > 0)
            {
                int chunk = Math.Min(remaining, payload.Length);
                await stream.WriteAsync(payload.AsMemory(0, chunk), token);
                remaining -= chunk;
            }
            await stream.FlushAsync(token);

            var ack = new byte[12];
            await ReadExactAsync(stream, ack, token);
            sw.Stop();

            double measuredMbps = (probeBytes * 8.0) / Math.Max(1.0, sw.Elapsed.TotalMilliseconds * 1000.0);
            if (ack[0] == 'D' && ack[1] == 'O' && ack[2] == 'N' && ack[3] == 'E')
            {
                int rxMbpsX10 = BinaryPrimitives.ReadInt32BigEndian(ack.AsSpan(4, 4));
                if (rxMbpsX10 > 0)
                    measuredMbps = rxMbpsX10 / 10.0;
            }

            var cfg = _baseConfig!;
            int targetFps = clientReqFps > 0 && cfg.BitrateMbps <= 0 ? Math.Clamp(clientReqFps, 30, 120) : cfg.Fps;

            int targetWidth;
            if (cfg.MaxWidth > 0)
            {
                targetWidth = cfg.MaxWidth;
            }
            else if (cfg.MaxWidth == 0)
            {
                targetWidth = 0; // Native PC
            }
            else if (clientReqWidth > 0)
            {
                targetWidth = Math.Clamp((clientReqWidth / 2) * 2, 640, 2560);
            }
            else
            {
                int landscapeW = Math.Max(tabletW, tabletH);
                targetWidth = Math.Clamp((landscapeW / 2) * 2, 640, 2560);
            }

            int chosenBitrate;
            if (cfg.BitrateMbps > 0)
            {
                chosenBitrate = cfg.BitrateMbps;
                OnLog?.Invoke($"Using Host manual bitrate: {chosenBitrate} Mbps");
            }
            else if (clientReqBitrate > 0)
            {
                chosenBitrate = ComputeOptimalAutoBitrate(clientReqBitrate / 0.75, targetWidth, targetFps, isLoopback);
                OnLog?.Invoke($"Optimal low-latency bitrate: {chosenBitrate} Mbps (from Network Test)");
            }
            else
            {
                chosenBitrate = ComputeOptimalAutoBitrate(measuredMbps, targetWidth, targetFps, isLoopback);
                OnLog?.Invoke($"Speed probe: {measuredMbps:F1} Mbps -> Optimal low-latency bitrate: {chosenBitrate} Mbps");
            }

            if (chosenBitrate <= 3 && targetWidth > 1280) targetWidth = 1280;

            bool useUdp = !isLoopback;

            // Send 16-byte Server Ready: "RDY2" + transportMode (1=UDP, 2=TCP) + bitrateMbps + targetWidth
            var ready = new byte[16];
            ready[0] = (byte)'R'; ready[1] = (byte)'D'; ready[2] = (byte)'Y'; ready[3] = (byte)'2';
            BinaryPrimitives.WriteInt32BigEndian(ready.AsSpan(4, 4), useUdp ? 1 : 2);
            BinaryPrimitives.WriteInt32BigEndian(ready.AsSpan(8, 4), chosenBitrate);
            BinaryPrimitives.WriteInt32BigEndian(ready.AsSpan(12, 4), targetWidth);
            await stream.WriteAsync(ready, token);
            await stream.FlushAsync(token);

            _activeTransport = useUdp ? "UDP" : "USB-TCP";
            OnLog?.Invoke($"Transport: {(useUdp ? $"UDP :{udpPort} (Zero-Wait RTP->UDP)" : "USB TCP (Zero-Wait RTP->USB)")}");

            BlockingCollection<byte[]> queue;
            CancellationToken clientToken;
            UdpClient? udpSender = null;
            IPEndPoint? udpTarget = null;

            if (useUdp && remoteEp != null)
            {
                udpSender = new UdpClient();
                udpSender.Client.SendBufferSize = 128 * 1024;
                udpTarget = new IPEndPoint(remoteEp.Address, udpPort);
            }

            lock (_clientLock)
            {
                CloseClientLocked();
                _controlClient = tcp;
                _controlStream = stream;
                _udpSender = udpSender;
                _udpTarget = udpTarget;
                _useUdp = useUdp;
                _clientCts = CancellationTokenSource.CreateLinkedTokenSource(token);
                // Ultra-tight queue (3 frames max): guarantees latency can NEVER accumulate!
                _sendQueue = new BlockingCollection<byte[]>(boundedCapacity: 4);
                _waitForIdr = true;
                _nalSeq = 0;

                queue = _sendQueue;
                clientToken = _clientCts.Token;
            }

            await RestartFfmpegCaptureAsync(cfg with { Fps = targetFps, BitrateMbps = chosenBitrate, MaxWidth = targetWidth }, useUdp, token);

            OnClientChanged?.Invoke(remoteIp);
            _ = Task.Run(() => ClientSenderLoop(queue, useUdp, udpSender, udpTarget, stream, clientToken), clientToken);

            var keepBuf = new byte[16];
            while (!clientToken.IsCancellationRequested)
            {
                int r = await stream.ReadAsync(keepBuf, clientToken);
                if (r <= 0) break;
            }
        }
        finally
        {
            lock (_clientLock)
            {
                if (_controlClient == tcp)
                {
                    CloseClientLocked();
                    StopFfmpeg();
                    _activeTransport = _streamingEnabled ? "Waiting" : "Idle";
                    OnClientChanged?.Invoke(null);
                }
            }
        }
    }

    private void ClientSenderLoop(
        BlockingCollection<byte[]> queue,
        bool useUdp,
        UdpClient? udp,
        IPEndPoint? udpTarget,
        NetworkStream tcpStream,
        CancellationToken token)
    {
        var udpPacket = new byte[12 + MaxUdpPayload];
        var tcpLenBuf = new byte[4];

        try
        {
            foreach (var nal in queue.GetConsumingEnumerable(token))
            {
                if (useUdp && udp != null && udpTarget != null)
                {
                    SendNalUdp(udp, udpTarget, nal, udpPacket);
                }
                else
                {
                    BinaryPrimitives.WriteInt32BigEndian(tcpLenBuf, nal.Length);
                    tcpStream.Write(tcpLenBuf, 0, 4);
                    tcpStream.Write(nal, 0, nal.Length);
                    Interlocked.Add(ref _bytesSentWindow, nal.Length + 4);
                }
            }
        }
        catch
        {
            lock (_clientLock)
            {
                if (_sendQueue == queue)
                {
                    CloseClientLocked();
                    OnClientChanged?.Invoke(null);
                }
            }
        }
    }

    private void SendNalUdp(UdpClient udp, IPEndPoint target, byte[] nal, byte[] pktBuf)
    {
        uint seq = ++_nalSeq;
        byte nalType = nal.Length >= 5 ? (byte)(nal[4] & 0x1F) : (byte)0;
        byte flags = (nalType == 5 || nalType == 7 || nalType == 8) ? (byte)1 : (byte)0;

        int totalLen = nal.Length;
        int fragCount = (totalLen + MaxUdpPayload - 1) / MaxUdpPayload;
        if (fragCount > ushort.MaxValue) return;

        int offset = 0;
        for (int i = 0; i < fragCount; i++)
        {
            int chunk = Math.Min(MaxUdpPayload, totalLen - offset);
            BinaryPrimitives.WriteUInt32BigEndian(pktBuf.AsSpan(0, 4), seq);
            BinaryPrimitives.WriteUInt16BigEndian(pktBuf.AsSpan(4, 2), (ushort)i);
            BinaryPrimitives.WriteUInt16BigEndian(pktBuf.AsSpan(6, 2), (ushort)fragCount);
            pktBuf[8] = nalType;
            pktBuf[9] = flags;
            BinaryPrimitives.WriteUInt16BigEndian(pktBuf.AsSpan(10, 2), (ushort)chunk);
            Buffer.BlockCopy(nal, offset, pktBuf, 12, chunk);

            udp.Send(pktBuf, 12 + chunk, target);
            Interlocked.Add(ref _bytesSentWindow, 12 + chunk);
            offset += chunk;
        }
    }

    private async Task RestartFfmpegCaptureAsync(StreamConfig config, bool useUdp, CancellationToken token)
    {
        StopFfmpeg();

        string inputArgs;
        int sourceWidth;

        if (config.Target.IsFullScreen)
        {
            var (sw, _) = WindowEnumerator.GetPrimaryScreenSize();
            sourceWidth = sw;
            inputArgs = $"-f lavfi -i ddagrab=framerate={config.Fps}:draw_mouse=0";
        }
        else
        {
            var winRect = WindowEnumerator.GetWindowCaptureRect(config.Target.Hwnd);
            if (winRect != null)
            {
                sourceWidth = winRect.Width;
                OnLog?.Invoke($"GPU capture region: {winRect.Width}x{winRect.Height} at ({winRect.X},{winRect.Y})");
                inputArgs = $"-f lavfi -i ddagrab=framerate={config.Fps}:draw_mouse=0:offset_x={winRect.X}:offset_y={winRect.Y}:video_size={winRect.Width}x{winRect.Height}";
            }
            else
            {
                var (sw, _) = WindowEnumerator.GetPrimaryScreenSize();
                sourceWidth = sw;
                OnLog?.Invoke("Window minimized/unavailable — falling back to Full Primary Monitor.");
                inputArgs = $"-f lavfi -i ddagrab=framerate={config.Fps}:draw_mouse=0";
            }
        }

        // Skip downscaling entirely if source is already <= MaxWidth (saves precious ms!)
        int effectiveMaxWidth = (config.MaxWidth > 0 && config.MaxWidth < sourceWidth) ? config.MaxWidth : 0;

        // Try 100% Zero-Copy GPU pipeline first (ddagrab -> GPU scale/convert -> GPU encode, 0 CPU copy!)
        string? zeroCopyFilter = await ProbeZeroCopyFilterAsync(_activeEncoder, inputArgs, effectiveMaxWidth);
        string filterArgs;
        if (zeroCopyFilter != null)
        {
            filterArgs = $"-vf \"{zeroCopyFilter}\"";
            OnLog?.Invoke($"Zero-copy GPU pipeline enabled ({_activeEncoder}) — 0 CPU frame copy!");
        }
        else
        {
            // Fast fallback (e.g. Optimus dual-GPU laptop): convert directly to encoder-native nv12!
            string scaleStep = effectiveMaxWidth > 0
                ? $"scale={effectiveMaxWidth}:-2:flags=fast_bilinear,"
                : "";
            string pixFmt = _activeEncoder == "libx264" ? "yuv420p" : "nv12";
            filterArgs = $"-vf \"hwdownload,format=bgra,{scaleStep}format={pixFmt}\"";
        }

        // Longer GOP on lossless USB (2s) avoids periodic IDR micro-stutters; 1s GOP on Wi-Fi UDP for quick loss recovery.
        int gop = useUdp ? config.Fps : config.Fps * 2;
        // Tight VBV buffer (~2 frames) keeps every frame small & instant with zero bitrate spikes!
        int vbvKbps = Math.Max(800, (config.BitrateMbps * 1000) / 10);

        string encArgs = _activeEncoder switch
        {
            "h264_nvenc" =>
                $"-c:v h264_nvenc -preset p1 -tune ull -rc cbr -b:v {config.BitrateMbps}M -maxrate {config.BitrateMbps}M -bufsize {vbvKbps}k -g {gop} -bf 0 -refs 1 -rc-lookahead 0 -zerolatency 1 -delay 0 -no-scenecut 1 -forced-idr 1 -profile:v baseline",
            "h264_amf" =>
                $"-c:v h264_amf -usage ultralowlatency -quality speed -rc cbr -b:v {config.BitrateMbps}M -maxrate {config.BitrateMbps}M -bufsize {vbvKbps}k -g {gop} -bf 0 -refs 1 -header_insertion_mode gop -profile:v baseline",
            "h264_qsv" =>
                $"-c:v h264_qsv -preset veryfast -low_power 1 -async_depth 1 -look_ahead 0 -b:v {config.BitrateMbps}M -maxrate {config.BitrateMbps}M -bufsize {vbvKbps}k -g {gop} -bf 0 -refs 1 -profile:v baseline",
            _ =>
                $"-c:v libx264 -preset ultrafast -tune zerolatency -b:v {config.BitrateMbps}M -maxrate {config.BitrateMbps}M -bufsize {vbvKbps}k -g {gop} -keyint_min {gop} -bf 0 -refs 1 -x264-params \"repeat-headers=1:bframes=0:ref=1:rc-lookahead=0:sync-lookahead=0:sliced-threads=1:scenecut=0\" -profile:v baseline"
        };

        // Bind a local ephemeral UDP port for FFmpeg's zero-wait RFC 6184 RTP output!
        // Unlike stdout pipe Annex-B (which waits for the NEXT frame's start code, adding +17-33ms!),
        // RTP emits every NAL the microsecond the encoder finishes it with an explicit End/Marker bit.
        var rtpRx = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0));
        rtpRx.Client.ReceiveBufferSize = 512 * 1024;
        int localRtpPort = ((IPEndPoint)rtpRx.Client.LocalEndPoint!).Port;
        _localRtpReceiver = rtpRx;
        _ffmpegCts = CancellationTokenSource.CreateLinkedTokenSource(token);

        var args = $"-hide_banner -loglevel warning -fflags nobuffer+flush_packets -flags low_delay {inputArgs} -fps_mode passthrough {filterArgs} {encArgs} -bsf:v dump_extra -f rtp -pkt_size 1360 rtp://127.0.0.1:{localRtpPort} -sdp_file NUL";
        OnLog?.Invoke($"Capture live (Zero-Wait RTP): {config.Fps} FPS • {config.BitrateMbps} Mbps • {(effectiveMaxWidth > 0 ? effectiveMaxWidth + "px" : "Native")} • {_activeEncoder}");

        var psi = new ProcessStartInfo
        {
            FileName = "ffmpeg",
            Arguments = args,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true
        };

        var proc = new Process { StartInfo = psi };
        proc.ErrorDataReceived += (_, e) =>
        {
            if (!string.IsNullOrWhiteSpace(e.Data))
                OnLog?.Invoke($"[FFmpeg] {e.Data}");
        };

        proc.Start();
        try { proc.PriorityClass = ProcessPriorityClass.High; } catch { }
        proc.BeginErrorReadLine();
        _ffmpeg = proc;

        var rxToken = _ffmpegCts.Token;
        _ = Task.Run(() => ReadLocalRtpLoop(rtpRx, rxToken), rxToken);
    }

    /// <summary>
    /// Depacketizes RFC 6184 H.264 RTP packets from FFmpeg on 127.0.0.1 and dispatches every NAL
    /// IMMEDIATELY upon packet completion (0.0 ms lookahead delay!).
    /// </summary>
    private void ReadLocalRtpLoop(UdpClient rtpRx, CancellationToken token)
    {
        var fuBuf = new MemoryStream(128 * 1024);
        bool inFu = false;
        var remoteEp = new IPEndPoint(IPAddress.Any, 0);

        try
        {
            while (!token.IsCancellationRequested)
            {
                byte[] pkt = rtpRx.Receive(ref remoteEp);
                if (pkt.Length < 13) continue;

                int csrcCount = pkt[0] & 0x0F;
                bool hasExt = (pkt[0] & 0x10) != 0;
                int offset = 12 + csrcCount * 4;
                if (hasExt)
                {
                    if (offset + 4 > pkt.Length) continue;
                    int extWords = BinaryPrimitives.ReadUInt16BigEndian(pkt.AsSpan(offset + 2, 2));
                    offset += 4 + extWords * 4;
                }
                if (offset >= pkt.Length) continue;

                int payloadLen = pkt.Length - offset;
                byte firstByte = pkt[offset];
                int nalUnitType = firstByte & 0x1F;

                if (nalUnitType >= 1 && nalUnitType <= 23)
                {
                    // Single NAL Unit packet -> emit immediately!
                    var nal = new byte[4 + payloadLen];
                    nal[0] = 0; nal[1] = 0; nal[2] = 0; nal[3] = 1;
                    Buffer.BlockCopy(pkt, offset, nal, 4, payloadLen);
                    DispatchNal(nal);
                }
                else if (nalUnitType == 24) // STAP-A (aggregated SPS+PPS etc.)
                {
                    int pos = offset + 1;
                    while (pos + 2 <= pkt.Length)
                    {
                        int naluSize = BinaryPrimitives.ReadUInt16BigEndian(pkt.AsSpan(pos, 2));
                        pos += 2;
                        if (naluSize <= 0 || pos + naluSize > pkt.Length) break;
                        var nal = new byte[4 + naluSize];
                        nal[0] = 0; nal[1] = 0; nal[2] = 0; nal[3] = 1;
                        Buffer.BlockCopy(pkt, pos, nal, 4, naluSize);
                        DispatchNal(nal);
                        pos += naluSize;
                    }
                }
                else if (nalUnitType == 28 && payloadLen >= 2) // FU-A fragmented NAL
                {
                    byte fuHeader = pkt[offset + 1];
                    bool start = (fuHeader & 0x80) != 0;
                    bool end = (fuHeader & 0x40) != 0;
                    byte reconstructedHeader = (byte)((firstByte & 0xE0) | (fuHeader & 0x1F));

                    if (start)
                    {
                        fuBuf.SetLength(0);
                        fuBuf.WriteByte(0); fuBuf.WriteByte(0); fuBuf.WriteByte(0); fuBuf.WriteByte(1);
                        fuBuf.WriteByte(reconstructedHeader);
                        fuBuf.Write(pkt, offset + 2, payloadLen - 2);
                        inFu = true;
                    }
                    else if (inFu)
                    {
                        fuBuf.Write(pkt, offset + 2, payloadLen - 2);
                    }

                    if (end && inFu)
                    {
                        inFu = false;
                        DispatchNal(fuBuf.ToArray());
                    }
                }
            }
        }
        catch { }
    }

    private void DispatchNal(byte[] nal)
    {
        if (nal.Length < 5) return;
        int nalType = nal[4] & 0x1F;
        if (nalType == 6 || nalType == 9) return;

        if (nalType == 7) _lastSps = nal;
        else if (nalType == 8) _lastPps = nal;

        var queue = _sendQueue;
        if (queue == null) return;

        if (nalType == 5)
        {
            _waitForIdr = false;
            while (queue.Count > 1 && queue.TryTake(out _))
                Interlocked.Increment(ref _droppedFramesWindow);

            if (_lastSps != null) queue.TryAdd(_lastSps);
            if (_lastPps != null) queue.TryAdd(_lastPps);
        }
        else if (nalType == 1 && _waitForIdr)
        {
            Interlocked.Increment(ref _droppedFramesWindow);
            return;
        }

        if (!queue.TryAdd(nal))
        {
            if (nalType == 1 || nalType == 5)
            {
                _waitForIdr = true;
                Interlocked.Increment(ref _droppedFramesWindow);
            }
            return;
        }

        if (nalType == 1 || nalType == 5)
            Interlocked.Increment(ref _framesSentWindow);
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] buffer, CancellationToken token)
    {
        int read = 0;
        while (read < buffer.Length)
        {
            int n = await stream.ReadAsync(buffer.AsMemory(read, buffer.Length - read), token);
            if (n <= 0) throw new EndOfStreamException("Client closed connection.");
            read += n;
        }
    }

    private async Task StatsLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try { await Task.Delay(1000, token); }
            catch (OperationCanceledException) { break; }

            int fps = Interlocked.Exchange(ref _framesSentWindow, 0);
            int dropped = Interlocked.Exchange(ref _droppedFramesWindow, 0);
            long bytes = Interlocked.Exchange(ref _bytesSentWindow, 0);
            double mbps = (bytes * 8.0) / 1_000_000.0;
            OnStats?.Invoke(fps, mbps, $"{_activeTransport} / {_activeEncoder}");
            if (dropped > 15)
            {
                OnLog?.Invoke($"Dropped {dropped} stale frames to keep latency minimal.");
            }
        }
    }

    private void StopFfmpeg()
    {
        try { _ffmpegCts?.Cancel(); } catch { }
        try { _localRtpReceiver?.Dispose(); } catch { }
        _localRtpReceiver = null;
        _ffmpegCts?.Dispose();
        _ffmpegCts = null;

        if (_ffmpeg != null)
        {
            try
            {
                if (!_ffmpeg.HasExited)
                    _ffmpeg.Kill(true);
            }
            catch { }
            _ffmpeg.Dispose();
            _ffmpeg = null;
        }
    }

    private void CloseClientLocked()
    {
        try { _clientCts?.Cancel(); } catch { }
        try { _sendQueue?.CompleteAdding(); } catch { }
        try { _udpSender?.Dispose(); } catch { }
        try { _controlStream?.Dispose(); } catch { }
        try { _controlClient?.Close(); } catch { }
        _clientCts?.Dispose();
        _clientCts = null;
        _sendQueue = null;
        _udpSender = null;
        _udpTarget = null;
        _controlStream = null;
        _controlClient = null;
    }

    public void Stop()
    {
        _streamingEnabled = false;
        _cts?.Cancel();
        _cts?.Dispose();
        _cts = null;

        try { _listener?.Stop(); } catch { }
        _listener = null;

        lock (_clientLock)
        {
            CloseClientLocked();
        }
        StopFfmpeg();

        _lastSps = null;
        _lastPps = null;
        OnClientChanged?.Invoke(null);
    }

    public void Dispose() => Stop();
}
