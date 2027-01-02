using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;
using Microsoft.Win32.SafeHandles;

// Runs the program while its person is signed in: no window, started again when it ends, asked to stop when they sign
// out or the PC shuts down, or when stop (Setup's, an update's) says so. Its icon in the system tray (Tray.cs) is this
// process's too, and stays while they have it stopped from there.
//
// This folder is the same, byte for byte, in Couchdog, Relayarr and the connectors (shared.txt, check.py). What it
// expects of each one: expects.md.
static class Running
{
    public static readonly TimeSpan StopWithin = TimeSpan.FromSeconds(40); // longer than any of them takes to end what it runs itself
    static readonly string[] Kept = { "PATH", "TEMP", "TMP" };

    public static int Run(Settings settings)
    {
        if (!Own.MayRun(settings)) return 0;
        // One for each person, whatever asked for another: the task's five-minute look finds it running and leaves it. Setup
        // holds it too while it puts files in place, and lets go however it ends.
        using (Mutex only = new Mutex(false, settings.Lock))
        {
            try { if (!only.WaitOne(0)) return 0; } catch (AbandonedMutexException) { }
            using (ManualResetEvent ended = new ManualResetEvent(false))
            using (EventWaitHandle stop = new EventWaitHandle(false, EventResetMode.ManualReset, settings.StopEvent))
            using (Asked asked = new Asked(settings))
            {
                stop.Reset();
                // Before the programs Windows ends with no warning (the launcher and the server have no window to be told through).
                Win32.SetProcessShutdownParameters(0x3F0, 0);
                ApplicationContext until = new ApplicationContext();
                Control there = null;
                using (ManualResetEvent ready = new ManualResetEvent(false))
                {
                    Thread window = new Thread(() =>
                    {
                        using (there = new Control())
                        using (Tray tray = new Tray(settings, asked, there))
                        using (new HiddenWindow(stop, ended, settings.Saving, tray.PowerChanged, tray.Keep))
                        {
                            there.CreateControl();
                            ready.Set();
                            Application.Run(until);
                        }
                    });
                    window.SetApartmentState(ApartmentState.STA);
                    window.IsBackground = true;
                    window.Start();
                    ready.WaitOne();
                    try { KeepRunning(settings, stop, asked); }
                    finally
                    {
                        ended.Set();
                        // The icon goes with it: one whose program has only ended stays until it's pointed at.
                        there.BeginInvoke((Action)until.ExitThread);
                        window.Join(5000);
                        only.ReleaseMutex();
                    }
                }
            }
        }
        return 0;
    }

    public static void KeepRunning(Settings settings, WaitHandle stop, Asked asked)
    {
        using (RollingLog log = new RollingLog(Path.Combine(settings.Logs, settings.Id.ToLowerInvariant() + ".log")))
        {
            bool quickly = true, stopped = Stopped.Is(settings);
            int ends = 0;
            while (true)
            {
                if (stopped)
                {
                    asked.Now = Doing.Stopped;
                    if (WaitHandle.WaitAny(new[] { stop, asked.Start, asked.Again }) == 0) return;
                    asked.Stop.Reset(); // pressed twice, or it stops again as it starts
                    Stopped.Clear(settings);
                    log.Say("Asked to start.");
                    stopped = false;
                    quickly = true;
                    ends = 0;
                }
                Own.Look(settings);
                asked.Now = ends > 1 ? Doing.Failing : Doing.Starting;
                DateTime started = DateTime.UtcNow;
                int code = -1;
                try
                {
                    using (Process program = Start(settings, log))
                    using (ManualResetEvent exited = new ManualResetEvent(false))
                    {
                        // Its own handle, which is set as it ends.
                        exited.SafeWaitHandle = new SafeWaitHandle(program.Handle, false);
                        int which;
                        while ((which = WaitHandle.WaitAny(new WaitHandle[] { stop, asked.Stop, asked.Again, exited }, 60000)) == WaitHandle.WaitTimeout) Own.Look(settings);
                        if (which == 1)
                        {
                            // What asked for it to start before now is answered; from here on it's for after this.
                            asked.Start.Reset();
                            Stopped.Set(settings);
                            stopped = true;
                        }
                        if (which < 3)
                        {
                            asked.Now = Doing.Stopping;
                            log.Say(which == 2 ? "Asked to restart." : "Asked to stop.");
                            Stop(program, log);
                            if (which == 0) return;
                            asked.Again.Reset(); // pressed twice
                            ends = 0;
                            continue;
                        }
                        code = program.ExitCode;
                    }
                }
                catch (System.ComponentModel.Win32Exception e) { log.Say("Couldn't start it: " + e.Message); }
                // At once the first time, then each minute while it keeps ending.
                if (DateTime.UtcNow - started > TimeSpan.FromMinutes(10)) { quickly = true; ends = 0; }
                if (++ends > 1) asked.Now = Doing.Failing;
                TimeSpan wait = TimeSpan.FromSeconds(quickly ? 5 : 60);
                quickly = false;
                log.Say("It ended (" + code + "). Starting it again in " + wait.TotalSeconds + " s.");
                int asks = WaitHandle.WaitAny(new WaitHandle[] { stop, asked.Stop, asked.Again, asked.Start }, wait);
                if (asks == 0) return;
                if (asks == 1) { asked.Start.Reset(); asked.Again.Reset(); Stopped.Set(settings); stopped = true; }
            }
        }
    }

    // Lets one they stopped from its icon start: its process is there, so its task can't start another.
    public static void LetStart(Settings settings)
    {
        Stopped.Clear(settings);
        EventWaitHandle start;
        if (EventWaitHandle.TryOpenExisting(settings.StartEvent, out start)) using (start) start.Set();
    }

    static Process Start(Settings settings, RollingLog log)
    {
        ProcessStartInfo info = new ProcessStartInfo(settings.Executable, settings.Arguments);
        info.WorkingDirectory = settings.WorkingDirectory;
        info.UseShellExecute = false;
        info.CreateNoWindow = true; // a console of its own, never shown, which Ctrl+C is sent through
        info.RedirectStandardOutput = true;
        info.RedirectStandardError = true;
        // What they set for their own work (a PORT, a key of their own) isn't for this: only the PC's environment is, and
        // where they find programs.
        using (RegistryKey theirs = Registry.CurrentUser.OpenSubKey("Environment"))
            foreach (string name in theirs == null ? new string[0] : theirs.GetValueNames())
            {
                if (Kept.Contains(name, StringComparer.OrdinalIgnoreCase)) continue;
                string machines = Environment.GetEnvironmentVariable(name, EnvironmentVariableTarget.Machine);
                if (machines == null) info.EnvironmentVariables.Remove(name);
                else info.EnvironmentVariables[name] = Environment.ExpandEnvironmentVariables(machines); // theirs is over it
            }
        foreach (var pair in settings.Env) info.EnvironmentVariables[pair.Key] = pair.Value;
        // It takes this from here, and would never hear a Ctrl+C: not after Stop, nor where what started this had it so.
        Win32.SetConsoleCtrlHandler(IntPtr.Zero, false);
        Process program = Process.Start(info);
        log.Keep(program.StandardOutput.BaseStream);
        log.Keep(program.StandardError.BaseStream);
        return program;
    }

    // Ctrl+C, as a service wrapper stops a console program: the launcher asks the server to stop and waits for it.
    static void Stop(Process program, RollingLog log)
    {
        Win32.FreeConsole();
        Win32.SetConsoleCtrlHandler(IntPtr.Zero, true); // not this one, until it starts one again
        if (Win32.AttachConsole(program.Id))
        {
            Win32.GenerateConsoleCtrlEvent(0, 0);
            Win32.FreeConsole();
        }
        if (program.WaitForExit((int)StopWithin.TotalMilliseconds)) { log.Say("Stopped."); return; }
        log.Say("It didn't stop in time, so it's ended.");
        try { program.Kill(); } catch (InvalidOperationException) { } // its own programs end once it's gone
    }

    // Never shown: Windows tells a program of a sign-out or a shutdown through its windows, and waits for the answer. Only 5
    // seconds for one with nothing on screen, then it's ended, unless it has said why it needs longer. It hears of the power
    // the same way.
    sealed class HiddenWindow : NativeWindow, IDisposable
    {
        readonly EventWaitHandle stop, ended;
        readonly string why;
        readonly Action powerChanged, newTaskbar;
        readonly int taskbarCreated = Win32.RegisterWindowMessageW("TaskbarCreated"); // Explorer's, as it starts
        public HiddenWindow(EventWaitHandle stop, EventWaitHandle ended, string why, Action powerChanged, Action newTaskbar)
        {
            this.stop = stop;
            this.ended = ended;
            this.why = why;
            this.powerChanged = powerChanged;
            this.newTaskbar = newTaskbar;
            CreateHandle(new CreateParams());
        }
        protected override void WndProc(ref Message m)
        {
            if (m.Msg == 0x11) // WM_QUERYENDSESSION: go ahead
            {
                Win32.ShutdownBlockReasonCreate(Handle, why);
                m.Result = new IntPtr(1);
            }
            else if (m.Msg == 0x16) // WM_ENDSESSION: it's happening, or it was called off
            {
                if (m.WParam != IntPtr.Zero) { stop.Set(); ended.WaitOne(StopWithin); }
                Win32.ShutdownBlockReasonDestroy(Handle);
            }
            else
            {
                if (m.Msg == 0x218) powerChanged(); // WM_POWERBROADCAST: plugged in, unplugged, awake again
                else if (m.Msg == taskbarCreated) newTaskbar();
                base.WndProc(ref m);
            }
        }
        public void Dispose() { DestroyHandle(); }
    }
}

enum Doing { Starting, Stopping, Stopped, Failing }

// Between the icon and what runs the program: what was asked for, and what it's doing.
sealed class Asked : IDisposable
{
    public readonly AutoResetEvent Stop = new AutoResetEvent(false), Again = new AutoResetEvent(false);
    public readonly EventWaitHandle Start; // the Start menu's too, from a process of its own
    public readonly AutoResetEvent Changed = new AutoResetEvent(false);
    readonly object held = new object();
    Doing now;
    DateTime since = DateTime.UtcNow;

    public Asked(Settings settings) { Start = new EventWaitHandle(false, EventResetMode.AutoReset, settings.StartEvent); }

    public Doing Now
    {
        get { lock (held) return now; }
        set { lock (held) { now = value; since = DateTime.UtcNow; } Changed.Set(); }
    }
    public TimeSpan For { get { lock (held) return DateTime.UtcNow - since; } }

    public void Dispose() { Stop.Dispose(); Again.Dispose(); Start.Dispose(); } // not Changed, which the icon may still wait for
}

// That they stopped it, kept until they sign out (a volatile key goes with their registry): its process may be ended
// meanwhile, and its task then starts another, which stays stopped too.
static class Stopped
{
    static string Key(Settings settings) { return @"Software\" + settings.Id + "-Stopped"; }
    public static bool Is(Settings settings) { using (RegistryKey key = Registry.CurrentUser.OpenSubKey(Key(settings))) return key != null; }
    public static void Set(Settings settings) { Registry.CurrentUser.CreateSubKey(Key(settings), RegistryKeyPermissionCheck.Default, RegistryOptions.Volatile).Dispose(); }
    public static void Clear(Settings settings) { Registry.CurrentUser.DeleteSubKeyTree(Key(settings), false); }
}
