using System;
using System.Diagnostics;
using System.IO;

// Windows Firewall's rule that lets other devices reach the program: the one thing an install needs an
// administrator for, and only once, as the program stays where it is across updates.
static class Firewall
{
    static string Netsh { get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), "netsh.exe"); } }

    // Whether a rule lets it in already, and whether one keeps it out, which wins (Windows' own question, turned down).
    static void Look(Settings settings, out bool allowed, out bool blocked)
    {
        Look(settings.Executable, settings.FirewallRule, out allowed, out blocked);
    }

    static void Look(string executable, string named, out bool allowed, out bool blocked)
    {
        allowed = blocked = false;
        dynamic policy = Activator.CreateInstance(Type.GetTypeFromProgID("HNetCfg.FwPolicy2"));
        foreach (dynamic rule in policy.Rules)
        {
            string program = rule.ApplicationName as string;
            if (program == null || (int)rule.Direction != 1 || !(bool)rule.Enabled) continue;
            if (!string.Equals(Environment.ExpandEnvironmentVariables(program), executable, StringComparison.OrdinalIgnoreCase)) continue;
            if ((int)rule.Action == 0) blocked = true;
            else if (named == null || (string)rule.Name == named) allowed = true;
        }
    }

    public static bool LetsIn(Settings settings)
    {
        bool allowed, blocked;
        Look(settings, out allowed, out blocked);
        return allowed && !blocked;
    }

    // Whether any rule lets EXECUTABLE in; false too where there's no Windows Firewall to ask.
    public static bool LetsIn(string executable)
    {
        bool allowed, blocked;
        try { Look(executable, null, out allowed, out blocked); } catch (System.Runtime.InteropServices.COMException) { return false; }
        return allowed && !blocked;
    }

    static string Allow(Settings settings, bool blocked)
    {
        // Every network, Public too, which Windows calls one unless someone says otherwise. Everything on it needs a sign-in.
        return blocked
            ? "advfirewall firewall set rule name=all dir=in program=\"" + settings.Executable + "\" new action=allow"
            : "advfirewall firewall add rule name=\"" + settings.FirewallRule + "\" dir=in action=allow profile=any enable=yes program=\"" +
              settings.Executable + "\" description=\"" + settings.Description + "\"";
    }

    // Asks Windows for an administrator's yes, for Windows' own netsh alone, and only when something's missing. 0 once
    // it lets other devices in.
    public static int Ask(Settings settings, IntPtr window) { return Ask(settings, arguments => Native.RunElevated(Netsh, arguments, window)); }

    // The same, already an administrator (the move).
    public static int Allow(Settings settings) { return Ask(settings, Run); }

    static int Ask(Settings settings, Func<string, int> run)
    {
        for (int i = 0; i < 2; i++) // a rule kept out and none of ours: turned round, that one lets it in
        {
            bool allowed, blocked;
            Look(settings, out allowed, out blocked);
            if (!blocked && (allowed || i > 0)) return 0;
            int code = run(Allow(settings, blocked));
            if (code != 0) return code;
        }
        return LetsIn(settings) ? 0 : 1;
    }

    static string Forget(Settings settings)
    {
        return "advfirewall firewall delete rule name=\"" + settings.FirewallRule + "\" program=\"" + settings.Executable + "\"";
    }

    public static void Remove(Settings settings) { Run(Forget(settings)); }
    public static void RemoveNamed(string rule) { Run("advfirewall firewall delete rule name=\"" + rule + "\""); }

    // Uninstalling: turned down, the rule stays, for a program that isn't there.
    public static void AskToRemove(Settings settings, IntPtr window)
    {
        bool allowed, blocked;
        Look(settings, out allowed, out blocked);
        if (allowed) Native.RunElevated(Netsh, Forget(settings), window);
    }

    static int Run(string arguments)
    {
        ProcessStartInfo info = new ProcessStartInfo(Netsh, arguments);
        info.UseShellExecute = false;
        info.CreateNoWindow = true;
        using (Process netsh = Process.Start(info)) { netsh.WaitForExit(); return netsh.ExitCode; }
    }
}
