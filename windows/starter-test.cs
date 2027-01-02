using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Threading;
using System.Windows.Forms;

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

    // What the starter runs in the checks below: it says it started, and that it was asked to stop.
    static int Serve()
    {
        ManualResetEvent asked = new ManualResetEvent(false);
        Console.CancelKeyPress += delegate(object sender, ConsoleCancelEventArgs e) { e.Cancel = true; asked.Set(); };
        Console.WriteLine("serving");
        asked.WaitOne();
        Console.WriteLine("heard");
        return 0;
    }

    static int Count(string file, string words)
    {
        if (!File.Exists(file)) return 0;
        using (StreamReader reader = new StreamReader(new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete)))
            return reader.ReadToEnd().Split(new[] { words }, StringSplitOptions.None).Length - 1;
    }
    static bool Within(int seconds, Func<bool> holds) { return Runner.WaitUntil(holds, seconds); }

    // Stopped, started and restarted as from the icon, without one. In a process of its own, as it lets go of its console.
    static int Keep(string folder)
    {
        string log = Path.Combine(folder, "keep", "relayarrstartertest.log"), exe = System.Reflection.Assembly.GetExecutingAssembly().Location;
        Settings its = Settings.For(folder, "<starter><id>RelayarrStarterTest</id><executable>" + exe + "</executable><arguments>serve</arguments><workingdirectory>" + folder +
            "</workingdirectory><logpath>" + Path.Combine(folder, "keep") + "</logpath></starter>");
        Stopped.Clear(its);
        using (ManualResetEvent stop = new ManualResetEvent(false))
        {
            using (Asked asked = new Asked(its))
            {
                Thread keeps = new Thread(() => Running.KeepRunning(its, stop, asked));
                keeps.Start();
                Check("it's started", Within(20, () => Count(log, "serving") == 1) && !Stopped.Is(its));
                asked.Stop.Set();
                Check("stopped from its icon, it's asked to, and ends", Within(10, () => asked.Now == Doing.Stopped && Count(log, "heard") == 1) && Stopped.Is(its));
                Check("and stays stopped", !Within(7, () => Count(log, "serving") > 1));
                Running.LetStart(its);
                Check("the Start menu starts it", Within(20, () => Count(log, "serving") == 2) && !Stopped.Is(its));
                asked.Stop.Set();
                Check("stopped again", Within(10, () => asked.Now == Doing.Stopped && Count(log, "heard") == 2));
                asked.Stop.Set(); // pressed twice
                Running.LetStart(its);
                Check("a second press of Stop doesn't stop what's started after", Within(20, () => Count(log, "serving") == 3) && !Within(4, () => Stopped.Is(its) || Count(log, "heard") > 2));
                asked.Again.Set();
                Check("restarted, the second one hears it's asked to stop too", Within(10, () => Count(log, "heard") == 3));
                Check("and it starts at once", Within(4, () => Count(log, "serving") == 4));
                Running.LetStart(its); // opened while it runs
                Thread.Sleep(500);
                asked.Stop.Set();
                Check("one that was let start before stays stopped after", Within(10, () => asked.Now == Doing.Stopped) && !Within(3, () => Count(log, "serving") > 4));
                stop.Set();
                Check("Setup can stop one that's stopped", keeps.Join(5000));
            }
            stop.Reset();
            using (Asked asked = new Asked(its))
            {
                Thread keeps = new Thread(() => Running.KeepRunning(its, stop, asked));
                keeps.Start();
                Check("another in its place stays stopped", Within(5, () => asked.Now == Doing.Stopped) && !Within(3, () => Count(log, "serving") > 4));
                asked.Start.Set();
                Check("until it's started from the icon", Within(20, () => Count(log, "serving") == 5));
                stop.Set();
                Check("and Setup stops it", keeps.Join(10000) && Within(2, () => Count(log, "heard") == 5) && !Stopped.Is(its));
            }
        }
        // One that ends each time: a Setup waiting for it hears so, long before it would have given up.
        string settingsFile = Path.Combine(folder, "ends.env");
        File.WriteAllText(settingsFile, "");
        Settings ends = Settings.For(folder, "<starter><id>RelayarrStarterTest</id><executable>" + exe + "</executable><arguments>end</arguments><workingdirectory>" + folder +
            "</workingdirectory><logpath>" + Path.Combine(folder, "ends") + "</logpath><port>1</port><healthfield>versionCode</healthfield><settingsfile>" + settingsFile + "</settingsfile><startwithin>90</startwithin></starter>");
        using (ManualResetEvent stop = new ManualResetEvent(false))
        using (Asked asked = new Asked(ends))
        {
            Thread keeps = new Thread(() => Running.KeepRunning(ends, stop, asked));
            keeps.Start();
            Stopwatch waited = Stopwatch.StartNew();
            Check("one that ends each time it's started isn't waited for", !Runner.WaitUntilAnswers(ends) && waited.Elapsed.TotalSeconds < 30);
            Check("and its icon says it can't start", Within(5, () => asked.Now == Doing.Failing));
            stop.Set();
            Check("while it's let go of at once", keeps.Join(5000));
        }
        return failed;
    }

    // ARGS: a folder of its own, then "every-address" where it may listen beyond this PC, which has Windows Firewall ask
    // whoever is at it for permission (starter-test.ps1).
    static int Main(string[] args)
    {
        if (args[0] == "serve") return Serve();
        if (args[0] == "end") return 3;
        if (args[0] == "keep") return Keep(args[1]);
        ProcessStartInfo keep = new ProcessStartInfo(System.Reflection.Assembly.GetExecutingAssembly().Location, "keep \"" + args[0] + "\"");
        keep.UseShellExecute = false;
        keep.CreateNoWindow = true;
        keep.RedirectStandardOutput = true;
        using (Process keeps = Process.Start(keep))
        {
            Console.Write(keeps.StandardOutput.ReadToEnd());
            keeps.WaitForExit();
            failed += keeps.ExitCode;
        }
        bool everyAddress = args.Skip(1).Contains("every-address");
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

        foreach (IPAddress address in everyAddress ? new[] { IPAddress.Loopback, IPAddress.Any, IPAddress.IPv6Any } : new[] { IPAddress.Loopback })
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
        Check("its icon says which, and nothing where nothing's in its way", Own.WhyNot(elsewhere) == "test.exe is using port " + elsewhere.Port && Own.WhyNot(here) == null);
        Check("which is named", Runner.PortTaken(elsewhere).By == "test.exe" && Runner.PortTaken(elsewhere).Port == elsewhere.Port);
        says = "{\"versionCode\":1}";
        Check("its own answers", Runner.Answers(here));
        Check("and one that isn't its own is someone else's", Kind(elsewhere) == Taken.BySomeoneElses && !Runner.Answers(elsewhere));
        Check("as its icon says", Own.WhyNot(elsewhere) == "Someone else on this PC is running RelayarrStarterTest");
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
            Check("as its icon says too", Own.WhyNot(here) == "Windows is holding port " + here.Port);
        }
        Check("and free again after", Runner.PortTaken(here) == null);

        Silence silence = new Silence();
        DateTime noon = new DateTime(2000, 1, 1, 12, 0, 0);
        TimeSpan hours = TimeSpan.FromHours(3);
        Check("one that has run for hours and just stopped answering is starting again", !silence.IsLong(noon, hours, 300) && !silence.IsLong(noon.AddSeconds(299), hours, 300));
        Check("and isn't responding once that's long", silence.IsLong(noon.AddSeconds(301), hours, 300));
        silence.Ends();
        Check("until it answers", !silence.IsLong(noon.AddSeconds(400), hours, 300));
        Check("and one just started again is starting", !silence.IsLong(noon.AddSeconds(900), TimeSpan.FromSeconds(3), 300));
        Check("a PC that's plugged in, or has no battery, is kept awake, and never its screen", KeepAwake.For(PowerLineStatus.Online, false) == 0x80000001 && KeepAwake.For(PowerLineStatus.Unknown, false) == 0x80000001);
        Check("and one on its battery, or with it stopped, sleeps as it would", KeepAwake.For(PowerLineStatus.Offline, false) == 0x80000000 && KeepAwake.For(PowerLineStatus.Online, true) == 0x80000000);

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
