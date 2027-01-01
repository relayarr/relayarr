using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;

// The person's own scheduled tasks, which they need no administrator for: one starts the starter as they sign in, and
// one, started only by the program itself, runs its update.
static class Tasks
{
    static dynamic Root()
    {
        dynamic scheduler = Activator.CreateInstance(Type.GetTypeFromProgID("Schedule.Service"));
        scheduler.Connect();
        return scheduler.GetFolder("\\");
    }

    static dynamic New(Settings settings, string description)
    {
        dynamic scheduler = Activator.CreateInstance(Type.GetTypeFromProgID("Schedule.Service"));
        scheduler.Connect();
        dynamic task = scheduler.NewTask(0);
        task.RegistrationInfo.Description = description;
        task.Principal.UserId = settings.Sid;
        task.Principal.LogonType = 3; // in their session, with no password kept
        task.Principal.RunLevel = 0; // never as an administrator
        task.Settings.MultipleInstances = 2; // one at a time
        task.Settings.DisallowStartIfOnBatteries = false;
        task.Settings.StopIfGoingOnBatteries = false;
        task.Settings.Priority = 4; // as a program they start: a task's usual 7 is below normal, and slow on the disk
        return task;
    }

    // False where Windows refuses one, its name in FILE: someone else's has it, which only an administrator can take away.
    public static bool Register(Settings settings, string file)
    {
        try
        {
            // The one that starts it last, so it's never left with only that.
            File.WriteAllText(file, settings.UpdateTask);
            RegisterUpdate(settings);
            File.WriteAllText(file, settings.Task);
            RegisterRun(settings);
            return true;
        }
        catch (UnauthorizedAccessException) { return false; }
        catch (COMException) { return false; }
    }

    // Anyone may make a task here, and a SID is no secret, so one of this name may be someone else's: it goes, and this one
    // is made (2, never updated). Theirs from before is updated (4), so there's always one. Only they, SYSTEM and
    // administrators may change either.
    static void Put(Settings settings, string name, dynamic task)
    {
        string access = "D:P(A;;FA;;;" + settings.Sid + ")(A;;FA;;;SY)(A;;FA;;;BA)";
        for (int i = 0; ; i++)
            try
            {
                bool theirs = IsTheirs(settings, name);
                if (!theirs) Delete(name);
                Root().RegisterTaskDefinition(name, task, theirs ? 4 : 2, null, null, 3, access);
                return;
            }
            catch (COMException) { if (i == 4) throw; } // made or gone just then
    }

    // By its owner, which is the administrators' where the person ran Setup as one.
    static bool IsTheirs(Settings settings, string name)
    {
        try
        {
            SecurityIdentifier owner = new RawSecurityDescriptor((string)Root().GetTask(name).GetSecurityDescriptor(1)).Owner;
            return owner != null && (owner.Value == settings.Sid || owner.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid) || owner.IsWellKnown(WellKnownSidType.LocalSystemSid));
        }
        catch (FileNotFoundException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
    }

    // On from now: while Setup still puts files in place it holds the starter's lock, so what this starts ends at once.
    static void RegisterRun(Settings settings)
    {
        dynamic task = New(settings, settings.Description);
        task.Settings.ExecutionTimeLimit = "PT0S"; // for as long as they're signed in
        dynamic signIn = task.Triggers.Create(9);
        signIn.UserId = settings.Sid;
        // Every five minutes, ignored while it runs: back after something ended the starter itself.
        dynamic again = task.Triggers.Create(1);
        again.StartBoundary = DateTime.Now.ToString("s");
        again.Repetition.Interval = "PT5M";
        dynamic action = task.Actions.Create(0);
        action.Path = Path.Combine(settings.Base, settings.Id + ".exe");
        action.Arguments = "run";
        Put(settings, settings.Task, task);
    }

    static void RegisterUpdate(Settings settings)
    {
        dynamic update = New(settings, settings.Description);
        update.Settings.ExecutionTimeLimit = "PT1H";
        dynamic run = update.Actions.Create(0);
        string system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        run.Path = Path.Combine(system, "conhost.exe"); // so PowerShell shows no window
        run.Arguments = "--headless \"" + Path.Combine(system, @"WindowsPowerShell\v1.0\powershell.exe") +
            "\" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"" + settings.UpdateScript + "\"";
        Put(settings, settings.UpdateTask, update);
    }

    public static void Unregister(Settings settings)
    {
        foreach (string name in new[] { settings.Task, settings.UpdateTask })
            try { Delete(name); }
            catch (UnauthorizedAccessException) { } // someone else's has the name, and theirs was never made
    }

    static void Delete(string name) { try { Root().DeleteTask(name, 0); } catch (FileNotFoundException) { } catch (DirectoryNotFoundException) { } }

    // The move from the service, as SYSTEM and apart from whoever asked for it: a sign-out can't end it, nor Setup, and it
    // isn't in the job an update script's Start-Process -Wait puts what it runs in, which all has to be in one session. Run
    // again as the PC starts, as someone signs in and every five minutes, until there's nothing left of it to do.
    static string MoveTask(Settings settings) { return settings.Id + "-Move"; }

    public static void RegisterMove(Settings settings, string exe)
    {
        dynamic task = New(settings, settings.Description);
        task.Principal.UserId = "SYSTEM";
        task.Principal.LogonType = 5;
        task.Principal.RunLevel = 1;
        task.Settings.ExecutionTimeLimit = "PT0S"; // a big library on a slow disk takes as long as it takes
        task.Triggers.Create(8);
        task.Triggers.Create(9);
        dynamic again = task.Triggers.Create(1);
        again.StartBoundary = DateTime.Now.AddMinutes(5).ToString("s");
        again.Repetition.Interval = "PT5M";
        dynamic action = task.Actions.Create(0);
        action.Path = exe;
        action.Arguments = "carry-on";
        // Anyone may make a task here, so one of this name may be someone's own, which they could turn off: it goes, and this
        // one is made (2, never updated), for SYSTEM and administrators alone to change.
        for (int i = 0; ; i++)
            try
            {
                Delete(MoveTask(settings));
                Root().RegisterTaskDefinition(MoveTask(settings), task, 2, "SYSTEM", null, 5, "O:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)");
                return;
            }
            catch (COMException) { if (i == 4) throw; } // made again just then
    }

    public static void RunMove(Settings settings) { Root().GetTask(MoveTask(settings)).Run(null); }
    public static void UnregisterMove(Settings settings) { Delete(MoveTask(settings)); }
    public static bool Has(string name) { try { return Root().GetTask(name) != null; } catch (FileNotFoundException) { return false; } }

    // Running, or about to (queued).
    public static bool Runs(string path)
    {
        try { int state = Root().GetTask(path).State; return state == 4 || state == 2; }
        catch (FileNotFoundException) { return false; }
        catch (DirectoryNotFoundException) { return false; }
    }

    // PATH's task, and the folder it's alone in.
    public static void DeleteFolderOf(string path)
    {
        Delete(path);
        try { Root().DeleteFolder(Path.GetDirectoryName(path), 0); }
        catch (FileNotFoundException) { }
        catch (DirectoryNotFoundException) { }
        catch (COMException) { } // not empty: something else's
    }

    public static void Start(Settings settings) { Root().GetTask(settings.Task).Run(null); }

    public static void Update(Settings settings)
    {
        try { Root().GetTask(settings.UpdateTask).Run(null); }
        catch (FileNotFoundException) { }
        catch (COMException) { }
    }

    // Ends the starter, whoever's: what it runs stops once it's gone.
    public static void End(Settings settings)
    {
        var ending = new System.Collections.Generic.List<int>();
        try
        {
            dynamic task = Root().GetTask(settings.Task);
            try { foreach (dynamic running in task.GetInstances(0)) ending.Add((int)running.EnginePID); }
            catch (COMException) { } // one that ended just then
            task.Stop(0);
        }
        catch (FileNotFoundException) { }
        // Gone, not only told to go: until then it has its log open, and so the data's folder, which is moved next.
        foreach (int pid in ending)
            try { using (var process = System.Diagnostics.Process.GetProcessById(pid)) process.WaitForExit(10000); }
            catch (System.ArgumentException) { }
        for (int i = 0; i < 20 && System.Linq.Enumerable.Any(Native.Listening(settings.Port), pid => Runner.IsFrom(settings.Base, pid)); i++) System.Threading.Thread.Sleep(500);
        Runner.EndLeftovers(settings);
    }
}
