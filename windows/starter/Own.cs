using System;
using System.IO;
using System.Threading;

// What shared\ asks of this program: Relayarr's own answers.
static class Own
{
    // Not while the service it was before hasn't been moved.
    public static bool MayRun(Settings settings) { return !Journal.Held(settings); }

    // Before each start, and each minute it runs.
    public static void Look(Settings settings)
    {
        Repair(settings);
        SayAgain(settings);
    }

    static DateTime repairNext;
    static TimeSpan repairWait = TimeSpan.FromSeconds(30);

    // An update that was cut off left its files half replaced: it's made again, which stops this one. Asked for again while
    // they're still like that, as it needs the network, which may not be up as they sign in: in half a minute, then
    // twice as long each time, to an hour.
    static void Repair(Settings settings)
    {
        if (!File.Exists(settings.Installing) || DateTime.UtcNow < repairNext) return;
        Tasks.Update(settings);
        repairNext = DateTime.UtcNow + repairWait;
        repairWait = TimeSpan.FromSeconds(Math.Min(3600, repairWait.TotalSeconds * 2));
    }

    static EventWaitHandle again; // kept for as long as this runs, as others open it by its name
    static DateTime started;

    // Says it's started again, soon after it last was: a Setup that waits for it then knows it ends, rather than takes long.
    static void SayAgain(Settings settings)
    {
        bool runs = Runner.Runs(settings), soon = DateTime.UtcNow - started < TimeSpan.FromMinutes(11);
        if (again == null) again = new EventWaitHandle(false, EventResetMode.ManualReset, settings.AgainEvent);
        if (!soon) again.Reset();
        else if (!runs) again.Set();
        if (!runs) started = DateTime.UtcNow;
    }

    // What keeps it from starting, for its icon's menu; null where nothing does.
    public static string WhyNot(Settings settings)
    {
        Taken taken = Runner.PortTaken(settings);
        return taken == null ? null
            : taken.Kind == Taken.BySomeoneElses ? "Someone else on this PC is running " + settings.Name
            : (taken.Kind == Taken.ByWindows ? "Windows is holding" : (taken.By ?? "Another program") + " is using") + " port " + taken.Port;
    }
}
