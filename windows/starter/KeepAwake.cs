using System.Windows.Forms;

// Keeps the PC from going to sleep while the program runs and it's plugged in, as nothing on the network could reach it
// then (a PC sleeps on its own after a while by default). The screen still sleeps, and a PC on its battery does too. Only
// where the xml has keepawake.
static class KeepAwake
{
    public const uint Continuous = 0x80000000, SystemRequired = 1; // never DisplayRequired (2)

    // What's asked of Windows. Unknown is a PC with no battery to ask about.
    public static uint For(PowerLineStatus power) { return power == PowerLineStatus.Offline ? Continuous : Continuous | SystemRequired; }

    // It holds for as long as the thread that asked lives, so: from the window's, as it opens and whenever the power changes.
    public static void Look() { Native.SetThreadExecutionState(For(SystemInformation.PowerStatus.PowerLineStatus)); }
}
