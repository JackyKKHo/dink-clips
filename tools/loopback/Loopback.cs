// dink-loopback: records the audio of ONE process tree (Windows 10 2004+ process loopback) and writes it
// to stdout as raw PCM: 48000 Hz, 2 channels, signed 16-bit little-endian. Nothing else on the PC
// (Discord voice, music players, browsers) is captured.
//
// usage: dink-loopback.exe <pid>      exits when <pid> exits, when stdout is closed, or on error.
// The stream is continuous in real time: when the target plays nothing, silence is written.
// Build: tools/loopback/build.ps1 (the .NET Framework 4 csc.exe that ships with Windows).
using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

[ComImport, Guid("41D949AB-9862-444A-80F6-C261334DA5EB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IActivateAudioInterfaceCompletionHandler
{
    void ActivateCompleted(IActivateAudioInterfaceAsyncOperation op);
}

[ComImport, Guid("72A22D78-CDE4-431D-B8CC-843A71199B6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IActivateAudioInterfaceAsyncOperation
{
    void GetActivateResult(out int hr, [MarshalAs(UnmanagedType.IUnknown)] out object iface);
}

[ComImport, Guid("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IAgileObject
{
}

[ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IAudioClient
{
    [PreserveSig] int Initialize(int shareMode, uint flags, long bufferDuration, long periodicity, IntPtr format, IntPtr sessionGuid);
    [PreserveSig] int GetBufferSize(out uint frames);
    [PreserveSig] int GetStreamLatency(out long latency);
    [PreserveSig] int GetCurrentPadding(out uint padding);
    [PreserveSig] int IsFormatSupported(int shareMode, IntPtr format, out IntPtr closest);
    [PreserveSig] int GetMixFormat(out IntPtr format);
    [PreserveSig] int GetDevicePeriod(out long defaultPeriod, out long minimumPeriod);
    [PreserveSig] int Start();
    [PreserveSig] int Stop();
    [PreserveSig] int Reset();
    [PreserveSig] int SetEventHandle(IntPtr handle);
    [PreserveSig] int GetService([In] ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object service);
}

[ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IAudioCaptureClient
{
    [PreserveSig] int GetBuffer(out IntPtr data, out uint frames, out uint flags, out ulong devicePosition, out ulong qpcPosition);
    [PreserveSig] int ReleaseBuffer(uint frames);
    [PreserveSig] int GetNextPacketSize(out uint frames);
}

class ActivationHandler : IActivateAudioInterfaceCompletionHandler, IAgileObject
{
    public readonly ManualResetEvent Done = new ManualResetEvent(false);

    public void ActivateCompleted(IActivateAudioInterfaceAsyncOperation op)
    {
        Done.Set();
    }
}

static class Loopback
{
    const int RATE = 48000, CHANNELS = 2, BYTES_PER_FRAME = 4;
    const uint AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000, AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00040000,
        AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000, AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000;
    const uint AUDCLNT_BUFFERFLAGS_SILENT = 0x2;
    const ushort VT_BLOB = 65;

    [DllImport("Mmdevapi.dll", ExactSpelling = true, PreserveSig = true)]
    static extern int ActivateAudioInterfaceAsync([MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
        [MarshalAs(UnmanagedType.LPStruct)] Guid riid, IntPtr activationParams,
        IActivateAudioInterfaceCompletionHandler completionHandler, out IActivateAudioInterfaceAsyncOperation operation);

    static int Fail(string what, int hr)
    {
        Console.Error.WriteLine("error " + what + " 0x" + hr.ToString("X8"));
        return 1;
    }

    [MTAThread]
    static int Main(string[] args)
    {
        int pid;
        if (args.Length != 1 || !int.TryParse(args[0], out pid)) {
            Console.Error.WriteLine("usage: dink-loopback <pid>");
            return 2;
        }
        Process target;
        try {
            target = Process.GetProcessById(pid);
        } catch (ArgumentException) {
            return Fail("no such process", 0);
        }

        // AUDIOCLIENT_ACTIVATION_PARAMS { PROCESS_LOOPBACK, pid, INCLUDE_TARGET_PROCESS_TREE } inside a VT_BLOB PROPVARIANT
        IntPtr activation = Marshal.AllocHGlobal(12);
        Marshal.WriteInt32(activation, 0, 1);
        Marshal.WriteInt32(activation, 4, pid);
        Marshal.WriteInt32(activation, 8, 0);
        IntPtr propVariant = Marshal.AllocHGlobal(24);
        for (int i = 0; i < 24; i++) Marshal.WriteByte(propVariant, i, 0);
        Marshal.WriteInt16(propVariant, 0, (short) VT_BLOB);
        Marshal.WriteInt32(propVariant, 8, 12);
        Marshal.WriteIntPtr(propVariant, IntPtr.Size == 8 ? 16 : 12, activation);

        ActivationHandler handler = new ActivationHandler();
        IActivateAudioInterfaceAsyncOperation op;
        int hr = ActivateAudioInterfaceAsync("VAD\\Process_Loopback", typeof(IAudioClient).GUID, propVariant, handler, out op);
        if (hr != 0) return Fail("activate", hr);
        if (!handler.Done.WaitOne(5000)) return Fail("activate timeout", 0);
        int activateHr;
        object iface;
        op.GetActivateResult(out activateHr, out iface);
        if (activateHr != 0) return Fail("activate result", activateHr);
        IAudioClient client = (IAudioClient) iface;

        // WAVEFORMATEX: PCM 48 kHz stereo 16-bit (process loopback has no mix format; Windows converts for us)
        IntPtr format = Marshal.AllocHGlobal(18);
        Marshal.WriteInt16(format, 0, 1);
        Marshal.WriteInt16(format, 2, CHANNELS);
        Marshal.WriteInt32(format, 4, RATE);
        Marshal.WriteInt32(format, 8, RATE * BYTES_PER_FRAME);
        Marshal.WriteInt16(format, 12, BYTES_PER_FRAME);
        Marshal.WriteInt16(format, 14, 16);
        Marshal.WriteInt16(format, 16, 0);

        hr = client.Initialize(0, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK
            | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY, 1000000, 0, format, IntPtr.Zero);
        if (hr != 0) return Fail("initialize", hr);
        AutoResetEvent ready = new AutoResetEvent(false);
        hr = client.SetEventHandle(ready.SafeWaitHandle.DangerousGetHandle());
        if (hr != 0) return Fail("event", hr);
        Guid captureId = typeof(IAudioCaptureClient).GUID;
        object service;
        hr = client.GetService(ref captureId, out service);
        if (hr != 0) return Fail("service", hr);
        IAudioCaptureClient capture = (IAudioCaptureClient) service;
        hr = client.Start();
        if (hr != 0) return Fail("start", hr);
        Console.Error.WriteLine("ok " + RATE + " " + CHANNELS);

        Stream stdout = Console.OpenStandardOutput();
        byte[] buf = new byte[RATE * BYTES_PER_FRAME]; // 1 s
        byte[] zeros = new byte[RATE * BYTES_PER_FRAME];
        Stopwatch clock = Stopwatch.StartNew();
        long written = 0; // frames
        try {
            while (!target.HasExited) {
                ready.WaitOne(50);
                uint packet;
                while (capture.GetNextPacketSize(out packet) == 0 && packet > 0) {
                    IntPtr data;
                    uint frames, flags;
                    ulong devicePosition, qpc;
                    hr = capture.GetBuffer(out data, out frames, out flags, out devicePosition, out qpc);
                    if (hr != 0) return Fail("buffer", hr);
                    int bytes = (int) frames * BYTES_PER_FRAME;
                    if (bytes > buf.Length) buf = new byte[bytes];
                    if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0) Array.Clear(buf, 0, bytes);
                    else Marshal.Copy(data, buf, 0, bytes);
                    capture.ReleaseBuffer(frames);
                    stdout.Write(buf, 0, bytes);
                    written += frames;
                }
                // keep the stream in real time while the target is silent (loopback then delivers nothing)
                long expected = clock.ElapsedTicks * RATE / Stopwatch.Frequency;
                long behind = expected - written;
                if (behind > RATE / 20) { // more than 50 ms
                    long fill = Math.Min(behind - RATE / 50, RATE); // leave 20 ms for packets in flight
                    stdout.Write(zeros, 0, (int) fill * BYTES_PER_FRAME);
                    written += fill;
                }
                stdout.Flush();
            }
        } catch (IOException) {
            // the reader went away: normal shutdown
        } finally {
            client.Stop();
        }
        return 0;
    }
}
