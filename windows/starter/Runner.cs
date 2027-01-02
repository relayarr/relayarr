using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

// What this install runs, seen from outside: whether it answers, who has its ports, and stopping it. Running it is
// shared\Running.cs.
static class Runner
{
    // Asks the one running to stop and waits until it has; true once none is.
    public static bool StopRunning(Settings settings)
    {
        EventWaitHandle stop;
        if (EventWaitHandle.TryOpenExisting(settings.StopEvent, out stop)) using (stop) stop.Set();
        bool stopped = WaitUntilStopped(settings, Running.StopWithin + TimeSpan.FromSeconds(10));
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
        int gone = 0;
        // Twice in a row, as it's also gone for a moment as it's started the second time.
        WaitUntil(() => (answers = Answers(settings)) || (gone = StartedAgain(settings) && !Runs(settings) ? gone + 1 : 0) > 1, settings.StartWithin);
        return answers;
    }

    // Whether what it runs is there, though it may not answer yet.
    public static bool Runs(Settings settings) { return AnyFrom(Path.Combine(settings.Base, "runtime")); }

    // Whether it has ended and been started again (Own.Look).
    static bool StartedAgain(Settings settings)
    {
        EventWaitHandle again;
        if (!EventWaitHandle.TryOpenExisting(settings.AgainEvent, out again)) return false;
        using (again) return again.WaitOne(0);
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
