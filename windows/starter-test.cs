using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;

// The starter's own parts, checked without installing anything (starter-test.ps1).
static class Test
{
    static int failed;
    static void Check(string what, bool holds) { Console.WriteLine((holds ? "ok: " : "FAILED: ") + what); if (!holds) failed++; }

    // A program that prints LINES, as RollingLog reads one: whether all of it was read.
    static bool Prints(RollingLog log, int lines)
    {
        using (Process cmd = Process.Start(new ProcessStartInfo("cmd.exe", "/d /c for /l %i in (1,1," + lines + ") do @echo " + new string('x', 200)) { UseShellExecute = false, RedirectStandardOutput = true, CreateNoWindow = true }))
        {
            log.Keep(cmd.StandardOutput.BaseStream);
            if (cmd.WaitForExit(60000)) return true;
            cmd.Kill();
            return false;
        }
    }

    static int Main(string[] args)
    {
        string path = Path.Combine(args[0], "logs", "a.log");
        using (RollingLog log = new RollingLog(path))
        {
            Check("a program's output is read", Prints(log, 12000));
            Check("and kept small", new FileInfo(path).Length <= 1 << 20 && File.Exists(path + ".1") && File.Exists(path + ".2"));
            // An older one open in something that won't share it, which stopped everything for good once.
            using (new FileStream(path + ".1", FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                Check("it's read on with an older log held open", Prints(log, 12000));
                Check("and still kept small", new FileInfo(path).Length <= 1 << 20);
            }
            using (new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                Check("and with this one held open too", Prints(log, 12000));
            log.Say("After.");
        }
        Check("and written again after", File.ReadAllText(path).Contains("[starter] After."));

        foreach (IPAddress address in new[] { IPAddress.Loopback, IPAddress.Any, IPAddress.IPv6Any })
        {
            TcpListener listener = new TcpListener(address, 0);
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            var pids = Native.Listening(port);
            Check("who listens on " + address + " is known", pids.Count == 1 && pids.Single() == Process.GetCurrentProcess().Id);
            listener.Stop();
            Check("and that nobody does", Native.Listening(port).Count == 0);
        }
        // In a thread of its own, as a lock is a thread's.
        Settings mine = Settings.For(args[0], "<starter><id>RelayarrStarterTest</id></starter>");
        using (MoveLock held = MoveLock.Take(mine, 0))
        {
            bool second = true;
            Thread other = new Thread(() => second = MoveLock.Free(mine));
            other.Start(); other.Join();
            Check("the move's lock is one's at a time", held != null && !second);
        }
        Thread ends = new Thread(() => MoveLock.Take(mine, 0));
        ends.Start(); ends.Join();
        Check("and free again once its holder has ended", MoveLock.Free(mine));
        Check("whose process it is is known", Native.SidRunning(Process.GetCurrentProcess().Id) == System.Security.Principal.WindowsIdentity.GetCurrent().User.Value);

        // The same program on a port, as what each install makes of it: theirs, or only something else with the port.
        string settingsFile = Path.Combine(args[0], "a.env");
        string xml = "<starter><id>RelayarrStarterTest</id><port>1</port><healthfield>versionCode</healthfield><settingsfile>" + settingsFile + "</settingsfile></starter>";
        Settings here = Settings.For(args[0], xml), elsewhere = Settings.For(Path.Combine(args[0], "other"), xml);
        TcpListener web = new TcpListener(IPAddress.Loopback, 0);
        web.Start();
        File.WriteAllText(settingsFile, "PORT=" + ((IPEndPoint)web.LocalEndpoint).Port);
        string says = "starting";
        Thread answers = new Thread(() => { try { while (true) using (TcpClient client = web.AcceptTcpClient()) using (NetworkStream to = client.GetStream())
        {
            to.ReadTimeout = 500;
            try { to.Read(new byte[4096], 0, 4096); } catch (IOException) { continue; } // only looked whether it's there
            byte[] answer = System.Text.Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Length: " + says.Length + "\r\nConnection: close\r\n\r\n" + says);
            to.Write(answer, 0, answer.Length);
        } } catch (SocketException) { } }); // stopped
        answers.IsBackground = true;
        answers.Start();
        Check("its own program has its port, though it's still starting", Runner.PortTaken(here) == 0 && !Runner.Answers(here));
        Check("and another program has someone else's", Runner.PortTaken(elsewhere) == 1);
        says = "{\"versionCode\":1}";
        Check("its own answers", Runner.Answers(here));
        Check("and one that isn't its own is someone else's", Runner.PortTaken(elsewhere) == 2 && !Runner.Answers(elsewhere));
        web.Stop();
        Check("and nothing has it once it's gone", Runner.PortTaken(elsewhere) == 0);

        // As Relayarr reads them (EnvFile).
        foreach (string line in new[] { "PORT=8820", "PORT = 8820", "  PORT=8820  ", "PORT=\"8820\"", "PORT=3000\nPORT = 8820" })
        {
            File.WriteAllText(settingsFile, "# PORT=1\nRELAY_PORT=2\n" + line + "\n");
            Check("the port is read from " + line.Replace("\n", ", "), here.Port == 8820);
        }
        File.WriteAllText(settingsFile, "#PORT=8820\nport=8820\n");
        Check("and the usual one where none is set", here.Port == 1);
        Check("a folder is read the same", Settings.Named(new[] { " RELAYARR_MEDIA = \"C:\\a = b\" " }, "RELAYARR_MEDIA") == "C:\\a = b");

        string env = Path.Combine(args[0], "b.env");
        File.WriteAllLines(env, new[] { "# A_PORT=1", "PORT=2", "A_PORT = \"8123\" ", "A_HOST=192.0.2.7" }, new System.Text.UTF8Encoding(true));
        Settings named = Settings.For(args[0], "<starter><id>A</id><port name=\"A_PORT\">8789</port><host name=\"A_HOST\"/><settingsfile>" + env + "</settingsfile></starter>");
        Check("its port and address are its own settings', however they're written", named.Port == 8123 && named.Page == "http://192.0.2.7:8123/");
        File.WriteAllText(env, "A_HOST=0.0.0.0");
        Check("else what it has for everyone", named.Page == "http://localhost:8789/" && named.Host == "127.0.0.1");
        return failed;
    }
}
