using System;
using System.Diagnostics;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Threading;
using System.IO;
using Microsoft.Win32;

// Where a move from the service is (Mover.cs), kept in the registry where only administrators can write and everyone can
// read: each step is written down, and on disk, before it's taken, so whatever is cut off is undone or finished by the
// next look (docs/setup.md, "Moving from the service"). Written only with the move's lock held (MoveLock).
sealed class Journal
{
    // What PHASE says; none once there's no move to make, undo or finish:
    public const string Asked = "asked";     // nothing outside the person's profile has changed
    public const string Copying = "copying"; // the service is stopped, and its data is being copied
    public const string Trying = "trying";   // the copy is in place, and the new one is being started on it
    public const string Moved = "moved";     // the new one answered: the old install goes
    public const string Stuck = "stuck";     // neither answers: both stay, until one does or Setup is run again

    // What outlasts a move that's over, while an undone one has left something: whose the install is now.
    static readonly string[] Lasting = { "MovedTo", "MovedToFolder" };

    readonly string path, now;

    public Journal(Settings settings) : this(@"SOFTWARE\" + settings.Id + @"\Move", @"SOFTWARE\" + settings.Id + "-Now") { }
    Journal(string path, string now) { this.path = path; this.now = now; }

    public string this[string name]
    {
        get { using (RegistryKey key = Registry.LocalMachine.OpenSubKey(path)) return key == null ? null : key.GetValue(name) as string; }
        set
        {
            using (RegistryKey key = Registry.LocalMachine.CreateSubKey(path))
            {
                if (value == null) key.DeleteValue(name, false); else key.SetValue(name, value);
                key.Flush(); // on disk now: Windows otherwise writes it some seconds later
            }
        }
    }

    public string Phase { get { return this["Phase"]; } set { this["Phase"] = value; } }

    // Gone with a power cut or a restart, unlike the rest: a move begun isn't one that was cut off, the new one may run
    // while it's being tried, and how it ended, for the Setup that asked.
    public bool Begun { get { return Now("Begun") != null; } set { Now("Begun", value ? "yes" : null); } }
    public bool MayRun { get { return Now("MayRun") != null; } set { Now("MayRun", value ? "yes" : null); } }
    public string Result { get { return Now("Result"); } set { Now("Result", value); } }
    public string Why { get { return Now("Why"); } set { Now("Why", value); } }

    string Now(string name)
    {
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(now)) return key == null ? null : key.GetValue(name) as string;
    }

    void Now(string name, string value)
    {
        using (RegistryKey key = Registry.LocalMachine.CreateSubKey(now, RegistryKeyPermissionCheck.ReadWriteSubTree, RegistryOptions.Volatile))
            if (value != null) key.SetValue(name, value); else key.DeleteValue(name, false);
    }

    // What an undone move left in one person's profile, until it has been taken away as them, which takes them signed in.
    // Apart from the move, so another person's can be made meanwhile.
    public Journal Left(string sid) { return new Journal(path + @"\Left\" + sid, null); }
    public bool Exists { get { using (RegistryKey key = Registry.LocalMachine.OpenSubKey(path)) return key != null; } }

    public string[] LeftBy
    {
        get { using (RegistryKey key = Registry.LocalMachine.OpenSubKey(path + @"\Left")) return key == null ? new string[0] : key.GetSubKeyNames(); }
    }

    public void Delete() { Registry.LocalMachine.DeleteSubKeyTree(path, false); Flush(); }

    // The move is over. All of it goes, unless an undone one has left something.
    public void End()
    {
        if (!Exists) return;
        Phase = null; // first: without it the rest says nothing
        if (LeftBy.Length > 0)
        {
            using (RegistryKey key = Registry.LocalMachine.OpenSubKey(path, true))
            {
                foreach (string name in key.GetValueNames()) if (!Lasting.Contains(name)) key.DeleteValue(name);
                key.Flush();
            }
            return;
        }
        Delete();
        // The program's own key, once there's nothing else in it.
        string above = path.Substring(0, path.LastIndexOf('\\'));
        bool empty;
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(above)) empty = key != null && key.ValueCount == 0 && key.SubKeyCount == 0;
        if (empty) Registry.LocalMachine.DeleteSubKey(above, false);
    }

    // Which data was copied, and as it was then: what outlasts every move, as that folder stays. Any other data there is
    // what a service kept as it was uninstalled, its only copy.
    static string MovedKey(Settings settings) { return @"SOFTWARE\" + settings.Id + "-Moved"; }
    static string LastChanged(Settings settings) { return Directory.GetLastWriteTimeUtc(settings.OldData).ToFileTimeUtc().ToString(); }
    public static bool WasCopied(Settings settings)
    {
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(MovedKey(settings)))
            return key != null && settings.OldData.Equals(key.GetValue("Data") as string, StringComparison.OrdinalIgnoreCase) && LastChanged(settings).Equals(key.GetValue("LastChanged"));
    }
    public static void SetCopied(Settings settings)
    {
        using (RegistryKey key = Registry.LocalMachine.CreateSubKey(MovedKey(settings)))
        {
            key.SetValue("Data", settings.OldData);
            key.SetValue("LastChanged", LastChanged(settings));
            key.Flush();
        }
    }

    // Once a service runs on that data again, it's no copy any more.
    public static void ClearCopied(Settings settings) { Registry.LocalMachine.DeleteSubKeyTree(MovedKey(settings), false); Flush(); }

    static void Flush() { using (RegistryKey software = Registry.LocalMachine.OpenSubKey("SOFTWARE")) software.Flush(); }

    // Whether the program must not run for this person yet: it's still a service here, whose people and port it would be
    // without (an empty one beside it), or it's what an undone move left, and goes.
    public static bool Held(Settings settings)
    {
        if (!settings.WasService) return false;
        Journal journal = new Journal(settings);
        if (journal.Left(settings.Sid).Exists) return true;
        bool mine = journal["Sid"] == settings.Sid && journal.Phase != null;
        // Or a Setup of theirs is about to bring over the data an uninstalled one kept.
        bool coming = Mover.HasKept(settings) && Mover.SettingUp(settings) && !settings.SetUp;
        return (mine || coming || Mover.HasOld(settings)) && !(mine && (journal.Phase == Moved || journal.MayRun || journal.Phase == Stuck && journal["InPlace"] != null));
    }
}

// One for the whole PC, held by whatever changes where a move is, or installs or uninstalls the program while there may be
// one: the move's own task all the while it runs, Setup, and the uninstaller. Windows lets go of it however they end.
//
// An ordinary person's Setup takes it too, so a program of theirs could hold it for good: then no move is made, undone or
// finished, and nothing is removed, while the service, or whichever one runs, runs on.
sealed class MoveLock : IDisposable
{
    readonly Mutex mutex;
    MoveLock(Mutex mutex) { this.mutex = mutex; }

    // Null when it isn't to be had within SECONDS.
    public static MoveLock Take(Settings settings, double seconds)
    {
        Stopwatch waited = Stopwatch.StartNew();
        while (true)
        {
            try
            {
                Mutex mutex = Open("Global\\" + settings.Id + "-Move");
                bool mine;
                try { mine = mutex.WaitOne((int)Math.Max(0, Math.Min(1000, (seconds - waited.Elapsed.TotalSeconds) * 1000))); }
                catch (AbandonedMutexException) { mine = true; }
                if (mine) return new MoveLock(mutex);
                mutex.Dispose();
            }
            catch (UnauthorizedAccessException) { Thread.Sleep(250); } // another person's, made with no word of who else may
            if (waited.Elapsed.TotalSeconds >= seconds) return null;
        }
    }

    public static bool Free(Settings settings) { using (MoveLock held = Take(settings, 0)) return held != null; }

    static Mutex Open(string name)
    {
        try { return Mutex.OpenExisting(name, MutexRights.Synchronize | MutexRights.Modify); }
        catch (WaitHandleCannotBeOpenedException) { }
        MutexSecurity access = new MutexSecurity();
        foreach (string sid in new[] { "S-1-5-18", "S-1-5-32-544" })
            access.AddAccessRule(new MutexAccessRule(new SecurityIdentifier(sid), MutexRights.FullControl, AccessControlType.Allow));
        // Whoever is signed in: their Setup waits for it, and holds it.
        access.AddAccessRule(new MutexAccessRule(new SecurityIdentifier("S-1-5-11"), MutexRights.Synchronize | MutexRights.Modify, AccessControlType.Allow));
        bool made;
        return new Mutex(false, name, out made, access);
    }

    public void Dispose() { mutex.ReleaseMutex(); mutex.Dispose(); }
}
