using System;
using System.Runtime.InteropServices;

// Windows' own functions that what's shared uses, and .NET Framework has no class for.
static class Win32
{
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool AttachConsole(int pid);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool FreeConsole();
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool GenerateConsoleCtrlEvent(uint ctrlEvent, uint group);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetProcessShutdownParameters(uint level, uint flags);
    [DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint state);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] public static extern bool ShutdownBlockReasonCreate(IntPtr window, string reason);
    [DllImport("user32.dll", SetLastError = true)] public static extern bool ShutdownBlockReasonDestroy(IntPtr window);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int RegisterWindowMessageW(string name);

    [StructLayout(LayoutKind.Sequential)] struct WhichIcon { public int Size; public IntPtr Window; public int Id; public Guid Guid; }
    [StructLayout(LayoutKind.Sequential)] struct Box { public int Left, Top, Right, Bottom; }
    [DllImport("shell32.dll")] static extern int Shell_NotifyIconGetRect(ref WhichIcon which, out Box box);

    // Whether the taskbar has an icon, shown or behind its arrow.
    public static bool TaskbarHas(IntPtr window, int id)
    {
        WhichIcon which = new WhichIcon { Window = window, Id = id };
        which.Size = Marshal.SizeOf(which);
        Box box;
        return Shell_NotifyIconGetRect(ref which, out box) >= 0;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern IntPtr GetModuleHandleW(string name);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr LoadImageW(IntPtr module, IntPtr name, uint type, int width, int height, uint flags);
    [DllImport("user32.dll")] public static extern bool DestroyIcon(IntPtr icon);

    // This program's own icon, the one drawn for SIZE; none where it was built without.
    public static IntPtr OwnIcon(int size) { return LoadImageW(GetModuleHandleW(null), new IntPtr(32512), 1, size, size, 0); }

    // Menus as dark as Windows is. No documented way: these have been uxtheme's, by number, since Windows 10 1809, and other
    // programs rely on them. Where they're gone, menus are light.
    [DllImport("uxtheme.dll", EntryPoint = "#135")] static extern int SetPreferredAppMode(int mode);
    [DllImport("uxtheme.dll", EntryPoint = "#104")] static extern void RefreshImmersiveColorPolicyState();
    [DllImport("uxtheme.dll", EntryPoint = "#136")] static extern void FlushMenuThemes();

    public static void MenusAsWindows()
    {
        try
        {
            SetPreferredAppMode(1); // as Windows is
            RefreshImmersiveColorPolicyState();
            FlushMenuThemes();
        }
        catch (EntryPointNotFoundException) { }
    }
}
