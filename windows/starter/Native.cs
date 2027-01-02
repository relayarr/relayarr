using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using Microsoft.Win32.SafeHandles;

// Windows' own functions that .NET Framework has no class for.
static class Native
{
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool AttachConsole(int pid);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool FreeConsole();
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool GenerateConsoleCtrlEvent(uint ctrlEvent, uint group);
    [DllImport("kernel32.dll", SetLastError = true)] public static extern bool SetProcessShutdownParameters(uint level, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] public static extern bool ShutdownBlockReasonCreate(IntPtr window, string reason);
    [DllImport("user32.dll", SetLastError = true)] public static extern bool ShutdownBlockReasonDestroy(IntPtr window);

    public const int ERROR_CANCELLED = 1223;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct ShellInfo
    {
        public int Size; public uint Mask; public IntPtr Window; public string Verb, File, Parameters, Folder; public int Show;
        public IntPtr Instance, IdList; public string Class; public IntPtr ClassKey; public uint HotKey; public IntPtr Icon, Process;
    }
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool ShellExecuteExW(ref ShellInfo info);
    [DllImport("kernel32.dll")] static extern uint WaitForSingleObject(IntPtr handle, uint ms);
    [DllImport("kernel32.dll")] static extern bool GetExitCodeProcess(IntPtr process, out uint code);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);

    // Runs FILE as an administrator, Windows asking in front of WINDOW (Setup's), and waits. Its exit code, or
    // ERROR_CANCELLED when they said no.
    public static int RunElevated(string file, string parameters, IntPtr window)
    {
        ShellInfo info = new ShellInfo();
        info.Size = Marshal.SizeOf(typeof(ShellInfo));
        info.Mask = 0x40 | 0x100 | 0x400; // the process's handle; wait for the prompt; no message boxes of its own
        info.Window = window;
        info.Verb = "runas";
        info.File = file;
        info.Parameters = parameters;
        if (!ShellExecuteExW(ref info)) return Marshal.GetLastWin32Error();
        try
        {
            WaitForSingleObject(info.Process, 0xFFFFFFFF);
            uint code;
            GetExitCodeProcess(info.Process, out code);
            return (int)code;
        }
        finally { CloseHandle(info.Process); }
    }

    // Privileges -----------------------------------------------------------------------------------------------------

    [StructLayout(LayoutKind.Sequential, Pack = 4)] struct Privilege { public int Count; public long Luid; public int Attributes; }
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool LookupPrivilegeValueW(string system, string name, out long luid);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool AdjustTokenPrivileges(IntPtr token, bool disableAll, ref Privilege state, int length, IntPtr previous, IntPtr returned);
    [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();

    public static void Enable(string privilege)
    {
        IntPtr token;
        if (!OpenProcessToken(GetCurrentProcess(), 0x28, out token)) throw new Win32Exception();
        try
        {
            Privilege state = new Privilege();
            state.Count = 1;
            state.Attributes = 2;
            if (!LookupPrivilegeValueW(null, privilege, out state.Luid)) throw new Win32Exception();
            AdjustTokenPrivileges(token, false, ref state, 0, IntPtr.Zero, IntPtr.Zero);
            int error = Marshal.GetLastWin32Error();
            if (error != 0) throw new Win32Exception(error);
        }
        finally { CloseHandle(token); }
    }

    // People ---------------------------------------------------------------------------------------------------------

    [DllImport("advapi32.dll", SetLastError = true)] static extern bool DuplicateTokenEx(IntPtr token, uint access, IntPtr attributes, int level, int type, out IntPtr copy);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool GetTokenInformation(IntPtr token, int what, out int value, int length, out int returned);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool GetTokenInformation(IntPtr token, int what, IntPtr value, int length, out int returned);
    [DllImport("wtsapi32.dll", SetLastError = true)] static extern bool WTSEnumerateSessionsW(IntPtr server, int reserved, int version, out IntPtr sessions, out int count);
    [DllImport("wtsapi32.dll")] static extern void WTSFreeMemory(IntPtr memory);
    [DllImport("wtsapi32.dll", SetLastError = true)] static extern bool WTSQueryUserToken(int session, out IntPtr token);
    [DllImport("shell32.dll")] static extern int SHGetKnownFolderPath([MarshalAs(UnmanagedType.LPStruct)] Guid folder, uint flags, IntPtr token, out IntPtr path);

    // Someone signed in to this PC: their token, as the move writes in their profile and runs their Setup.
    public sealed class Person
    {
        public IntPtr Token;
        public WindowsIdentity Identity;
        public string Sid { get { return Identity.User.Value; } }
        public string Name { get { return Identity.Name; } }
        public bool Administrator
        {
            get
            {
                // Signed in, an administrator's token is the limited half of theirs; with UAC off, it's whole.
                int type, length;
                GetTokenInformation(Token, 18, out type, 4, out length); // TokenElevationType
                return type != 1 || new WindowsPrincipal(Identity).IsInRole(WindowsBuiltInRole.Administrator);
            }
        }
        public string LocalAppData
        {
            get
            {
                IntPtr path;
                int result = SHGetKnownFolderPath(new Guid("F1B32785-6FBA-4FCF-9D55-7B8E7F157091"), 0, Token, out path);
                if (result != 0) Marshal.ThrowExceptionForHR(result);
                try { return Marshal.PtrToStringUni(path); } finally { Marshal.FreeCoTaskMem(path); }
            }
        }

        public Person(IntPtr token)
        {
            // An impersonation token of theirs, whatever kind it came as.
            if (!DuplicateTokenEx(token, 0x2000000, IntPtr.Zero, 2, 1, out Token)) throw new Win32Exception();
            Identity = new WindowsIdentity(Token);
        }
    }

    // Whose process it is, all that an administrator who isn't them may ask of it: only SYSTEM may have their token.
    public static string SidRunning(int pid)
    {
        using (System.Diagnostics.Process process = System.Diagnostics.Process.GetProcessById(pid))
        {
            IntPtr token;
            if (!OpenProcessToken(process.Handle, 8, out token)) throw new Win32Exception(); // query
            IntPtr user = Marshal.AllocHGlobal(256); // a SID is at most 68 bytes
            try
            {
                int length;
                if (!GetTokenInformation(token, 1, user, 256, out length)) throw new Win32Exception(); // TokenUser
                return new SecurityIdentifier(Marshal.ReadIntPtr(user)).Value;
            }
            finally { Marshal.FreeHGlobal(user); CloseHandle(token); }
        }
    }

    public static Person PersonRunning(int pid)
    {
        Enable("SeDebugPrivilege");
        using (System.Diagnostics.Process process = System.Diagnostics.Process.GetProcessById(pid))
        {
            IntPtr token;
            if (!OpenProcessToken(process.Handle, 0xA, out token)) throw new Win32Exception(); // duplicate, query
            try { return new Person(token); } finally { CloseHandle(token); }
        }
    }

    public static System.Collections.Generic.List<Person> PeopleSignedIn()
    {
        var people = new System.Collections.Generic.List<Person>();
        IntPtr sessions;
        int count;
        if (!WTSEnumerateSessionsW(IntPtr.Zero, 0, 1, out sessions, out count)) throw new Win32Exception();
        try
        {
            int size = IntPtr.Size * 3; // the session's number, its name, its state
            for (int i = 0; i < count; i++)
            {
                IntPtr token;
                if (!WTSQueryUserToken(Marshal.ReadInt32(sessions, i * size), out token)) continue; // nobody in it
                try { people.Add(new Person(token)); } finally { CloseHandle(token); }
            }
        }
        finally { WTSFreeMemory(sessions); }
        return people;
    }

    public static bool IsSignedIn(string sid)
    {
        bool there = false;
        foreach (Person person in PeopleSignedIn())
        {
            there |= person.Sid == sid;
            person.Identity.Dispose();
            CloseHandle(person.Token);
        }
        return there;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct StartupInfo
    {
        public int Size; public string Reserved, Desktop, Title; public int X, Y, Width, Height, CharsX, CharsY, Fill, Flags;
        public short Show, Reserved2; public IntPtr Reserved3, Input, Output, Error;
    }
    [StructLayout(LayoutKind.Sequential)] struct ProcessInfo { public IntPtr Process, Thread; public int Pid, Tid; }
    [DllImport("userenv.dll", SetLastError = true)] static extern bool CreateEnvironmentBlock(out IntPtr environment, IntPtr token, bool inherit);
    [DllImport("userenv.dll")] static extern bool DestroyEnvironmentBlock(IntPtr environment);
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool CreateProcessAsUserW(IntPtr token, string file, StringBuilder command, IntPtr processAttributes, IntPtr threadAttributes,
        bool inherit, uint flags, IntPtr environment, string folder, ref StartupInfo startup, out ProcessInfo process);

    // Runs COMMAND as PERSON, in their own session, and waits for it. Only SYSTEM can.
    public static int RunAs(Person person, string command)
    {
        IntPtr primary, environment;
        if (!DuplicateTokenEx(person.Token, 0x2000000, IntPtr.Zero, 2, 1, out primary)) throw new Win32Exception();
        if (!CreateEnvironmentBlock(out environment, primary, false)) throw new Win32Exception();
        StartupInfo startup = new StartupInfo();
        startup.Size = Marshal.SizeOf(typeof(StartupInfo));
        startup.Desktop = "winsta0\\default";
        ProcessInfo process;
        try
        {
            if (!CreateProcessAsUserW(primary, null, new StringBuilder(command), IntPtr.Zero, IntPtr.Zero, false, 0x400 | 0x8000000, environment, null, ref startup, out process))
                throw new Win32Exception();
        }
        finally { DestroyEnvironmentBlock(environment); CloseHandle(primary); }
        CloseHandle(process.Thread);
        WaitForSingleObject(process.Process, 0xFFFFFFFF);
        uint code;
        GetExitCodeProcess(process.Process, out code);
        CloseHandle(process.Process);
        return (int)code;
    }

    // Files, read whatever their access list says (SeBackupPrivilege: what the service kept to itself) ------------------

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode, Pack = 4)]
    public struct Found
    {
        public uint Attributes; public long Created, Accessed, Written; public uint SizeHigh, SizeLow, Reserved0, Reserved1;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)] public string Name;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 14)] public string ShortName;
        public long Size { get { return ((long)SizeHigh << 32) | SizeLow; } }
        public bool Folder { get { return (Attributes & 0x10) != 0; } }
        // A link to somewhere else (a junction, a symbolic link), not a file Windows keeps another way (Data Deduplication's).
        public bool Link { get { return Other && (Reserved0 & 0x20000000) != 0; } }
        public bool Other { get { return (Attributes & 0x400) != 0; } }
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern IntPtr FindFirstFileW(string pattern, out Found found);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool FindNextFileW(IntPtr search, out Found found);
    [DllImport("kernel32.dll")] static extern bool FindClose(IntPtr search);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern SafeFileHandle CreateFileW(string path, uint access, uint share, IntPtr security, uint how, uint flags, IntPtr template);

    public static System.Collections.Generic.List<Found> Inside(string folder)
    {
        var all = new System.Collections.Generic.List<Found>();
        Found found;
        IntPtr search = FindFirstFileW(@"\\?\" + folder + @"\*", out found);
        if (search == new IntPtr(-1)) throw new Win32Exception(Marshal.GetLastWin32Error(), "Couldn't look in " + folder);
        try
        {
            do { if (found.Name != "." && found.Name != "..") all.Add(found); } while (FindNextFileW(search, out found));
            if (Marshal.GetLastWin32Error() != 18) throw new Win32Exception(); // no more files
        }
        finally { FindClose(search); }
        return all;
    }

    public static System.IO.FileStream OpenForBackup(string path, Found found)
    {
        // Backup semantics, in order, and a link itself rather than what it points at, should one have been put there since.
        uint flags = 0x2000000 | 0x8000000 | (found.Other ? 0 : 0x200000u);
        SafeFileHandle file = CreateFileW(@"\\?\" + path, 0x80000000, 7, IntPtr.Zero, 3, flags, IntPtr.Zero);
        if (file.IsInvalid) throw new Win32Exception(Marshal.GetLastWin32Error(), "Couldn't read " + path);
        return new System.IO.FileStream(file, System.IO.FileAccess.Read, 1 << 16);
    }

    // Access lists, by handle: whatever a path leads to by then, what's read and what's written are the same thing's ----

    [StructLayout(LayoutKind.Sequential)] struct AttributeTag { public uint Attributes, Tag; }
    [StructLayout(LayoutKind.Sequential)] struct NtString { public ushort Length, Most; public IntPtr Text; }
    [StructLayout(LayoutKind.Sequential)] struct NtObject { public int Length; public IntPtr Root, Name; public uint Attributes; public IntPtr Security, Quality; }
    [StructLayout(LayoutKind.Sequential)] struct NtStatus { public IntPtr Status, Information; }
    [DllImport("ntdll.dll")] static extern int NtOpenFile(out SafeFileHandle file, uint access, ref NtObject what, out NtStatus status, uint share, uint options);
    [DllImport("ntdll.dll")] static extern int RtlNtStatusToDosError(int status);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool GetFileInformationByHandleEx(SafeFileHandle file, int what, IntPtr into, int size);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool GetFileInformationByHandleEx(SafeFileHandle file, int what, out AttributeTag into, int size);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool GetKernelObjectSecurity(SafeFileHandle file, uint what, byte[] into, int size, out int needed);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool SetKernelObjectSecurity(SafeFileHandle file, uint what, byte[] security);

    const uint ToReadAndSetAccess = 0x160081; // look inside, its attributes, READ_CONTROL, WRITE_DAC, SYNCHRONIZE

    // What PATH names, and never what it points at.
    public static SafeFileHandle OpenItself(string path)
    {
        SafeFileHandle file = CreateFileW(@"\\?\" + path, ToReadAndSetAccess, 7, IntPtr.Zero, 3, 0x2000000 | 0x200000, IntPtr.Zero);
        if (file.IsInvalid) throw new Win32Exception(Marshal.GetLastWin32Error());
        return file;
    }

    // NAME in the very folder that's open, wherever that is by now.
    public static SafeFileHandle OpenIn(SafeFileHandle folder, string name)
    {
        IntPtr text = Marshal.StringToHGlobalUni(name), named = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(NtString)));
        bool held = false;
        try
        {
            folder.DangerousAddRef(ref held);
            Marshal.StructureToPtr(new NtString { Length = (ushort)(name.Length * 2), Most = (ushort)(name.Length * 2), Text = text }, named, false);
            NtObject what = new NtObject { Length = Marshal.SizeOf(typeof(NtObject)), Root = folder.DangerousGetHandle(), Name = named };
            SafeFileHandle file;
            NtStatus status;
            int code = NtOpenFile(out file, ToReadAndSetAccess, ref what, out status, 7, 0x20 | 0x4000 | 0x200000); // synchronous, for backup, a link itself
            if (code < 0) throw new Win32Exception(RtlNtStatusToDosError(code));
            return file;
        }
        finally
        {
            if (held) folder.DangerousRelease();
            Marshal.FreeHGlobal(named);
            Marshal.FreeHGlobal(text);
        }
    }

    public static bool IsLink(SafeFileHandle file, out bool folder)
    {
        AttributeTag said;
        if (!GetFileInformationByHandleEx(file, 9, out said, Marshal.SizeOf(typeof(AttributeTag)))) throw new Win32Exception();
        folder = (said.Attributes & 0x10) != 0;
        return (said.Attributes & 0x400) != 0 && (said.Tag & 0x20000000) != 0;
    }

    public static System.Collections.Generic.List<string> Names(SafeFileHandle folder)
    {
        var all = new System.Collections.Generic.List<string>();
        const int size = 1 << 16;
        IntPtr into = Marshal.AllocHGlobal(size);
        try
        {
            for (int what = 15; GetFileInformationByHandleEx(folder, what, into, size); what = 14) // from the start, then on
                for (int at = 0, next = -1; next != 0; at += next)
                {
                    next = Marshal.ReadInt32(into, at);
                    string name = Marshal.PtrToStringUni(IntPtr.Add(into, at + 68), Marshal.ReadInt32(into, at + 60) / 2);
                    if (name != "." && name != "..") all.Add(name);
                }
            if (Marshal.GetLastWin32Error() != 18) throw new Win32Exception(); // no more files
        }
        finally { Marshal.FreeHGlobal(into); }
        return all;
    }

    public static System.Security.AccessControl.RawSecurityDescriptor Access(SafeFileHandle file)
    {
        int needed;
        GetKernelObjectSecurity(file, 4, null, 0, out needed);
        byte[] said = new byte[needed];
        if (!GetKernelObjectSecurity(file, 4, said, needed, out needed)) throw new Win32Exception();
        return new System.Security.AccessControl.RawSecurityDescriptor(said, 0);
    }

    // Whose PATH itself is, or null where not even a backup may look (SeBackupPrivilege).
    public static SecurityIdentifier Owner(string path)
    {
        using (SafeFileHandle file = CreateFileW(@"\\?\" + path, 0x20000, 7, IntPtr.Zero, 3, 0x2000000 | 0x200000, IntPtr.Zero))
        {
            if (file.IsInvalid) return null;
            int needed;
            GetKernelObjectSecurity(file, 1, null, 0, out needed);
            byte[] said = new byte[needed];
            return GetKernelObjectSecurity(file, 1, said, needed, out needed) ? new System.Security.AccessControl.RawSecurityDescriptor(said, 0).Owner : null;
        }
    }

    // For this one alone: nothing inside is changed with it. What it takes from the folder above stays marked as that.
    public static void SetAccess(SafeFileHandle file, System.Security.AccessControl.RawSecurityDescriptor access)
    {
        if ((access.ControlFlags & System.Security.AccessControl.ControlFlags.DiscretionaryAclAutoInherited) != 0)
            access.SetFlags(access.ControlFlags | System.Security.AccessControl.ControlFlags.DiscretionaryAclAutoInheritRequired);
        byte[] said = new byte[access.BinaryLength];
        access.GetBinaryForm(said, 0);
        if (!SetKernelObjectSecurity(file, 4, said)) throw new Win32Exception();
    }

    // NT SERVICE\NAME's, which Windows works out from the name, so it's known with the service gone too.
    public static SecurityIdentifier ServiceSid(string name)
    {
        using (var sha1 = System.Security.Cryptography.SHA1.Create())
        {
            byte[] hash = sha1.ComputeHash(Encoding.Unicode.GetBytes(name.ToUpperInvariant()));
            string sid = "S-1-5-80";
            for (int i = 0; i < 20; i += 4) sid += "-" + BitConverter.ToUInt32(hash, i);
            return new SecurityIdentifier(sid);
        }
    }

    [DllImport("kernel32.dll", SetLastError = true)] static extern bool FlushFileBuffers(SafeFileHandle file);

    // Everything written to PATH's drive so far, on the disk: once for all of a copy, as each file's own would take a slow
    // disk minutes.
    public static void FlushDrive(string path)
    {
        string drive = @"\\.\" + System.IO.Path.GetPathRoot(path).TrimEnd('\\');
        using (SafeFileHandle volume = CreateFileW(drive, 0xC0000000, 3, IntPtr.Zero, 3, 0, IntPtr.Zero))
            if (volume.IsInvalid || !FlushFileBuffers(volume)) throw new Win32Exception(Marshal.GetLastWin32Error(), "Couldn't flush " + drive);
    }

    // Who listens ------------------------------------------------------------------------------------------------------

    [DllImport("iphlpapi.dll")] static extern uint GetExtendedTcpTable(IntPtr table, ref int size, bool order, int family, int what, uint reserved);

    [DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint state);

    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr OpenProcess(uint access, bool inherit, int pid);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool QueryFullProcessImageNameW(IntPtr process, int flags, StringBuilder path, ref int length);

    // What to call the program PID is, for someone who is to close it: "Its name (its.exe)", or its file's name alone. Null
    // for Windows' own, which answer for other programs and say nothing of which.
    public static string ProgramOf(int pid)
    {
        string file, title = null;
        try { using (var process = System.Diagnostics.Process.GetProcessById(pid)) file = process.ProcessName + ".exe"; }
        catch (ArgumentException) { return null; } // gone meanwhile
        catch (InvalidOperationException) { return null; }
        if (pid <= 4 || file.Equals("svchost.exe", StringComparison.OrdinalIgnoreCase)) return null;
        IntPtr opened = OpenProcess(0x1000, false, pid); // what anyone may ask of most programs, another person's too
        if (opened != IntPtr.Zero)
            try
            {
                StringBuilder path = new StringBuilder(32768);
                int length = path.Capacity;
                if (QueryFullProcessImageNameW(opened, 0, path, ref length)) title = System.Diagnostics.FileVersionInfo.GetVersionInfo(path.ToString()).FileDescription;
            }
            catch (System.IO.IOException) { } // its file is gone
            finally { CloseHandle(opened); }
        title = title == null ? "" : System.Text.RegularExpressions.Regex.Replace(title, @"\s+", " ").Trim();
        return title == "" || title.Equals(file, StringComparison.OrdinalIgnoreCase) ? file : title + " (" + file + ")";
    }

    // The programs listening on PORT, by their process's number, on any of the PC's addresses.
    public static System.Collections.Generic.List<int> Listening(int port) { return Listening(port, null); }
    // Or on the one address ONLY, where that isn't null.
    public static System.Collections.Generic.List<int> Listening(int port, System.Net.IPAddress only) { return Listeners(only).FindAll(l => l.Key == port).ConvertAll(l => l.Value); }

    // Every port listened on, and by which process.
    public static System.Collections.Generic.List<System.Collections.Generic.KeyValuePair<int, int>> Listeners() { return Listeners(null); }
    static System.Collections.Generic.List<System.Collections.Generic.KeyValuePair<int, int>> Listeners(System.Net.IPAddress only)
    {
        var found = new System.Collections.Generic.List<System.Collections.Generic.KeyValuePair<int, int>>();
        // Each family's rows: how long one is, and where its port, its process and its address are in it, and how long that is.
        foreach (int[] rows in new[] { new[] { 2, 24, 8, 20, 4, 4 }, new[] { 23, 56, 20, 52, 0, 16 } })
        {
            int size = 0;
            GetExtendedTcpTable(IntPtr.Zero, ref size, false, rows[0], 3, 0);
            IntPtr table = Marshal.AllocHGlobal(size += 4096); // a few more may come meanwhile
            try
            {
                uint result = GetExtendedTcpTable(table, ref size, false, rows[0], 3, 0); // TCP_TABLE_OWNER_PID_LISTENER
                if (result != 0) throw new Win32Exception((int)result);
                for (int i = 0, count = Marshal.ReadInt32(table); i < count; i++)
                {
                    int row = 4 + i * rows[1];
                    byte[] address = new byte[rows[5]];
                    Marshal.Copy(IntPtr.Add(table, row + rows[4]), address, 0, address.Length);
                    if (only != null && !System.Linq.Enumerable.SequenceEqual(address, only.GetAddressBytes())) continue;
                    int its = Marshal.ReadByte(table, row + rows[2]) << 8 | Marshal.ReadByte(table, row + rows[2] + 1);
                    found.Add(new System.Collections.Generic.KeyValuePair<int, int>(its, Marshal.ReadInt32(table, row + rows[3])));
                }
            }
            finally { Marshal.FreeHGlobal(table); }
        }
        return found;
    }
}
