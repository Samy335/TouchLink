using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;

namespace TouchLinkHost.Services;

/// <summary>
/// Zero-dependency Windows WASAPI loopback audio capturer.
/// Captures desktop/game audio and streams 48 kHz 16-bit stereo PCM over UDP to the tablet.
/// </summary>
public sealed class AudioLoopbackStreamer : IDisposable
{
    public const int AudioPort = 27184;

    private CancellationTokenSource? _cts;
    private Thread? _thread;
    private volatile string? _targetIp;
    private volatile bool _enabled = true;

    public event Action<string>? OnLog;

    public bool Enabled
    {
        get => _enabled;
        set => _enabled = value;
    }

    public void SetTargetIp(string? ip)
    {
        _targetIp = ip;
    }

    public void Start()
    {
        Stop();
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _thread = new Thread(() => CaptureLoop(token))
        {
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal,
            Name = "TouchLink-WASAPI"
        };
        _thread.SetApartmentState(ApartmentState.MTA);
        _thread.Start();
    }

    private void CaptureLoop(CancellationToken token)
    {
        IMMDeviceEnumerator? enumerator = null;
        IMMDevice? device = null;
        IAudioClient? audioClient = null;
        IAudioCaptureClient? captureClient = null;
        IntPtr mixFormatPtr = IntPtr.Zero;

        try
        {
            enumerator = (IMMDeviceEnumerator)new MMDeviceEnumerator();
            Marshal.ThrowExceptionForHR(enumerator.GetDefaultAudioEndpoint(0 /*eRender*/, 1 /*eMultimedia*/, out device));

            var iidAudioClient = typeof(IAudioClient).GUID;
            Marshal.ThrowExceptionForHR(device.Activate(ref iidAudioClient, 0x17 /*CLSCTX_ALL*/, IntPtr.Zero, out object acObj));
            audioClient = (IAudioClient)acObj;

            Marshal.ThrowExceptionForHR(audioClient.GetMixFormat(out mixFormatPtr));
            var fmt = Marshal.PtrToStructure<WAVEFORMATEX>(mixFormatPtr);
            int sampleRate = (int)fmt.nSamplesPerSec;
            int channels = fmt.nChannels;
            int bitsPerSample = fmt.wBitsPerSample;
            bool isFloat = fmt.wFormatTag == 3 || (fmt.wFormatTag == 0xFFFE && bitsPerSample == 32);

            // 20ms buffer, AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000
            long hnsBufferDuration = 200_000;
            Guid sessionGuid = Guid.Empty;
            Marshal.ThrowExceptionForHR(audioClient.Initialize(0 /*SHARED*/, 0x00020000, hnsBufferDuration, 0, mixFormatPtr, ref sessionGuid));

            var iidCapture = typeof(IAudioCaptureClient).GUID;
            Marshal.ThrowExceptionForHR(audioClient.GetService(ref iidCapture, out object capObj));
            captureClient = (IAudioCaptureClient)capObj;

            Marshal.ThrowExceptionForHR(audioClient.Start());
            OnLog?.Invoke($"Audio loopback active ({sampleRate} Hz, {channels}ch, {(isFloat ? "float32" : "pcm16")}) -> UDP :{AudioPort}");

            using var udp = new UdpClient();
            // Output buffer: 480 frames * 2 channels * 2 bytes = 1920 bytes (~10ms at 48kHz)
            // Keep UDP packets <= 1400 bytes to avoid IP fragmentation: 320 frames = 1280 bytes (~6.6ms)
            const int maxFramesPerPacket = 320;
            var pcmOut = new byte[4 + maxFramesPerPacket * 4]; // 4-byte header (sampleRate uint16 + channels byte + flags byte) + stereo PCM16
            pcmOut[0] = (byte)((sampleRate >> 8) & 0xFF);
            pcmOut[1] = (byte)(sampleRate & 0xFF);
            pcmOut[2] = 2; // stereo
            pcmOut[3] = 1; // PCM16

            int outFramePos = 0;

            while (!token.IsCancellationRequested)
            {
                int hr = captureClient.GetNextPacketSize(out uint packetFrames);
                if (hr != 0 || packetFrames == 0)
                {
                    Thread.Sleep(4);
                    continue;
                }

                while (packetFrames > 0 && !token.IsCancellationRequested)
                {
                    hr = captureClient.GetBuffer(out IntPtr dataPtr, out uint numFrames, out uint flags, out _, out _);
                    if (hr != 0) break;

                    try
                    {
                        var ipStr = _targetIp;
                        if (_enabled && !string.IsNullOrEmpty(ipStr) && IPAddress.TryParse(ipStr, out var ip))
                        {
                            var ep = new IPEndPoint(ip, AudioPort);
                            bool silent = (flags & 0x2) != 0;

                            for (int f = 0; f < numFrames; f++)
                            {
                                short left = 0, right = 0;
                                if (!silent)
                                {
                                    if (isFloat)
                                    {
                                        unsafe
                                        {
                                            float* fp = (float*)dataPtr + (f * channels);
                                            float l = Math.Clamp(fp[0], -1f, 1f);
                                            float r = channels > 1 ? Math.Clamp(fp[1], -1f, 1f) : l;
                                            left = (short)(l * 32767f);
                                            right = (short)(r * 32767f);
                                        }
                                    }
                                    else if (bitsPerSample == 16)
                                    {
                                        unsafe
                                        {
                                            short* sp = (short*)dataPtr + (f * channels);
                                            left = sp[0];
                                            right = channels > 1 ? sp[1] : left;
                                        }
                                    }
                                }

                                int offset = 4 + outFramePos * 4;
                                pcmOut[offset] = (byte)(left & 0xFF);
                                pcmOut[offset + 1] = (byte)((left >> 8) & 0xFF);
                                pcmOut[offset + 2] = (byte)(right & 0xFF);
                                pcmOut[offset + 3] = (byte)((right >> 8) & 0xFF);
                                outFramePos++;

                                if (outFramePos >= maxFramesPerPacket)
                                {
                                    try { udp.Send(pcmOut, 4 + outFramePos * 4, ep); } catch { }
                                    outFramePos = 0;
                                }
                            }
                        }
                    }
                    finally
                    {
                        captureClient.ReleaseBuffer(numFrames);
                    }

                    captureClient.GetNextPacketSize(out packetFrames);
                }
            }

            audioClient.Stop();
        }
        catch (Exception ex)
        {
            if (!token.IsCancellationRequested)
                OnLog?.Invoke($"Audio loopback unavailable: {ex.Message}");
        }
        finally
        {
            if (mixFormatPtr != IntPtr.Zero) Marshal.FreeCoTaskMem(mixFormatPtr);
            if (captureClient != null) Marshal.ReleaseComObject(captureClient);
            if (audioClient != null) Marshal.ReleaseComObject(audioClient);
            if (device != null) Marshal.ReleaseComObject(device);
            if (enumerator != null) Marshal.ReleaseComObject(enumerator);
        }
    }

    public void Stop()
    {
        _cts?.Cancel();
        _thread?.Join(500);
        _thread = null;
        _cts?.Dispose();
        _cts = null;
    }

    public void Dispose() => Stop();

    #region WASAPI COM Interop

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    private class MMDeviceEnumerator { }

    [Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceEnumerator
    {
        int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
        int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
    }

    [Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDevice
    {
        int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
    }

    [Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClient
    {
        int Initialize(int shareMode, uint streamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, [In] ref Guid audioSessionGuid);
        int GetBufferSize(out uint pNumBufferFrames);
        int GetStreamLatency(out long phnsLatency);
        int GetCurrentPadding(out uint pNumPaddingFrames);
        int IsFormatSupported(int shareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
        int GetMixFormat(out IntPtr ppDeviceFormat);
        int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        int Start();
        int Stop();
        int Reset();
        int SetEventHandle(IntPtr eventHandle);
        int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioCaptureClient
    {
        int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        int ReleaseBuffer(uint numFramesRead);
        int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WAVEFORMATEX
    {
        public ushort wFormatTag;
        public ushort nChannels;
        public uint nSamplesPerSec;
        public uint nAvgBytesPerSec;
        public ushort nBlockAlign;
        public ushort wBitsPerSample;
        public ushort cbSize;
    }

    #endregion
}
