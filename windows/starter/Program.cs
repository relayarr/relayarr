using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using System.Security.Principal;
using System.Windows.Forms;

// .NET Framework as Windows 10 1809 has it: paths past 260 characters, and TLS as Windows has it.
[assembly: TargetFramework(".NETFramework,Version=v4.7.2")]

// The starter (docs/setup.md, "On Windows"): runs a program as the person who installed it, from when
// they sign in, with no window. No Windows service, and no administrator. Built by build-installer.ps1 with the C#
// compiler Windows comes with, for the .NET Framework it also comes with.
//
//   run         runs it until they sign out, with its icon in the system tray; what its task starts
//   start, stop, restart, open     restart and open show it in the browser, for the Start menu
//   register FILE, unregister      the person's own tasks; 1 where Windows refuses one, its name in FILE
//   wait FILE   waits until it answers (1 when it doesn't, or ends each time it's started), and writes in FILE its address for other devices, its port, and its page for a browser here
//   port FILE   0 when the ports it can't start without are free or its own, 1 when another program has one, 2 when it's someone
//               else's here, 3 when Windows itself holds one; FILE: that port, and the program's name where Windows tells
//   kept        1 when an uninstalled service left data here that nobody has taken, and the person hasn't set theirs up
//   allow, disallow [WINDOW]       Windows Firewall, asking for an administrator in front of WINDOW
//   lets-in     0 when Windows Firewall lets other devices in
// An install that ran as a service (Mover.cs):
//   move-me SETUP PID [WINDOW]     asks for an administrator, for SETUP itself, which runs the next
//   begin SETUP [PID]              as one, or as SYSTEM: has it moved for who runs PID, or for whoever is signed in
//   give-up     takes away what Setup installed for a move that wasn't made
//   carry-on    the move, as its own task runs it
static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        Settings settings = Settings.Mine();
        string command = args.Length > 0 ? args[0] : "open";
        switch (command)
        {
            case "run": return Running.Run(settings);
            case "start": Running.LetStart(settings); Tasks.Start(settings); return 0;
            case "stop": return Runner.StopRunning(settings) ? 0 : 1;
            case "restart": Runner.StopRunning(settings); return Open(settings);
            case "open": return Open(settings);
            case "register": return Tasks.Register(settings, args[1]) ? 0 : 1;
            case "unregister": Tasks.Unregister(settings); Stopped.Clear(settings); return 0;
            case "port":
                Taken taken = Runner.PortTaken(settings);
                // With a byte order mark, which is how Setup knows it's UTF-8.
                File.WriteAllLines(args[1], new[] { (taken == null ? settings.Port : taken.Port).ToString(), taken == null ? "" : taken.By ?? "" }, System.Text.Encoding.UTF8);
                return taken == null ? 0 : taken.Kind;
            case "wait":
                File.WriteAllLines(args[1], new[] { Runner.Address(settings), settings.Port.ToString(), settings.Page });
                return Runner.WaitUntilAnswers(settings) ? 0 : 1;
            case "allow": return Firewall.Ask(settings, Window(args, 1));
            case "disallow": Firewall.AskToRemove(settings, Window(args, 1)); return 0;
            case "lets-in": return Firewall.LetsIn(settings) ? 0 : 1;
            case "move-me":
                return Native.RunElevated(args[1], "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /MOVE=" + int.Parse(args[2]), Window(args, 3));
            case "kept": return Mover.HasKept(settings) && !settings.Installed().SetUp ? 1 : 0;
            case "begin": return Mover.Begin(settings, args[1], args.Length > 2 ? int.Parse(args[2]) : 0);
            case "give-up": return Mover.GiveUp(settings);
            case "carry-on": return Mover.CarryOn(settings);
            default: return 64;
        }
    }

    static IntPtr Window(string[] args, int at) { return args.Length > at ? new IntPtr(long.Parse(args[at])) : IntPtr.Zero; }

    static int Open(Settings settings)
    {
        // This install's own, never whatever else answers on the port: someone else's here would open the same.
        if (!Runner.Answers(settings))
        {
            if (Runner.PortTaken(settings) != null) return NotStarted(settings);
            Running.LetStart(settings);
            try { Tasks.Start(settings); }
            catch (FileNotFoundException) { return NotStarted(settings); }
            catch (UnauthorizedAccessException) { return NotStarted(settings); }
            catch (COMException) { return NotStarted(settings); }
            if (!Runner.WaitUntil(() => Runner.Answers(settings), 120)) return NotStarted(settings);
        }
        Process.Start(new ProcessStartInfo(settings.Page) { UseShellExecute = true });
        return 0;
    }

    static int NotStarted(Settings settings)
    {
        Taken taken = Runner.PortTaken(settings);
        string words = taken == null ? settings.Id + " didn't start. Restart this PC, then try again."
            : taken.Kind == Taken.BySomeoneElses ? settings.Id + " is already running on this PC for someone else, so yours can't start.\n\n" +
                settings.ForTheirs + "To use yours, have them uninstall theirs first."
            : taken.Kind == Taken.ByWindows ? settings.Id + " can't start. Windows is holding port " + taken.Port + ", which " + settings.Id + " needs.\n\nRestart this PC."
            : settings.Id + " can't start. " + (taken.By ?? "Another program on this PC") + " is using port " + taken.Port + ", which " + settings.Id + " needs.\n\n" +
                (taken.By == null ? "Close that program, or restart this PC. Then try again." : "Close it, then try again.");
        MessageBox.Show(words, settings.Id, MessageBoxButtons.OK, MessageBoxIcon.Warning);
        return 1;
    }
}
