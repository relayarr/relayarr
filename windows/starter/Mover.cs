using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using System.ServiceProcess;
using Microsoft.Win32;

// Moves an install that ran as a Windows service, for the whole PC, to one person's own profile, where it runs as them.
// Asked for by Setup, as an administrator (they said yes) or as SYSTEM (the old install updating itself); done as SYSTEM,
// by a task of its own (Tasks.RegisterMove), from a copy of this program that only administrators can change.
//
// The old install is whole until the very server just installed answers on the moved data: that data is copied, never
// moved, and the service only stopped meanwhile, starting with Windows as ever. Each step is in the journal first
// (Journal.cs), so one that's cut off, by a power cut, a sign-out or anything else, is undone by the next look, or finished
// once the new one has answered. Every step of undoing and finishing can be taken twice. docs/setup.md has them all.
//
// One lock for the whole PC is held throughout (MoveLock), and no install is taken away without asking, right then and
// with it held, for another that has answered (OldAnswers, NewWorks once Moved, OtherWorks).
//
// An install that was uninstalled by hand left its data behind, with no service: that's moved the same way (HasKept), for
// whoever runs Setup, and if it can't be, it stays where it is and the new one starts without it.
//
// Everything written in the person's folders is written as them (impersonating their token), so a link they or a
// program of theirs put there leads nowhere they couldn't write themselves.
sealed class Mover
{
    // What begin gives, for Setup's last page. WHY in the journal has what it's about.
    public const int Done = 0, Failed = 1, NobodyThere = 2, LinkedFolder = 3, NoSpace = 4, CantUseFolder = 5, NothingRuns = 6, NotOurs = 8; // 7 is Setup's own

    sealed class Refused : Exception
    {
        public readonly int Code;
        public readonly string Why;
        public Refused(int code, string why, string said) : base(said) { Code = code; Why = why; }
    }

    readonly Settings old;
    readonly Journal journal;
    readonly List<string> said = new List<string>();

    Mover(Settings settings) { old = settings; journal = new Journal(settings); }

    string Log { get { return Path.Combine(old.OldProgram, "logs", "move.log"); } }
    static string Mine { get { return System.Reflection.Assembly.GetExecutingAssembly().Location; } }

    void Say(string text)
    {
        string line = DateTime.Now.ToString("s") + " " + text;
        said.Add(line);
        try { Directory.CreateDirectory(Path.GetDirectoryName(Log)); File.AppendAllLines(Log, new[] { line }); } catch (IOException) { }
    }

    // What would be said again at each look.
    void SayOnce(string text)
    {
        if (journal["Said"] == text) return;
        Say(text);
        journal["Said"] = text;
    }

    void Try(Action work) { try { work(); } catch (Exception e) { Say(e.ToString()); } }

    public static bool HasOld(Settings settings)
    {
        if (!settings.WasService) return false;
        // One marked to be deleted is gone as soon as whatever has it open (Services, say) lets go, and can't be started.
        using (RegistryKey key = Service(settings, false)) return key != null && !1.Equals(key.GetValue("DeleteFlag"));
    }

    // No service, and its data: what it kept as it was uninstalled, which no move has copied. Moved all the same, with
    // nothing to stop and nothing to go back to.
    public static bool HasKept(Settings settings)
    {
        return settings.TakesKeptData && !HasOld(settings) && Directory.Exists(settings.OldData) && !Journal.WasCopied(settings) &&
            new Journal(settings).Phase != Journal.Moved;
    }

    static bool HasAny(Settings settings) { return HasOld(settings) || HasKept(settings); }

    static RegistryKey Service(Settings settings, bool write)
    {
        return Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\" + settings.OldService, write);
    }

    // For a test: at STEP, where it's asked to, ends all of its programs as a power cut would, or this one alone, or
    // waits there (install-test.ps1). In no release's Setup.
    [Conditional("CUT")]
    void Cut(string step)
    {
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(@"SOFTWARE\" + old.Id + "Test", true))
        {
            if (key == null || (string)key.GetValue("CutAt") != step) return;
            key.DeleteValue("CutAt");
            if (key.GetValue("Hold") != null)
            {
                key.SetValue("WasCutAt", step);
                while (key.GetValue("Hold") != null) System.Threading.Thread.Sleep(200);
                return;
            }
            if (key.GetValue("Alone") == null)
                foreach (Process process in Process.GetProcesses())
                    if (process.Id != Process.GetCurrentProcess().Id && process.ProcessName.StartsWith(old.Id, StringComparison.OrdinalIgnoreCase) || process.ProcessName == "java")
                        try { process.Kill(); } catch (System.ComponentModel.Win32Exception) { } catch (InvalidOperationException) { }
            key.SetValue("WasCutAt", step);
        }
        Process.GetCurrentProcess().Kill();
    }

    // Which would run --------------------------------------------------------------------------------------------------

    // The service: it runs, and its server answers. Files that are there say nothing of whether it can be started. Whoever
    // asks may be the person, who can't read its settings nor see where its programs are, so it's looked for on every port a
    // Java of no one's desktop has.
    static bool OldAnswers(Settings old)
    {
        if (!HasOld(old)) return false;
        using (ServiceController service = new ServiceController(old.OldService))
            try { if (service.Status != ServiceControllerStatus.Running) return false; }
            catch (InvalidOperationException) { return false; } // gone just then
        return Native.Listeners().Where(l => IsJavaOfAService(l.Value)).Select(l => l.Key).Distinct().OrderBy(port => port == old.OldPort ? 0 : 1).Any(port => Runner.Healthy(old, old.OldHost, port));
    }

    static bool IsJavaOfAService(int pid)
    {
        try { using (Process process = Process.GetProcessById(pid)) return process.SessionId == 0 && process.ProcessName.Equals("java", StringComparison.OrdinalIgnoreCase); }
        catch (ArgumentException) { return false; } // gone meanwhile
        catch (InvalidOperationException) { return false; }
    }

    // The same, waiting for one that's starting, as after a restart.
    static bool OldAnswersSoon(Settings old)
    {
        bool running = false;
        if (HasOld(old))
            using (ServiceController service = new ServiceController(old.OldService))
                try { running = service.Status == ServiceControllerStatus.Running || service.Status == ServiceControllerStatus.StartPending; }
                catch (InvalidOperationException) { }
        return running && Runner.WaitUntil(() => OldAnswers(old), OldStartsWithin);
    }
    const int OldStartsWithin = 300;

    // A person's: all there, not part way through an update, and with the task that starts it.
    static bool NewWorks(Settings its)
    {
        return File.Exists(Path.Combine(its.Base, its.Id + ".exe")) && File.Exists(Uninstaller(its)) && File.Exists(its.Executable) &&
            !File.Exists(its.Installing) && Tasks.Has(its.Task);
    }

    // Any but SID's. The one moved to has answered, or it wouldn't be written down.
    bool OtherWorks(string sid)
    {
        string now = journal["MovedTo"];
        return now != null && now != sid && NewWorks(old.Of(now, journal["MovedToFolder"])) || OldAnswers(old);
    }

    static string Uninstaller(Settings its) { return Path.Combine(its.Base, "unins000.exe"); }
    // /UNDOING: by whoever has the lock, which the uninstaller otherwise takes.
    const string Silently = " /VERYSILENT /SUPPRESSMSGBOXES /NORESTART";

    // By Setup, as the person, as it ends with no move made (turned down, or one that wasn't): what it just installed goes,
    // if the service answers. One that's still to be undone, or left something, is the move's own task's.
    public static int GiveUp(Settings settings)
    {
        Settings its = settings.Installed();
        using (MoveLock held = MoveLock.Take(settings, 1800))
        {
            if (held == null) return 1;
            Journal journal = new Journal(settings);
            if (journal.Phase != null || journal.Left(its.Sid).Exists || !File.Exists(Uninstaller(its)) || !OldAnswersSoon(settings)) return 0;
            using (Process process = Process.Start(new ProcessStartInfo(Uninstaller(its), Silently + " /UNDOING") { UseShellExecute = false })) process.WaitForExit();
            // It runs from a copy of itself: done once it has deleted this one.
            return Runner.WaitUntil(() => !File.Exists(Uninstaller(its)), 120) ? 0 : 1;
        }
    }

    // Asked for ----------------------------------------------------------------------------------------------------------

    // By Setup, SETUP its file, for whoever runs process PID, or, with none, for whoever is signed in and it's for (SETUP is
    // then run as them first). Waits until it's known how it ended.
    public static int Begin(Settings settings, string setup, int pid)
    {
        // Kept data is for whoever runs Setup to say it's theirs, never for a Setup that SYSTEM runs to give to someone.
        if (pid == 0 ? !HasOld(settings) : !HasAny(settings)) return Done;
        // Whose profile it's in, known before anything is written down.
        string sid = null, folder = null;
        if (pid != 0)
        {
            Native.Enable("SeDebugPrivilege");
            sid = Native.SidRunning(pid);
            using (RegistryKey folders = Registry.Users.OpenSubKey(sid + @"\Software\Microsoft\Windows\CurrentVersion\Explorer\Shell Folders")) folder = (string)folders.GetValue("Local AppData");
        }

        // One that's set up already is never put aside for what an uninstalled one kept.
        if (pid != 0 && !HasOld(settings) && settings.Of(sid, folder).SetUp) return Done;

        Journal journal = new Journal(settings);
        bool asked = false;
        for (int tries = 0; ; tries++)
        {
            using (MoveLock held = MoveLock.Take(settings, 3600)) // another person's, going now, takes what it takes
            {
                if (held == null) return Failed;
                if (!HasAny(settings)) return Done;
                // Where only administrators can change it, and in a folder of its own, as one from before may just be going.
                string exe = Path.Combine(settings.OldProgram, "move-" + DateTime.UtcNow.Ticks.ToString("x"), settings.Id + ".exe");
                Directory.CreateDirectory(Path.GetDirectoryName(exe));
                File.Copy(Mine, exe);
                File.Copy(Path.ChangeExtension(Mine, ".xml"), Path.ChangeExtension(exe, ".xml"));
                Tasks.RegisterMove(settings, exe);
                if (journal.Phase == Journal.Stuck)
                {
                    // Theirs, on the data that was moved: that one is tried again, never the older data put over it.
                    if (sid == journal["Sid"] && journal["InPlace"] != null && !OldAnswersSoon(settings))
                    {
                        journal.Result = journal.Why = null;
                        journal.Begun = asked = true;
                        break;
                    }
                    new Mover(settings).LeaveBehind();
                    journal.End();
                }
                if (journal.Phase == null)
                {
                    journal.End(); // what one cut off as it ended left
                    journal.Result = journal.Why = null;
                    journal["Setup"] = setup;
                    if (pid != 0)
                    {
                        journal["LocalAppData"] = folder;
                        journal["Sid"] = sid;
                        journal["Installed"] = "yes";
                    }
                    journal.Begun = true;
                    journal.Phase = Journal.Asked;
                    asked = true;
                }
                else if (journal.Phase == Journal.Moved) { Tasks.RunMove(settings); return Done; } // only the old install left to go
                else if (tries == 3) return Failed;
            }
            if (asked) break;
            // One that was cut off: undone first.
            Tasks.RunMove(settings);
            Runner.WaitUntil(() => journal.Phase == null || journal.Phase == Journal.Moved, 900);
        }

        Tasks.RunMove(settings);
        for (int idle = 0, runs = 0; ; )
        {
            System.Threading.Thread.Sleep(500);
            if (journal.Result != null)
            {
                int ended = int.Parse(journal.Result);
                // With no service to go back to, the new one stays, and is the person's once what this left is settled.
                if (ended != Done && sid != null && HasKept(settings)) Runner.WaitUntil(() => !journal.Left(sid).Exists, 900);
                return ended;
            }
            if (!MoveLock.Free(settings)) { idle = 0; continue; }
            if (++idle < 20) continue;
            // It was ended part way: settled now, not in five minutes.
            idle = 0;
            if (journal.Phase == null || ++runs == 5) return !HasAny(settings) || journal.Phase == Journal.Moved ? Done : Failed;
            Tasks.RunMove(settings);
        }
    }

    // The task: takes the move from wherever it is.
    public static int CarryOn(Settings settings)
    {
        Mover mover = new Mover(settings);
        Journal journal = mover.journal;
        using (MoveLock.Take(settings, double.PositiveInfinity))
            try
            {
                string phase = journal.Phase;
                bool begun = journal.Begun;
                if (begun) journal.Begun = false;
                Native.Enable("SeBackupPrivilege");
                if (phase == Journal.Asked && begun) { mover.Cut("asked"); mover.MoveOrUndo(); }
                else if (phase == Journal.Stuck) { if (begun) mover.MoveOrUndo(); else mover.LookAgain(); }
                else if (phase != null && phase != Journal.Moved)
                {
                    mover.SayOnce("The move was cut off (" + phase + ").");
                    mover.Undo();
                    if (journal.Result == null) journal.Result = Failed.ToString(); // for a Setup that still waits
                }
                if (journal.Phase == Journal.Moved)
                {
                    journal.Result = Done.ToString();
                    mover.Finish();
                }
                foreach (string sid in journal.LeftBy) mover.Clear(sid);
                if (journal.Phase == null && journal.LeftBy.Length == 0) { journal.End(); mover.Leave(); }
                return 0;
            }
            catch (Exception e) { mover.SayOnce(e.ToString()); return 1; } // looked at again in five minutes
    }

    void MoveOrUndo()
    {
        int code = Failed;
        try { Move(); return; }
        catch (Refused e) { code = e.Code; journal.Why = e.Why; Say(e.Message); }
        catch (Exception e) { Say(e.ToString()); }
        Undo();
        if (journal.Result == null) journal.Result = code.ToString();
    }

    // Whether it can be made ---------------------------------------------------------------------------------------------

    // Whose it is, when nobody is there to say: whoever its service was set to run as; else whoever installed it; else,
    // where neither is known (an install updated by SYSTEM forgets), the one person signed in, if they're an
    // administrator of this PC, as only one could have installed it. Never anyone else: the data is everyone's who uses it.
    Native.Person Whose()
    {
        List<Native.Person> signedIn = Native.PeopleSignedIn();
        string account, installer = null;
        using (RegistryKey key = Service(old, false)) account = (string)key.GetValue("ObjectName", "");
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(old.OldUninstallKey))
            if (key != null) installer = (string)key.GetValue("Inno Setup: User", null);
        Say("It ran as " + account + ", installed by " + installer + ". Signed in: " + string.Join(", ", signedIn.Select(p => p.Name)) + ".");

        if (!account.StartsWith("NT SERVICE\\", StringComparison.OrdinalIgnoreCase) && account.Contains("\\"))
        {
            string named = account.StartsWith(".\\") ? Environment.MachineName + account.Substring(1) : account;
            return signedIn.FirstOrDefault(p => p.Name.Equals(named, StringComparison.OrdinalIgnoreCase));
        }
        Native.Person theirs = signedIn.FirstOrDefault(p => p.Name.Split('\\').Last().Equals(installer, StringComparison.OrdinalIgnoreCase));
        if (theirs != null) return theirs;
        bool known = installer != null && installer != "SYSTEM" && !installer.EndsWith("$");
        return !known && signedIn.Count == 1 && signedIn[0].Administrator ? signedIn[0] : null;
    }

    // Everything that would stop it, before anything is stopped.
    void Check(Native.Person person, Settings its)
    {
        if (!Directory.Exists(old.OldData)) return;
        SecurityIdentifier whose = Native.Owner(old.OldData);
        string owner = whose == null ? "one that can't be read" : whose.Value;
        string service = Native.ServiceSid(old.OldService).Value;
        // As the old Setup held it: one someone else made could have been put there to be taken for its own.
        if (owner != "S-1-5-18" && owner != "S-1-5-32-544" && owner != service)
            throw new Refused(HasOld(old) ? Failed : NotOurs, old.OldData, old.OldData + " belongs to another account (" + owner + "), so it isn't taken.");

        long size = Size(old.OldData, "");
        string drive = Path.GetPathRoot(its.Data);
        long free = As(person, () => new DriveInfo(drive).AvailableFreeSpace), needed = size + (1L << 30);
        Say("Its data is " + (size >> 20) + " MB, and there's " + (free >> 20) + " MB free.");
        if (free < needed) throw new Refused(NoSpace, ((needed - free >> 30) + 1) + " GB on " + drive.TrimEnd('\\'), "There isn't space for a copy.");
        Library.Open(old, person.Sid, Say);
        CheckFolders(person);
    }

    // Links aren't followed, and one left out would be lost without a word.
    long Size(string folder, string inside)
    {
        long size = 0;
        foreach (Native.Found found in Native.Inside(folder))
        {
            string at = Path.Combine(inside, found.Name), path = Path.Combine(folder, found.Name);
            if (Skipped(at)) continue;
            if (found.Link) throw new Refused(LinkedFolder, path, path + " is a link to somewhere else, which a move doesn't follow.");
            size += found.Folder ? Size(path, at) : found.Size;
        }
        return size;
    }

    bool Skipped(string inside) { return old.NotCopied.Contains(inside, StringComparer.OrdinalIgnoreCase); }

    // A move that would lose the library isn't made: whatever the service could read of its folders, and change in them (an
    // new file, a folder deleted), the person must be able to. One that isn't there for the service either is left out.
    void CheckFolders(Native.Person person)
    {
        Native.Person service = Service();
        Func<Func<bool>, bool> asService = look => service == null ? look() : As(service, look);
        foreach (string folder in Folders())
        {
            string at = folder;
            if (!asService(() => Directory.Exists(at))) continue;
            bool can = As(person, () => CanList(at)) && (service == null ? HasOld(old) || As(person, () => CanChange(at)) : !As(service, () => CanChange(at)) || As(person, () => CanChange(at)));
            if (!can) throw new Refused(CantUseFolder, at, person.Name + " can't use " + at + " as the service can.");
        }
    }

    IEnumerable<string> Folders() { return Folders(old); }

    public static IEnumerable<string> Folders(Settings old)
    {
        if (!File.Exists(old.OldSettingsFile)) yield break;
        string[] lines = File.ReadAllLines(old.OldSettingsFile);
        foreach (string name in old.OldFolders)
        {
            string named = Settings.Named(lines, name);
            if (named == null) continue;
            foreach (string entry in named.Split(','))
            {
                int colon = entry.Trim().IndexOf(':');
                string folder = colon > 1 ? entry.Trim().Substring(colon + 1).Trim() : entry.Trim(); // one letter is a drive
                if (folder != "") yield return Library.Full(folder);
            }
        }
    }

    // The service's own token, while it runs.
    Native.Person Service()
    {
        foreach (Process process in Process.GetProcessesByName("java"))
            using (process)
                try { if (process.MainModule.FileName.StartsWith(old.OldProgram + "\\", StringComparison.OrdinalIgnoreCase)) return Native.PersonRunning(process.Id); }
                catch (System.ComponentModel.Win32Exception) { }
                catch (InvalidOperationException) { }
        return null;
    }

    static bool CanList(string folder)
    {
        try { Directory.EnumerateFileSystemEntries(folder).Any(); return true; }
        catch (UnauthorizedAccessException) { return false; }
        catch (IOException) { return false; }
    }

    static bool CanChange(string folder)
    {
        try { using (new FileStream(Path.Combine(folder, ".starter-" + Guid.NewGuid().ToString("N")), FileMode.CreateNew, FileAccess.Write, FileShare.None, 1, FileOptions.DeleteOnClose)) return true; }
        catch (UnauthorizedAccessException) { return false; }
        catch (IOException) { return false; }
    }

    static T As<T>(Native.Person person, Func<T> work) { using (person.Identity.Impersonate()) return work(); }
    static void As(Native.Person person, Action work) { using (person.Identity.Impersonate()) work(); }

    Native.Person SignedIn(string sid) { return Native.PeopleSignedIn().FirstOrDefault(p => p.Sid == sid); }

    // The move -----------------------------------------------------------------------------------------------------------

    void Move()
    {
        bool unseen = journal["Sid"] == null;
        Native.Person person = unseen ? Whose() : SignedIn(journal["Sid"]);
        if (person == null)
            throw new Refused(unseen ? NobodyThere : Failed, null, "Nobody it's for is signed in, so it stays as it is. " +
                "To move it, sign in to this PC as the person who installed it, or run Setup as them.");
        Settings its = old.Of(person.Sid, person.LocalAppData);
        string data = its.Data, copying = Copying(its);
        if (journal.Phase == Journal.Stuck)
        {
            Say("Trying the new one again, on the data that was moved.");
            using (ServiceController service = new ServiceController(old.OldService)) StopService(service);
            Runner.EndLeftovers(old.OldProgram);
            TryIt(person, its, false);
            return;
        }
        Say("Moving " + old.OldData + " to " + data + ", for " + person.Name + ".");
        journal["LocalAppData"] = person.LocalAppData;
        journal["Sid"] = person.Sid;
        // What one of theirs that was undone left: put right first. The program is the one Setup has just put there.
        Journal left = journal.Left(person.Sid);
        if (left["Copied"] != null) PutBack(person, its, left["Before"]);
        left.Delete();
        Check(person, its);
        if (unseen)
        {
            journal["Installed"] = "yes";
            int code = Native.RunAs(person, "\"" + journal["Setup"] + "\" /VERYSILENT /SUPPRESSMSGBOXES /NORESTART /MOVING");
            if (code != 0) throw new InvalidOperationException("Setup, as " + person.Name + ", ended with " + code + ".");
        }
        // An install of theirs from before is never written over: where it's put, or none.
        journal["Before"] = As(person, () => Directory.Exists(data)) ? data + ".before-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") : "";

        bool before = Firewall.LetsIn(Path.Combine(old.OldProgram, @"runtime\bin\java.exe"));
        bool stop = HasOld(old);
        journal.Phase = Journal.Copying;
        Cut("stopping");
        if (stop) using (ServiceController service = new ServiceController(old.OldService)) StopService(service);
        // A launcher or a server the service left behind would still write the data, and have the port.
        Runner.EndLeftovers(old.OldProgram);
        // By the old settings: the person's are theirs from before, or none, until the copy is in place.
        if (Native.Listening(old.OldPort).Count > 0) throw new InvalidOperationException("Something still has port " + old.OldPort + ".");
        Cut("stopped");

        As(person, () =>
        {
            if (Directory.Exists(copying)) Directory.Delete(copying, true);
            if (journal["Before"] != "") Directory.Move(data, journal["Before"]);
        });
        Cut("set-aside");
        int files = Copy(person, old.OldData, copying, "");
        // The server takes this as it starts on this data: how it's known to have. It tells them, where nobody saw this.
        As(person, () => File.WriteAllText(Path.Combine(copying, old.Marker), unseen ? "unseen" : "seen"));
        // And this it leaves: where the data it has came from, so that folder, and no other, is an old copy to delete.
        if (old.MovedFrom != null) As(person, () => File.WriteAllText(Path.Combine(copying, old.MovedFrom), old.OldData));
        Native.FlushDrive(copying);
        Cut("copied");
        As(person, () => Directory.Move(copying, data));
        Say("Copied " + files + " files.");

        TryIt(person, its, before);
    }

    // The new one, on the moved data. BEFORE: whether other devices were let in.
    void TryIt(Native.Person person, Settings its, bool before)
    {
        journal["Tried"] = null;
        journal.Phase = Journal.Trying;
        Cut("in-place");
        int firewall = Failed;
        Try(() => firewall = Firewall.Allow(its));
        if (firewall != 0 && before) throw new InvalidOperationException("Windows Firewall would no longer let other devices in (" + firewall + ").");
        journal.MayRun = true;
        Tasks.Start(its);
        Cut("started");
        bool answers = Runner.WaitUntil(() =>
        {
            if (!Native.IsSignedIn(person.Sid)) throw new InvalidOperationException(person.Name + " signed out.");
            return NewAnswers(person, its);
        }, its.StartWithin);
        journal["Tried"] = "yes";
        if (!answers) throw new InvalidOperationException("It didn't start as " + person.Name + ".");
        Cut("answered");

        // From here the new one is the install, and only the old one's leaving can be cut off.
        journal.Phase = Journal.Moved;
        Say("It runs as " + person.Name + ".");
        Cut("moved");
        journal.Result = Done.ToString();
    }

    // It's the one that answers, and it took the mark the move left in its data.
    bool NewAnswers(Native.Person person, Settings its)
    {
        return Runner.Answers(its) && !As(person, () => File.Exists(Path.Combine(its.Data, old.Marker)));
    }

    static string Copying(Settings its) { return its.Data + ".moving"; }

    static void StopService(ServiceController service)
    {
        service.Refresh();
        if (service.Status == ServiceControllerStatus.Stopped) return;
        if (service.Status != ServiceControllerStatus.StopPending) service.Stop();
        service.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromSeconds(90));
    }

    // Each file read as SYSTEM and written as the person, whose folder gives it its access list.
    int Copy(Native.Person person, string from, string to, string inside)
    {
        int files = 0;
        As(person, () => Directory.CreateDirectory(@"\\?\" + to));
        if (!Directory.Exists(from)) return 0;
        foreach (Native.Found found in Native.Inside(from))
        {
            string at = Path.Combine(inside, found.Name), source = Path.Combine(from, found.Name), target = Path.Combine(to, found.Name);
            if (Skipped(at)) continue;
            if (found.Link) throw new Refused(LinkedFolder, source, source + " is a link to somewhere else, which a move doesn't follow.");
            if (found.Folder) { files += Copy(person, source, target, at); continue; }
            using (FileStream read = Native.OpenForBackup(source, found))
            {
                using (FileStream write = As(person, () => new FileStream(@"\\?\" + target, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1 << 16)))
                {
                    read.CopyTo(write, 1 << 20);
                    if (write.Length != read.Length) throw new IOException(source + " changed while it was copied.");
                }
                As(person, () => File.SetLastWriteTimeUtc(@"\\?\" + target, DateTime.FromFileTimeUtc(found.Written)));
            }
            files++;
            Cut("copying");
        }
        return files;
    }

    // Not made -----------------------------------------------------------------------------------------------------------

    // The service runs again, and answers, before anything else is put right. What's in the person's profile is written down
    // apart, for once they're signed in. One that someone took away meanwhile isn't there to go back to: Clear leaves them
    // the new one. With neither answering, nothing is taken away (GiveUpUndoing).
    void Undo()
    {
        Settings its = Its();
        bool stopped = journal.Phase != Journal.Asked;
        if (HasOld(old) && its != null)
        {
            if (stopped)
            {
                SayOnce("Not moved: the service starts again.");
                journal.MayRun = false;
                Try(() => Tasks.End(its));
                Cut("undoing");
            }
            string why = null;
            try
            {
                StartService();
                if (!Runner.WaitUntil(() => OldAnswers(old), OldStartsWithin)) why = "It runs, and doesn't answer.";
            }
            catch (Exception e)
            {
                int tries = int.Parse(journal["Tries"] ?? "0") + 1;
                journal["Tries"] = tries.ToString();
                if (tries < 3) throw;
                why = (e.InnerException ?? e).Message; // Windows' own reason
            }
            if (why != null) { GiveUpUndoing(its, why); return; }
            if (stopped) Try(() => Firewall.Remove(its));
        }
        if (its != null) LeaveBehind();
        journal.End();
        Cut("undone");
    }

    // For Clear, or another move of theirs, to take away.
    void LeaveBehind()
    {
        Journal left = journal.Left(journal["Sid"]);
        // An earlier one's that couldn't be put right as this began is what there is to take away still.
        if (journal.Phase == Journal.Asked && left["Copied"] != null) return;
        left["LocalAppData"] = journal["LocalAppData"];
        left["Installed"] = journal["Installed"];
        left["Before"] = journal["Before"];
        left["InPlace"] = journal.Phase == Journal.Trying || journal["InPlace"] != null ? "yes" : null;
        left["Copied"] = journal.Phase != Journal.Asked ? "yes" : null;
    }

    // Neither answers, so both stay, with all the data. The new one may run, where the moved data is in place.
    void GiveUpUndoing(Settings its, string why)
    {
        Say("The service doesn't start: " + why + " Nothing is taken away, as neither is known to run. Restart this PC, then run Setup again.");
        bool there = journal.Phase == Journal.Trying || journal.Phase == Journal.Stuck && journal["InPlace"] != null;
        if (journal.Phase == Journal.Asked) { LeaveBehind(); journal.End(); } // nothing was changed but the program
        else
        {
            journal["InPlace"] = there ? "yes" : null;
            journal["Tries"] = null;
            journal.Phase = Journal.Stuck;
        }
        if (there)
        {
            Try(() => Firewall.Allow(its)); // cut off before, it has no rule yet
            Try(() => Tasks.Start(its));
            // One that was cut off hasn't shown whether it can. One that was tried to the end still may, later (LookAgain).
            if (journal["Tried"] == null) Runner.WaitUntil(() => NewIsIt(its), its.StartWithin);
        }
        if (journal.Phase != Journal.Moved) journal.Result = NothingRuns.ToString();
    }

    // Stuck: whichever has come up since is the install. Until one does, this changes nothing, and says nothing.
    void LookAgain()
    {
        Settings its = Its();
        if (journal["InPlace"] != null && NewIsIt(its)) return;
        if (!HasOld(old) || OldAnswers(old))
        {
            journal.Phase = journal["InPlace"] != null ? Journal.Trying : Journal.Copying;
            Undo();
        }
        else if (journal.Result == null) journal.Result = NothingRuns.ToString();
    }

    bool NewIsIt(Settings its)
    {
        Native.Person person = SignedIn(its.Sid);
        if (person == null || !NewAnswers(person, its)) return false;
        journal.Phase = Journal.Moved;
        Say("It runs as " + person.Name + ".");
        return true;
    }

    void StartService()
    {
        Journal.ClearCopied(old);
        using (ServiceController service = new ServiceController(old.OldService))
            for (int i = 0; ; i++)
                try
                {
                    service.Refresh();
                    if (service.Status == ServiceControllerStatus.StopPending) service.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromMinutes(2));
                    if (service.Status == ServiceControllerStatus.Stopped) service.Start();
                    service.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromMinutes(1));
                    return;
                }
                catch (Exception e)
                {
                    if (i == 4 || !(e is InvalidOperationException || e is System.ServiceProcess.TimeoutException)) throw;
                    Say("The service didn't start: " + e.Message);
                    System.Threading.Thread.Sleep(5000);
                }
    }

    // Whose profile it's in, once that's been settled.
    Settings Its()
    {
        string sid = journal["Sid"], folder = journal["LocalAppData"];
        return sid == null || folder == null ? null : old.Of(sid, folder);
    }

    // What an undone move put in SID's profile goes, as them, so once they're signed in: the copy, then the program, which
    // can't run meanwhile (Journal.Held). Where no other install would run, both stay, and it may run.
    void Clear(string sid)
    {
        Journal left = journal.Left(sid);
        string folder = left["LocalAppData"];
        Settings its = old.Of(sid, folder);
        Native.Person person = SignedIn(sid);
        if (person == null)
        {
            if (left["Told"] == null) Say("What's in " + its.Base + " goes once its owner signs in.");
            left["Told"] = "yes";
            return;
        }
        // The service, there and not answering: looked at again in five minutes, and nothing goes until it does.
        if (!OtherWorks(sid) && !OldAnswersSoon(old) && HasOld(old)) return;
        bool stays = false;
        try
        {
            if (left["Copied"] != null)
            {
                if (left["InPlace"] == null || OtherWorks(sid)) PutBack(person, its, left["Before"]);
                // It stays, on the copy: the data it's of isn't one nobody has taken, however long this one takes to answer.
                else if (Directory.Exists(old.OldData)) Journal.SetCopied(old);
                left["Copied"] = null;
                Cut("put-back");
            }
            if (left["Installed"] != null && File.Exists(Uninstaller(its)))
            {
                stays = !OtherWorks(sid);
                if (stays && HasOld(old)) return;
                if (!stays)
                {
                    // A Setup of theirs may be waiting for this by the very program that goes, or have just put it there, for
                    // a move of its own: that takes over what's left here.
                    if (!Runner.WaitUntil(() => !SettingUp(its) && !Runner.AnyFrom(its.Base), 30)) return;
                    Native.RunAs(person, "\"" + Uninstaller(its) + "\"" + Silently + " /UNDOING");
                    // It runs from a copy of itself: done once it has deleted this one.
                    if (!Runner.WaitUntil(() => !File.Exists(Uninstaller(its)), 120)) throw new InvalidOperationException("Its uninstaller didn't finish: " + Uninstaller(its));
                }
            }
        }
        catch (Exception e)
        {
            int tries = int.Parse(left["Tries"] ?? "0") + 1;
            left["Tries"] = tries.ToString();
            if (tries < 3) { SayOnce(e.ToString()); return; }
            Say("What's in " + its.Base + " can't be taken away, so it's left: " + e.Message);
        }
        // All that was said too, as what it was said in goes with the old program.
        string said = (stays && File.Exists(Log) ? File.ReadAllText(Log) : "") + DateTime.Now.ToString("s") + " The service is gone, so this one stays." + Environment.NewLine;
        left.Delete();
        if (!stays) return;
        Try(() => As(person, () => { Directory.CreateDirectory(its.Logs); File.AppendAllText(Path.Combine(its.Logs, "move.log"), said); }));
        Try(() => Firewall.Allow(its));
        Tasks.Start(its);
        if (!Runner.WaitUntil(() => Runner.Answers(its), its.StartWithin)) return;
        // The one that runs now, for whatever is left of any other person's.
        journal["MovedToFolder"] = folder;
        journal["MovedTo"] = sid;
    }

    public static bool SettingUp(Settings its)
    {
        System.Threading.Mutex setup;
        try { if (!System.Threading.Mutex.TryOpenExisting(its.SetupLock, out setup)) return false; }
        catch (UnauthorizedAccessException) { return true; }
        setup.Dispose();
        return true;
    }

    // Theirs from before is where it was, and the copy gone: deleted only while it has the move's mark, which the server takes
    // before anything else. Without it one was started on the copy, and may have been used, so it's set aside.
    void PutBack(Native.Person person, Settings its, string before)
    {
        string aside = its.Data + ".tried-" + DateTime.Now.ToString("yyyyMMdd-HHmmss");
        bool kept = false;
        As(person, () =>
        {
            if (Directory.Exists(Copying(its))) Directory.Delete(Copying(its), true);
            // With theirs still where it was, it's theirs that's there.
            if (before != "" && !Directory.Exists(before)) return;
            if (Directory.Exists(its.Data))
            {
                kept = !File.Exists(Path.Combine(its.Data, old.Marker));
                if (kept) Directory.Move(its.Data, aside); else Directory.Delete(its.Data, true);
            }
            if (before != "") Directory.Move(before, its.Data);
        });
        if (kept) Say("The copy it had started on is kept, in " + aside + ".");
    }

    // Made ---------------------------------------------------------------------------------------------------------------

    // The old install goes, by its own uninstaller, which keeps its data. That's never deleted here: it stays as it was on
    // the day, for administrators alone to read, should anything be missed (Setup's last page and Help say where).
    void Finish()
    {
        Settings its = Its();
        if (File.Exists(its.Installing)) throw new InvalidOperationException("It's part way through an update, so the service's files stay for now.");
        if (!NewWorks(its))
        {
            // Uninstalled by hand since: the service is the one that's left.
            if (HasOld(old) && Registered() && File.Exists(Path.Combine(old.OldProgram, @"runtime\bin\java.exe")))
            {
                Say("The new one is gone, so the service starts again.");
                using (RegistryKey key = Service(old, true)) key.SetValue("Start", int.Parse(journal["Start"] ?? "2"), RegistryValueKind.DWord);
                Try(StartService);
            }
            // It had answered on the copy, which its uninstaller kept.
            else if (!HasOld(old) && Directory.Exists(old.OldData)) Journal.SetCopied(old);
            journal.End();
            return;
        }
        if (HasOld(old))
        {
            using (RegistryKey key = Service(old, true))
            {
                if (journal["Start"] == null) journal["Start"] = key.GetValue("Start", 2).ToString();
                key.SetValue("Start", 4, RegistryValueKind.DWord);
            }
            // Running again after a power cut, as it starts with Windows until the line before.
            using (ServiceController service = new ServiceController(old.OldService)) Try(() => StopService(service));
        }
        Cut("disabled");
        // The old install's own update, where that asked for this, has its log to end.
        Runner.WaitUntil(() => !Tasks.Runs(old.OldUpdateTask), 600);
        if (!NewWorks(its)) throw new InvalidOperationException("The new one isn't all there any more.");
        string log = File.Exists(Log) ? File.ReadAllText(Log) : "";
        said.Clear();
        RemoveOld();
        Cut("uninstalled");
        if (Directory.Exists(old.OldData)) Try(ForAdministrators);
        Native.Person person = SignedIn(its.Sid);
        if (Directory.Exists(old.OldData)) Journal.SetCopied(old);
        if (person != null)
            Try(() => As(person, () => File.AppendAllText(Path.Combine(its.Logs, "move.log"), log + string.Join("", said.Select(l => l + Environment.NewLine)))));
        // For what an undone one left another person, whose can then go.
        journal["MovedToFolder"] = journal["LocalAppData"];
        journal["MovedTo"] = its.Sid;
        journal.End();
        Cut("forgotten");
    }

    void RemoveOld()
    {
        string uninstaller = null;
        using (RegistryKey key = Registry.LocalMachine.OpenSubKey(old.OldUninstallKey))
            if (key != null) uninstaller = ((string)key.GetValue("UninstallString", "")).Trim('"');
        if (uninstaller == null && !HasOld(old)) return;
        int tries = int.Parse(journal["Tries"] ?? "0") + 1;
        journal["Tries"] = tries.ToString();
        if (File.Exists(uninstaller) && tries < 3)
        {
            using (Process process = Process.Start(new ProcessStartInfo(uninstaller, "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART") { UseShellExecute = false }))
                process.WaitForExit();
            // It runs from a copy of itself: done once Windows no longer lists it.
            if (!Runner.WaitUntil(() => !Registered() && !HasOld(old), 120)) throw new InvalidOperationException("Its uninstaller didn't finish: " + uninstaller);
            return;
        }
        // One that's gone, or can't: what it would have taken away.
        SayOnce("Taking the old install away without its uninstaller.");
        Runner.EndLeftovers(old.OldProgram);
        if (HasOld(old))
            using (Process sc = Process.Start(new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "sc.exe"), "delete " + old.OldService) { UseShellExecute = false, CreateNoWindow = true }))
                sc.WaitForExit();
        // Still to go, or Setup would take it for one that hasn't moved.
        if (!Runner.WaitUntil(() => !HasOld(old), 10)) throw new InvalidOperationException("Windows didn't take the service away.");
        Tasks.DeleteFolderOf(old.OldUpdateTask);
        Try(() => Firewall.RemoveNamed(old.OldFirewallRule));
        foreach (string shortcut in old.OldShortcuts) File.Delete(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonPrograms), shortcut));
        Registry.LocalMachine.DeleteSubKeyTree(old.OldUninstallKey, false);
    }

    bool Registered() { using (RegistryKey key = Registry.LocalMachine.OpenSubKey(old.OldUninstallKey)) return key != null; }

    void ForAdministrators()
    {
        DirectorySecurity access = new DirectorySecurity();
        access.SetAccessRuleProtection(true, false);
        foreach (string sid in new[] { "S-1-5-18", "S-1-5-32-544" })
            access.AddAccessRule(new FileSystemAccessRule(new SecurityIdentifier(sid), FileSystemRights.FullControl,
                InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, AccessControlType.Allow));
        Directory.SetAccessControl(old.OldData, access);
        // What the server kept to its own account too, or the folder couldn't be read or deleted even by them.
        Native.Enable("SeTakeOwnershipPrivilege");
        Open(old.OldData);
    }

    static void Open(string folder)
    {
        foreach (Native.Found found in Native.Inside(folder))
        {
            string path = Path.Combine(folder, found.Name);
            if (found.Link) continue;
            if (KeptApart(path, found.Folder))
            {
                // The owner first, who may then change the rest.
                FileSystemSecurity owner = found.Folder ? (FileSystemSecurity)new DirectorySecurity() : new FileSecurity();
                owner.SetOwner(new SecurityIdentifier("S-1-5-32-544"));
                SetAccess(path, owner);
                FileSystemSecurity access = found.Folder ? (FileSystemSecurity)new DirectorySecurity() : new FileSecurity();
                access.SetAccessRuleProtection(false, false);
                SetAccess(path, access);
            }
            if (found.Folder) Open(path);
        }
    }

    static bool KeptApart(string path, bool folder)
    {
        try { return (folder ? (FileSystemSecurity)Directory.GetAccessControl(path, AccessControlSections.Access) : File.GetAccessControl(path, AccessControlSections.Access)).AreAccessRulesProtected; }
        catch (UnauthorizedAccessException) { return true; }
    }

    static void SetAccess(string path, FileSystemSecurity access)
    {
        if (access is DirectorySecurity) Directory.SetAccessControl(path, (DirectorySecurity)access); else File.SetAccessControl(path, (FileSecurity)access);
    }

    // The task goes, and the folders it has run from, which takes this having ended: all of the old program's, once it's gone.
    void Leave()
    {
        Tasks.UnregisterMove(old);
        string[] folders = !HasOld(old) ? new[] { old.OldProgram } : Directory.GetDirectories(old.OldProgram, "move-*");
        string remove = string.Join(" & ", folders.Select(f => "rd /s /q \"" + f + "\" 2>nul")), none = string.Join(" ", folders.Select(f => "if not exist \"" + f + "\""));
        string cmd = Path.Combine(Environment.SystemDirectory, "cmd.exe");
        Process.Start(new ProcessStartInfo(cmd, "/d /c \"for /l %i in (1,1,60) do (" + remove + " & " + none + " exit) & ping -n 2 127.0.0.1 >nul\"")
            { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = Environment.SystemDirectory }).Dispose();
    }
}
