using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

// Runs the program while its person is signed in: no window, started again when it ends, asked to stop when they sign
// out or the PC shuts down, or when stop (Setup's, an update's) says so.
static class Runner
{
    static readonly TimeSpan StopWithin = TimeSpan.FromSeconds(40); // the launcher gives the server 25 s
    static readonly string[] Kept = { "PATH", "TEMP", "TMP" };
    static readonly ManualResetEvent ended = new ManualResetEvent(false);

    public static int Run(Settings settings)
    {
        if (Journal.Held(settings)) return 0;
        // One for each person, whatever asked for another: the task's five-minute look finds it running and leaves it. Setup
        // holds it too while it puts files in place, and lets go however it ends.
        using (Mutex only = new Mutex(false, settings.Lock))
        {
            try { if (!only.WaitOne(0)) return 0; } catch (AbandonedMutexException) { }
            using (EventWaitHandle stop = new EventWaitHandle(false, EventResetMode.ManualReset, settings.StopEvent))
            using (EventWaitHandle failing = new EventWaitHandle(false, EventResetMode.ManualReset, settings.FailingEvent))
            {
                stop.Reset();
                failing.Reset();
                // Before the programs Windows ends with no warning (the launcher and the server have no window to be told through).
                Native.SetProcessShutdownParameters(0x3F0, 0);
                Thread window = new Thread(() => { using (new HiddenWindow(stop, settings.Saving, settings.KeepsAwake)) Application.Run(); });
                window.SetApartmentState(ApartmentState.STA);
                window.IsBackground = true;
                window.Start();
                try { KeepRunning(settings, stop, failing); } finally { ended.Set(); only.ReleaseMutex(); }
            }
        }
        return 0;
    }

    static DateTime repairNext;
    static TimeSpan repairWait = TimeSpan.FromSeconds(30);

    // An update that was cut off left its files half replaced: it's made again, which stops this one. Asked for again while
    // they're still like that, as it needs the network, which may not be up as they sign in: in half a minute, then
    // twice as long each time, to an hour.
    static void Repair(Settings settings)
    {
        if (!File.Exists(settings.Installing) || DateTime.UtcNow < repairNext) return;
        Tasks.Update(settings);
        repairNext = DateTime.UtcNow + repairWait;
        repairWait = TimeSpan.FromSeconds(Math.Min(3600, repairWait.TotalSeconds * 2));
    }

    static void KeepRunning(Settings settings, WaitHandle stop, EventWaitHandle failing)
    {
        using (RollingLog log = new RollingLog(Path.Combine(settings.Logs, settings.Id.ToLowerInvariant() + ".log")))
        {
            bool quickly = true;
            while (true)
            {
                Repair(settings);
                DateTime started = DateTime.UtcNow;
                int code = -1;
                try
                {
                    using (Process program = Start(settings, log))
                    using (ManualResetEvent exited = new ManualResetEvent(false))
                    {
                        program.Exited += delegate { exited.Set(); };
                        program.EnableRaisingEvents = true;
                        if (program.HasExited) exited.Set();
                        int which;
                        while ((which = WaitHandle.WaitAny(new WaitHandle[] { stop, exited }, 60000)) == WaitHandle.WaitTimeout) Repair(settings);
                        if (which == 0)
                        {
                            log.Say("Asked to stop.");
                            Stop(program, log);
                            return;
                        }
                        code = program.ExitCode;
                    }
                }
                catch (System.ComponentModel.Win32Exception e) { log.Say("Couldn't start it: " + e.Message); }
                // At once the first time, then each minute while it keeps ending.
                if (DateTime.UtcNow - started > TimeSpan.FromMinutes(10)) { quickly = true; failing.Reset(); }
                TimeSpan wait = TimeSpan.FromSeconds(quickly ? 5 : 60);
                Taken taken = PortTaken(settings);
                if (taken != null) log.Say("Port " + taken.Port + " is taken: " + (taken.Kind == Taken.ByWindows ? "Windows is holding it." : (taken.By ?? "another program") + " is using it."));
                if (!quickly) failing.Set();
                quickly = false;
                log.Say("It ended (" + code + "). Starting it again in " + wait.TotalSeconds + " s.");
                if (stop.WaitOne(wait)) return;
            }
        }
    }

    static Process Start(Settings settings, RollingLog log)
    {
        ProcessStartInfo info = new ProcessStartInfo(settings.Executable, settings.Arguments);
        info.WorkingDirectory = settings.WorkingDirectory;
        info.UseShellExecute = false;
        info.CreateNoWindow = true; // a console of its own, never shown, which Ctrl+C is sent through
        info.RedirectStandardOutput = true;
        info.RedirectStandardError = true;
        // What they set for their own work (a PORT, a key of their own) isn't for this: only the PC's environment is, as the
        // service had it, and where they find programs.
        using (RegistryKey theirs = Registry.CurrentUser.OpenSubKey("Environment"))
            foreach (string name in theirs == null ? new string[0] : theirs.GetValueNames())
            {
                if (Kept.Contains(name, StringComparer.OrdinalIgnoreCase)) continue;
                string machines = Environment.GetEnvironmentVariable(name, EnvironmentVariableTarget.Machine);
                if (machines == null) info.EnvironmentVariables.Remove(name);
                else info.EnvironmentVariables[name] = Environment.ExpandEnvironmentVariables(machines); // theirs is over it
            }
        foreach (var pair in settings.Env) info.EnvironmentVariables[pair.Key] = pair.Value;
        Process program = Process.Start(info);
        log.Keep(program.StandardOutput.BaseStream);
        log.Keep(program.StandardError.BaseStream);
        return program;
    }

    // Ctrl+C, as a service wrapper stops a console program: the launcher asks the server to stop and waits for it.
    static void Stop(Process program, RollingLog log)
    {
        Native.FreeConsole();
        if (Native.AttachConsole(program.Id))
        {
            Native.SetConsoleCtrlHandler(IntPtr.Zero, true); // not this one
            Native.GenerateConsoleCtrlEvent(0, 0);
            Native.FreeConsole();
        }
        if (program.WaitForExit((int)StopWithin.TotalMilliseconds)) { log.Say("Stopped."); return; }
        log.Say("It didn't stop in time, so it's ended.");
        try { program.Kill(); } catch (InvalidOperationException) { } // its own programs end once it's gone
    }

    // Asks the one running to stop and waits until it has; true once none is.
    public static bool StopRunning(Settings settings)
    {
        EventWaitHandle stop;
        if (EventWaitHandle.TryOpenExisting(settings.StopEvent, out stop)) using (stop) stop.Set();
        bool stopped = WaitUntilStopped(settings, StopWithin + TimeSpan.FromSeconds(10));
        EndLeftovers(settings);
        return stopped;
    }

    static bool WaitUntilStopped(Settings settings, TimeSpan wait)
    {
        Mutex only;
        if (!Mutex.TryOpenExisting(settings.Lock, out only)) return true;
        using (only)
        {
            try { if (!only.WaitOne(wait)) return false; } catch (AbandonedMutexException) { }
            only.ReleaseMutex();
            return true;
        }
    }

    // Anything still running from this install (a crash's leftovers) would hold its files and the port.
    public static void EndLeftovers(Settings settings) { EndLeftovers(settings.Base); }

    public static void EndLeftovers(string program)
    {
        string runtime = Path.Combine(program, "runtime") + "\\";
        foreach (Process process in Process.GetProcesses())
        {
            try
            {
                if (!process.MainModule.FileName.StartsWith(runtime, StringComparison.OrdinalIgnoreCase)) continue;
                process.Kill();
                process.WaitForExit(5000);
            }
            catch (System.ComponentModel.Win32Exception) { } // another person's, or Windows' own
            catch (InvalidOperationException) { } // gone meanwhile
            finally { process.Dispose(); }
        }
    }

    public static bool AnyFrom(string program)
    {
        bool any = false;
        foreach (Process process in Process.GetProcesses()) using (process) any = any || IsFrom(program, process.Id);
        return any;
    }

    public static bool Healthy(Settings settings) { return Healthy(settings, settings.Host, settings.Port); }
    public static bool Healthy(Settings settings, string host, int port)
    {
        try
        {
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create("http://" + host + ":" + port + "/health");
            request.Proxy = null;
            request.Timeout = request.ReadWriteTimeout = 3000; // for each read
            using (WebResponse response = request.GetResponse())
            using (StreamReader reader = new StreamReader(response.GetResponseStream()))
            {
                // Another program's answer may be as long as it likes, or never end.
                Stopwatch took = Stopwatch.StartNew();
                StringBuilder said = new StringBuilder();
                char[] some = new char[4096];
                int read;
                while ((read = reader.Read(some, 0, some.Length)) > 0)
                {
                    said.Append(some, 0, read);
                    if (said.Length < 65536 && took.Elapsed.TotalSeconds < 5) continue;
                    request.Abort(); // or closing it reads on
                    return false;
                }
                return said.ToString().Contains("\"" + settings.HealthField + "\"");
            }
        }
        catch (WebException) { return false; }
        catch (IOException) { return false; }
    }

    // Whether it's this install's own program that answers, and nothing else has the port beside it, where it listens.
    public static bool Answers(Settings settings)
    {
        var listening = Native.Listening(settings.Port, settings.Only);
        return listening.Count > 0 && listening.All(pid => IsFrom(settings.Base, pid)) && Healthy(settings);
    }

    public static bool IsFrom(string program, int pid)
    {
        try { using (Process process = Process.GetProcessById(pid)) return process.MainModule.FileName.StartsWith(program + "\\", StringComparison.OrdinalIgnoreCase); }
        catch (System.ComponentModel.Win32Exception) { return false; } // another person's, or Windows' own
        catch (ArgumentException) { return false; } // gone meanwhile
        catch (InvalidOperationException) { return false; }
    }

    public static bool WaitUntil(Func<bool> holds, int seconds)
    {
        Stopwatch waited = Stopwatch.StartNew();
        while (!holds())
        {
            if (waited.Elapsed.TotalSeconds > seconds) return false;
            Thread.Sleep(500);
        }
        return true;
    }

    // Waits until it answers: false once it has ended each time it was started, or hasn't answered in time.
    public static bool WaitUntilAnswers(Settings settings)
    {
        bool answers = false;
        WaitUntil(() => (answers = Answers(settings)) || Failing(settings), settings.StartWithin);
        return answers;
    }

    static bool Failing(Settings settings)
    {
        EventWaitHandle failing;
        if (!EventWaitHandle.TryOpenExisting(settings.FailingEvent, out failing)) return false;
        using (failing) return failing.WaitOne(0);
    }

    // The first port it can't start without that it can't have, and why. Null when they're all free or its own, though it may
    // still be starting.
    public static Taken PortTaken(Settings settings)
    {
        IPAddress only = settings.Only;
        foreach (int port in settings.Ports)
        {
            var there = Native.Listening(port, only);
            if (there.Count > 0 && there.All(pid => IsFrom(settings.Base, pid)) || Opens(only, port)) continue;
            var listening = Native.Listening(port);
            if (listening.Count == 0) return new Taken(port, Taken.ByWindows, null);
            if (port == settings.Port && Healthy(settings)) return new Taken(port, Taken.BySomeoneElses, null);
            return new Taken(port, Taken.ByAProgram, listening.Where(pid => !IsFrom(settings.Base, pid)).Select(Native.ProgramOf).FirstOrDefault(name => name != null));
        }
        return null;
    }

    // Whether a program could listen on PORT at every address, or at ONLY where that isn't null, with nobody else there.
    // Windows refuses a port it has set aside for something of its own, though nothing listens on it.
    public static bool Opens(IPAddress only, int port)
    {
        if (only != null) return Binds(only, port);
        return Binds(IPAddress.Any, port) && Binds(IPAddress.Loopback, port)
            && (!Socket.OSSupportsIPv6 || Binds(IPAddress.IPv6Any, port) && Binds(IPAddress.IPv6Loopback, port));
    }

    static bool Binds(IPAddress address, int port)
    {
        try
        {
            using (Socket socket = new Socket(address.AddressFamily, SocketType.Stream, ProtocolType.Tcp))
            {
                socket.ExclusiveAddressUse = true;
                socket.Bind(new IPEndPoint(address, port));
                return true;
            }
        }
        // Only what says something has it: an address that isn't there yet is no one's port.
        catch (SocketException e) { return e.SocketErrorCode != SocketError.AddressAlreadyInUse && e.SocketErrorCode != SocketError.AccessDenied; }
    }

    // This PC's address on its network, for other devices: where a packet to the outside would leave from (none is sent).
    public static string Address(Settings settings) { return settings.Host == "127.0.0.1" ? Address() : settings.Host; }
    static string Address()
    {
        try
        {
            using (Socket socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
            {
                socket.Connect("192.0.2.1", 9);
                return ((IPEndPoint)socket.LocalEndPoint).Address.ToString();
            }
        }
        catch (SocketException) { return Environment.MachineName; }
    }

    // Never shown: Windows tells a program of a sign-out or a shutdown through its windows, and waits for the answer. Only 5
    // seconds for one with nothing on screen, then it's ended, unless it has said why it needs longer. It hears of the power
    // the same way.
    sealed class HiddenWindow : NativeWindow, IDisposable
    {
        readonly EventWaitHandle stop;
        readonly string why;
        readonly bool keepsAwake;
        public HiddenWindow(EventWaitHandle stop, string why, bool keepsAwake)
        {
            this.stop = stop;
            this.why = why;
            this.keepsAwake = keepsAwake;
            CreateHandle(new CreateParams());
            if (keepsAwake) KeepAwake.Look();
        }
        protected override void WndProc(ref Message m)
        {
            if (m.Msg == 0x11) // WM_QUERYENDSESSION: go ahead
            {
                Native.ShutdownBlockReasonCreate(Handle, why);
                m.Result = new IntPtr(1);
            }
            else if (m.Msg == 0x16) // WM_ENDSESSION: it's happening, or it was called off
            {
                if (m.WParam != IntPtr.Zero) { stop.Set(); ended.WaitOne(StopWithin); }
                Native.ShutdownBlockReasonDestroy(Handle);
            }
            else
            {
                if (m.Msg == 0x218 && keepsAwake) KeepAwake.Look(); // WM_POWERBROADCAST: plugged in, unplugged, awake again
                base.WndProc(ref m);
            }
        }
        public void Dispose() { DestroyHandle(); }
    }
}

// A port that can't be had: another program has it (By: its name, where Windows tells), the same program of someone else
// on this PC, or Windows itself, with no program there.
sealed class Taken
{
    public const int ByAProgram = 1, BySomeoneElses = 2, ByWindows = 3;
    public readonly int Port, Kind;
    public readonly string By;
    public Taken(int port, int kind, string by) { Port = port; Kind = kind; By = by; }
}

// What the program prints, and what the starter does, in one file kept small: at 1 MB it's set aside (.1, .2, .3). Nothing
// that goes wrong with it may stop the program, which waits for what it prints to be read.
sealed class RollingLog : IDisposable
{
    const long Most = 1 << 20;
    readonly string path;
    FileStream file;
    bool done;

    public RollingLog(string path) { this.path = path; }

    // Until the program closes its end, whatever becomes of the writing.
    public void Keep(Stream from)
    {
        Thread thread = new Thread(() =>
        {
            byte[] buffer = new byte[8192];
            try { for (int read; (read = from.Read(buffer, 0, buffer.Length)) > 0; ) Write(buffer, read); }
            catch (IOException) { }
            catch (ObjectDisposedException) { }
        });
        thread.IsBackground = true;
        thread.Start();
    }

    public void Say(string text)
    {
        byte[] line = System.Text.Encoding.UTF8.GetBytes(DateTime.Now.ToString("s") + " [starter] " + text + Environment.NewLine);
        Write(line, line.Length);
    }

    void Write(byte[] bytes, int count)
    {
        lock (this)
        {
            if (done) return;
            try
            {
                if (file == null) Open();
                if (file.Length + count > Most) Roll();
                file.Write(bytes, 0, count);
                file.Flush();
            }
            catch (Exception e)
            {
                // A full disk, or a file something else holds: what it prints is lost, and the next line tries again.
                if (!(e is IOException || e is UnauthorizedAccessException)) throw;
                Close();
            }
        }
    }

    void Open()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path));
        file = new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete);
    }

    void Close() { if (file != null) { FileStream was = file; file = null; try { was.Dispose(); } catch (IOException) { } } }

    void Roll()
    {
        Close();
        try
        {
            File.Delete(path + ".3");
            for (int i = 2; i >= 1; i--) if (File.Exists(path + "." + i)) File.Move(path + "." + i, path + "." + (i + 1));
            File.Move(path, path + ".1");
        }
        catch (Exception e)
        {
            // An older one is open in something that won't share it: this one starts over instead, so it's still kept small.
            if (!(e is IOException || e is UnauthorizedAccessException)) throw;
            using (new FileStream(path, FileMode.Truncate, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete)) { }
        }
        Open();
    }

    public void Dispose() { lock (this) { done = true; Close(); } }
}
