using System.Buffers.Binary;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;

namespace TouchLinkHost.Services;

public enum NetworkRating
{
    Poor = 0,
    Fair = 1,
    Good = 2,
    Excellent = 3
}

public sealed record NetworkTestResult(
    string TabletIp,
    string Transport,
    double MaxCleanMbps,
    double PacketLossPct,
    double AvgPingMs,
    double JitterMs,
    int RecommendedBitrateMbps,
    int RecommendedWidth,
    int RecommendedFps,
    NetworkRating Rating,
    string SummaryTip,
    DateTime TestedAt
);

public static class NetworkDiagnosticServer
{
    private const int TestPacketSize = 1360;
    private static readonly int[] UdpRampStepsMbps = { 5, 10, 20, 35, 50, 75, 100 };

    public static async Task<NetworkTestResult?> RunTestSessionAsync(
        TcpClient tcp,
        NetworkStream stream,
        Action<string> log,
        CancellationToken token)
    {
        var remoteEp = (IPEndPoint?)tcp.Client.RemoteEndPoint;
        var remoteIp = remoteEp?.Address.ToString() ?? "unknown";
        bool isLoopback = remoteEp != null && IPAddress.IsLoopback(remoteEp.Address);

        try
        {
            // Read 12-byte header tail after "TEST": udpPort (4B) + tabletW (4B) + tabletH (4B)
            var hdr = new byte[12];
            await ReadExactAsync(stream, hdr, token);
            int udpPort = BinaryPrimitives.ReadInt32BigEndian(hdr.AsSpan(0, 4));
            int tabletW = BinaryPrimitives.ReadInt32BigEndian(hdr.AsSpan(4, 4));
            int tabletH = BinaryPrimitives.ReadInt32BigEndian(hdr.AsSpan(8, 4));
            int landscapeW = Math.Clamp((Math.Max(tabletW, tabletH) / 2) * 2, 640, 2560);

            log($"[NetTest] Starting Steam-Link-style diagnostic with {remoteIp} (tablet native: {tabletW}x{tabletH})...");

            // Tell client transport mode: "TMOD" + (1=UDP, 2=TCP)
            var modeBuf = new byte[8];
            modeBuf[0] = (byte)'T'; modeBuf[1] = (byte)'M'; modeBuf[2] = (byte)'O'; modeBuf[3] = (byte)'D';
            BinaryPrimitives.WriteInt32BigEndian(modeBuf.AsSpan(4, 4), isLoopback ? 2 : 1);
            await stream.WriteAsync(modeBuf, token);
            await stream.FlushAsync(token);

            // Phase 1: 20x Ping/Pong RTT + Jitter test
            const int pingCount = 20;
            var rtts = new double[pingCount];
            var pingReq = new byte[8];
            var pingResp = new byte[8];
            pingReq[0] = (byte)'P'; pingReq[1] = (byte)'I'; pingReq[2] = (byte)'N'; pingReq[3] = (byte)'G';

            for (int i = 0; i < pingCount; i++)
            {
                BinaryPrimitives.WriteInt32BigEndian(pingReq.AsSpan(4, 4), i);
                long t0 = Stopwatch.GetTimestamp();
                await stream.WriteAsync(pingReq, token);
                await stream.FlushAsync(token);
                await ReadExactAsync(stream, pingResp, token);
                long t1 = Stopwatch.GetTimestamp();
                rtts[i] = (t1 - t0) * 1000.0 / Stopwatch.Frequency;
            }

            // Discard the first warmup ping for accurate steady-state RTT
            var steadyRtts = rtts.Skip(1).ToArray();
            double avgPing = steadyRtts.Average();
            double jitter = steadyRtts.Select(r => Math.Abs(r - avgPing)).Average();
            log($"[NetTest] Latency: {avgPing:F1} ms avg, {jitter:F1} ms jitter");

            // Phase 2: Stepped UDP Bandwidth & Packet-Loss Ramp (or TCP burst for USB)
            double maxCleanMbps = 4.0;
            double bestStepLoss = 0.0;

            if (!isLoopback && remoteEp != null && udpPort > 0 && udpPort <= 65535)
            {
                using var udp = new UdpClient();
                udp.Client.SendBufferSize = 256 * 1024;
                var udpTarget = new IPEndPoint(remoteEp.Address, udpPort);
                var pkt = new byte[TestPacketSize];
                pkt[0] = (byte)'T'; pkt[1] = (byte)'S'; pkt[2] = (byte)'T'; pkt[3] = (byte)'U';

                double highestMeasuredMbps = 0;

                for (int sIdx = 0; sIdx < UdpRampStepsMbps.Length; sIdx++)
                {
                    int targetMbps = UdpRampStepsMbps[sIdx];
                    const double stepSeconds = 0.35;
                    double bytesPerSec = targetMbps * 1_000_000.0 / 8.0;
                    int packetsToSend = Math.Max(20, (int)Math.Round((bytesPerSec * stepSeconds) / TestPacketSize));

                    // Announce step start: "STRT" + stepIdx + targetMbps + packetsToSend
                    var startMsg = new byte[16];
                    startMsg[0] = (byte)'S'; startMsg[1] = (byte)'T'; startMsg[2] = (byte)'R'; startMsg[3] = (byte)'T';
                    BinaryPrimitives.WriteInt32BigEndian(startMsg.AsSpan(4, 4), sIdx);
                    BinaryPrimitives.WriteInt32BigEndian(startMsg.AsSpan(8, 4), targetMbps);
                    BinaryPrimitives.WriteInt32BigEndian(startMsg.AsSpan(12, 4), packetsToSend);
                    await stream.WriteAsync(startMsg, token);
                    await stream.FlushAsync(token);

                    // Paced UDP burst at exact targetMbps
                    double ticksPerPacket = (Stopwatch.Frequency * stepSeconds) / packetsToSend;
                    long burstStart = Stopwatch.GetTimestamp();

                    for (int seq = 0; seq < packetsToSend; seq++)
                    {
                        token.ThrowIfCancellationRequested();
                        BinaryPrimitives.WriteInt32BigEndian(pkt.AsSpan(4, 4), sIdx);
                        BinaryPrimitives.WriteInt32BigEndian(pkt.AsSpan(8, 4), seq);
                        BinaryPrimitives.WriteInt32BigEndian(pkt.AsSpan(12, 4), packetsToSend);
                        udp.Send(pkt, pkt.Length, udpTarget);

                        long targetTick = burstStart + (long)((seq + 1) * ticksPerPacket);
                        while (Stopwatch.GetTimestamp() < targetTick)
                        {
                            long remainingTicks = targetTick - Stopwatch.GetTimestamp();
                            if (remainingTicks > Stopwatch.Frequency / 500) // > 2ms
                                Thread.Sleep(1);
                            else
                                Thread.SpinWait(20);
                        }
                    }

                    // Announce step end: "SEND" + stepIdx + targetMbps + packetsToSend
                    var endMsg = new byte[16];
                    endMsg[0] = (byte)'S'; endMsg[1] = (byte)'E'; endMsg[2] = (byte)'N'; endMsg[3] = (byte)'D';
                    BinaryPrimitives.WriteInt32BigEndian(endMsg.AsSpan(4, 4), sIdx);
                    BinaryPrimitives.WriteInt32BigEndian(endMsg.AsSpan(8, 4), targetMbps);
                    BinaryPrimitives.WriteInt32BigEndian(endMsg.AsSpan(12, 4), packetsToSend);
                    await stream.WriteAsync(endMsg, token);
                    await stream.FlushAsync(token);

                    // Wait for tablet ACK: "SACK" + rxMbpsX10 + lossPctX100
                    var sack = new byte[12];
                    await ReadExactAsync(stream, sack, token);
                    double rxMbps = BinaryPrimitives.ReadInt32BigEndian(sack.AsSpan(4, 4)) / 10.0;
                    double lossPct = BinaryPrimitives.ReadInt32BigEndian(sack.AsSpan(8, 4)) / 100.0;

                    log($"[NetTest] UDP {targetMbps,3} Mbps -> received {rxMbps:F1} Mbps, loss {lossPct:F2}%");

                    if (rxMbps > highestMeasuredMbps) highestMeasuredMbps = rxMbps;

                    if (lossPct <= 1.5 && rxMbps >= targetMbps * 0.72)
                    {
                        maxCleanMbps = rxMbps;
                        bestStepLoss = lossPct;
                    }
                    else
                    {
                        // Found saturation / packet-loss ceiling
                        if (sIdx == 0)
                        {
                            maxCleanMbps = Math.Max(2.0, rxMbps);
                            bestStepLoss = lossPct;
                        }
                        break;
                    }
                }
            }
            else
            {
                // USB Loopback TCP burst test (4 MB)
                const int totalBytes = 4 * 1024 * 1024;
                var startMsg = new byte[16];
                startMsg[0] = (byte)'T'; startMsg[1] = (byte)'B'; startMsg[2] = (byte)'S'; startMsg[3] = (byte)'T';
                BinaryPrimitives.WriteInt32BigEndian(startMsg.AsSpan(4, 4), totalBytes);
                await stream.WriteAsync(startMsg, token);

                var buf = new byte[32768];
                int rem = totalBytes;
                while (rem > 0)
                {
                    int n = Math.Min(rem, buf.Length);
                    await stream.WriteAsync(buf.AsMemory(0, n), token);
                    rem -= n;
                }
                await stream.FlushAsync(token);

                var sack = new byte[12];
                await ReadExactAsync(stream, sack, token);
                maxCleanMbps = Math.Clamp(BinaryPrimitives.ReadInt32BigEndian(sack.AsSpan(4, 4)) / 10.0, 10.0, 200.0);
                bestStepLoss = 0.0;
                log($"[NetTest] USB TCP throughput: {maxCleanMbps:F1} Mbps, 0.00% loss");
            }

            // Phase 3: Compute best low-latency configuration (Steam-Link-style)
            int recWidth;
            if (maxCleanMbps >= 20)
                recWidth = landscapeW; // Native tablet width
            else if (maxCleanMbps >= 12)
                recWidth = Math.Min(landscapeW, 1600);
            else if (maxCleanMbps >= 5)
                recWidth = Math.Min(landscapeW, 1280);
            else
                recWidth = Math.Min(landscapeW, 960);

            int recFps;
            if (maxCleanMbps >= 35 && avgPing <= 6.0 && jitter <= 3.5 && bestStepLoss < 0.5)
                recFps = 90;
            else if (maxCleanMbps >= 5 && avgPing <= 25.0)
                recFps = 60;
            else
                recFps = 30;

            int recBitrate = VideoStreamServer.ComputeOptimalAutoBitrate(maxCleanMbps, recWidth, recFps, isLoopback);

            NetworkRating rating;
            string tip;
            if (recBitrate >= 25 && avgPing <= 10.0 && bestStepLoss < 0.8)
            {
                rating = NetworkRating.Excellent;
                tip = $"Ultra-fast {(isLoopback ? "USB" : "UDP")} link! Ready for native {recWidth}p @ {recFps} FPS with {recBitrate} Mbps.";
            }
            else if (recBitrate >= 10 && avgPing <= 18.0 && bestStepLoss < 1.5)
            {
                rating = NetworkRating.Good;
                tip = $"Solid wireless link. Best balance: {recBitrate} Mbps at {recWidth}p / {recFps} FPS.";
            }
            else if (recBitrate >= 4 && bestStepLoss < 3.0)
            {
                rating = NetworkRating.Fair;
                tip = $"Moderate link (likely 2.4 GHz). Locked to {recBitrate} Mbps for zero lag; use 5 GHz hotspot or USB for higher sharpness.";
            }
            else
            {
                rating = NetworkRating.Poor;
                tip = $"High congestion or packet loss ({bestStepLoss:F1}%). Move closer to PC, switch hotspot to 5 GHz, or connect via USB.";
            }

            // Send final 36-byte report: "TRES" + 8 ints
            var resBuf = new byte[36];
            resBuf[0] = (byte)'T'; resBuf[1] = (byte)'R'; resBuf[2] = (byte)'E'; resBuf[3] = (byte)'S';
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(4, 4), (int)Math.Round(maxCleanMbps * 10));
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(8, 4), (int)Math.Round(bestStepLoss * 100));
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(12, 4), (int)Math.Round(avgPing * 10));
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(16, 4), (int)Math.Round(jitter * 10));
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(20, 4), recBitrate);
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(24, 4), recWidth);
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(28, 4), recFps);
            BinaryPrimitives.WriteInt32BigEndian(resBuf.AsSpan(32, 4), (int)rating);
            await stream.WriteAsync(resBuf, token);
            await stream.FlushAsync(token);

            var result = new NetworkTestResult(
                TabletIp: remoteIp,
                Transport: isLoopback ? "TCP (USB)" : "UDP (Wi-Fi)",
                MaxCleanMbps: maxCleanMbps,
                PacketLossPct: bestStepLoss,
                AvgPingMs: avgPing,
                JitterMs: jitter,
                RecommendedBitrateMbps: recBitrate,
                RecommendedWidth: recWidth,
                RecommendedFps: recFps,
                Rating: rating,
                SummaryTip: tip,
                TestedAt: DateTime.Now
            );

            log($"[NetTest] Done! Rating: {rating.ToString().ToUpper()} | Optimal: {recBitrate} Mbps, {recWidth}px, {recFps} FPS");
            return result;
        }
        catch (Exception ex)
        {
            log($"[NetTest] Failed: {ex.Message}");
            return null;
        }
        finally
        {
            try { tcp.Close(); } catch { }
        }
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] buffer, CancellationToken token)
    {
        int read = 0;
        while (read < buffer.Length)
        {
            int n = await stream.ReadAsync(buffer.AsMemory(read, buffer.Length - read), token);
            if (n <= 0) throw new EndOfStreamException("Connection closed during network test.");
            read += n;
        }
    }
}
