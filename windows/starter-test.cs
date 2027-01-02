using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security.AccessControl;
using System.Security.Principal;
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

    // The same rules, in whatever order.
    static bool Same(string one, string other) { Func<string, string> sorted = s => string.Concat(s.Split('(').OrderBy(r => r)); return sorted(one) == sorted(other); }

    static int Kind(Settings settings) { Taken taken = Runner.PortTaken(settings); return taken == null ? 0 : taken.Kind; }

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
        Check("its own program has its port, though it's still starting", Runner.PortTaken(here) == null && !Runner.Answers(here));
        Check("and another program has someone else's", Kind(elsewhere) == Taken.ByAProgram);
        Check("which is named", Runner.PortTaken(elsewhere).By == "test.exe" && Runner.PortTaken(elsewhere).Port == elsewhere.Port);
        says = "{\"versionCode\":1}";
        Check("its own answers", Runner.Answers(here));
        Check("and one that isn't its own is someone else's", Kind(elsewhere) == Taken.BySomeoneElses && !Runner.Answers(elsewhere));
        web.Stop();
        Check("and nothing has it once it's gone", Runner.PortTaken(elsewhere) == null);
        Check("a Windows program is named as people know it", Native.ProgramOf(Process.GetProcessesByName("explorer").Select(p => p.Id).DefaultIfEmpty(-1).First()) == (Process.GetProcessesByName("explorer").Any() ? "Windows Explorer (explorer.exe)" : null));
        Check("and Windows itself isn't", Native.ProgramOf(4) == null);
        // Held with nobody listening, as Windows holds the ones it has set aside.
        using (Socket held = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp))
        {
            held.ExclusiveAddressUse = true;
            held.Bind(new IPEndPoint(IPAddress.Any, 0));
            File.WriteAllText(settingsFile, "PORT=" + ((IPEndPoint)held.LocalEndPoint).Port);
            Check("a port with no program behind it is Windows'", Kind(here) == Taken.ByWindows && Runner.PortTaken(here).By == null);
        }
        Check("and free again after", Runner.PortTaken(here) == null);

        // As Relayarr reads them (EnvFile).
        foreach (string line in new[] { "PORT=8820", "PORT = 8820", "  PORT=8820  ", "PORT=\"8820\"", "PORT=3000\nPORT = 8820" })
        {
            File.WriteAllText(settingsFile, "# PORT=1\nRELAY_PORT=2\n" + line + "\n");
            Check("the port is read from " + line.Replace("\n", ", "), here.Port == 8820);
        }
        File.WriteAllText(settingsFile, "#PORT=8820\nport=8820\n");
        Check("and the usual one where none is set", here.Port == 1);
        Check("a folder is read the same", Settings.Named(new[] { " RELAYARR_MEDIA = \"C:\\a = b\" " }, "RELAYARR_MEDIA") == "C:\\a = b");

        // The library: whoever it's opened to is beside the service, all the way in, and nothing a link leads to is touched.
        SecurityIdentifier service = Native.ServiceSid("Relayarr"), person = new SecurityIdentifier("S-1-5-80-1-2-3-4-5");
        Check("a service's account is known by its name alone", Native.ServiceSid("TrustedInstaller").Value == "S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464");
        string library = Path.Combine(args[0], "library"), elsewhere2 = Path.Combine(args[0], "elsewhere");
        foreach (string one in new[] { library, elsewhere2 })
        {
            Directory.CreateDirectory(one);
            DirectorySecurity by = Directory.GetAccessControl(one);
            by.AddAccessRule(new FileSystemAccessRule(service, FileSystemRights.Modify, InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, AccessControlType.Allow));
            Directory.SetAccessControl(one, by);
            Directory.CreateDirectory(Path.Combine(one, "tv", "A Show"));
            File.WriteAllText(Path.Combine(one, "tv", "A Show", "1.mkv"), "x");
        }
        for (int i = 0; i < 1000; i++) File.WriteAllText(Path.Combine(library, "tv", "a long enough name to need more than one answer " + i), "");
        string apart = Path.Combine(library, "apart"), link = Path.Combine(library, "link");
        File.WriteAllText(apart, "x");
        FileSecurity its = File.GetAccessControl(apart);
        its.SetAccessRuleProtection(true, false);
        its.AddAccessRule(new FileSystemAccessRule(System.Security.Principal.WindowsIdentity.GetCurrent().User, FileSystemRights.FullControl, AccessControlType.Allow));
        File.SetAccessControl(apart, its);
        using (Process junction = Process.Start(new ProcessStartInfo("cmd.exe", "/d /c mklink /j \"" + link + "\" \"" + elsewhere2 + "\" >nul") { UseShellExecute = false })) junction.WaitForExit();
        Func<string, string> sddl = at => Directory.Exists(at) ? Directory.GetAccessControl(at).GetSecurityDescriptorSddlForm(AccessControlSections.Access) : File.GetAccessControl(at).GetSecurityDescriptorSddlForm(AccessControlSections.Access);
        string apartBefore = sddl(apart), elsewhereBefore = sddl(elsewhere2);
        var said = new System.Collections.Generic.List<string>();
        var who = new System.Collections.Generic.List<SecurityIdentifier> { person };
        Library.Open(library, service, who, said.Add);
        Check("the library is opened, and says so", said.Count == 1 && said[0].Contains("can now be changed by " + person));
        string episode = Path.Combine(library, "tv", "A Show", "1.mkv");
        Check("all the way in", new[] { library, Path.Combine(library, "tv"), Path.Combine(library, "tv", "A Show"), episode, Path.Combine(library, "tv", "a long enough name to need more than one answer 999") }.All(at => sddl(at).Contains(person.Value)));
        Check("nor is a file kept apart touched", sddl(apart) == apartBefore);
        string byHand = sddl(episode), folderByHand = sddl(Path.Combine(library, "tv"));
        // Windows' own way of passing a folder's list on makes the same of them.
        using (Process icacls = Process.Start(new ProcessStartInfo("icacls.exe", "\"" + library + "\\*\" /reset /t /q") { UseShellExecute = false, CreateNoWindow = true })) icacls.WaitForExit();
        Check("as Windows itself would pass it on", Same(byHand, sddl(episode)) && Same(folderByHand, sddl(Path.Combine(library, "tv"))));
        File.WriteAllText(Path.Combine(library, "tv", "new.txt"), "x");
        Check("and what's made there later has it", sddl(Path.Combine(library, "tv", "new.txt")).Contains(person.Value));
        Check("nothing a link in it leads to", sddl(elsewhere2) == elsewhereBefore && !sddl(Path.Combine(elsewhere2, "tv")).Contains(person.Value));
        said.Clear();
        Library.Open(library.Replace('\\', '/') + "/", service, who, said.Add);
        Check("and again changes nothing, written with / too", said.Count == 0);
        who.Add(new SecurityIdentifier("S-1-5-80-5-4-3-2-1"));
        Library.Open(library.Replace('\\', '/'), service, who, said.Add);
        Check("one written with / is opened the same", said.Count == 1 && said[0].Contains("can now be changed by") && sddl(episode).Contains("S-1-5-80-5-4-3-2-1"));
        said.Clear();
        Library.Open(link, service, who, said.Add);
        Check("a library that's a link is left", said.Count == 1 && sddl(elsewhere2) == elsewhereBefore);
        said.Clear();
        string plain = Path.Combine(args[0], "plain");
        Directory.CreateDirectory(plain);
        string plainBefore = sddl(plain);
        Library.Open(plain, service, who, said.Add);
        Check("and one that never named the service", said.Count == 1 && sddl(plain) == plainBefore);
        Directory.Delete(link);

        string env = Path.Combine(args[0], "b.env");
        File.WriteAllLines(env, new[] { "# A_PORT=1", "PORT=2", "A_PORT = \"8123\" ", "A_HOST=192.0.2.7" }, new System.Text.UTF8Encoding(true));
        Settings named = Settings.For(args[0], "<starter><id>A</id><port name=\"A_PORT\">8789</port><host name=\"A_HOST\"/><settingsfile>" + env + "</settingsfile></starter>");
        Check("its port and address are its own settings', however they're written", named.Port == 8123 && named.Page == "http://192.0.2.7:8123/");
        File.WriteAllText(env, "A_HOST=0.0.0.0");
        // The ports it can't start without, and the settings that turn the second off.
        Settings two = Settings.For(args[0], "<starter><id>A</id><port name=\"A_PORT\">8789</port><alsoport name=\"A_TLS_PORT\" unless=\"A_TLS\">8790</alsoport><settingsfile>" + env + "</settingsfile></starter>");
        foreach (string[] one in new[] { new[] { "", "8789 8790" }, new[] { "A_PORT=1\nA_TLS_PORT=2", "1 2" }, new[] { "A_TLS=Off", "8789" }, new[] { "A_TLS_PORT=off", "8789" }, new[] { "A_TLS=on", "8789 8790" } })
        {
            File.WriteAllText(env, one[0]);
            Check("its ports with " + one[0].Replace("\n", ", ") + " are " + one[1], string.Join(" ", two.Ports) == one[1]);
        }
        File.WriteAllText(env, "A_HOST=0.0.0.0");
        Check("else what it has for everyone", named.Page == "http://localhost:8789/" && named.Host == "127.0.0.1" && named.Only == null);

        // On this PC alone, it's only in the way of what has that address.
        File.WriteAllText(env, "A_HOST=localhost");
        Check("one address is the one it listens on", IPAddress.Loopback.Equals(named.Only));
        TcpListener beside = new TcpListener(IPAddress.Parse("127.0.0.2"), 0);
        beside.ExclusiveAddressUse = true;
        beside.Start();
        int besides = ((IPEndPoint)beside.LocalEndpoint).Port;
        File.WriteAllText(env, "A_HOST=127.0.0.1\nA_PORT=" + besides);
        Check("a program on another address isn't in its way", Runner.Opens(named.Only, besides) && Native.Listening(besides, named.Only).Count == 0);
        Check("but is where it listens on them all", !Runner.Opens(null, besides) && Native.Listening(besides).Count == 1);
        Check("and on that one", !Runner.Opens(IPAddress.Parse("127.0.0.2"), besides) && Native.Listening(besides, IPAddress.Parse("127.0.0.2")).Count == 1);
        beside.Stop();

        // A program on its port whose answer never ends.
        TcpListener endless = new TcpListener(IPAddress.Loopback, 0);
        endless.Start();
        Thread talks = new Thread(() =>
        {
            try
            {
                using (TcpClient asked = endless.AcceptTcpClient())
                using (NetworkStream to = asked.GetStream())
                {
                    byte[] head = System.Text.Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n");
                    to.Write(head, 0, head.Length);
                    while (true) { to.WriteByte(46); Thread.Sleep(100); }
                }
            }
            catch (IOException) { }
            catch (SocketException) { }
        });
        talks.IsBackground = true;
        talks.Start();
        Settings asks = Settings.For(args[0], "<starter><id>A</id><healthfield>versionCode</healthfield></starter>");
        var waited = System.Diagnostics.Stopwatch.StartNew();
        Check("an answer that never ends is given up on", !Runner.Healthy(asks, "127.0.0.1", ((IPEndPoint)endless.LocalEndpoint).Port) && waited.Elapsed.TotalSeconds < 10);
        endless.Stop();
        return failed;
    }
}
