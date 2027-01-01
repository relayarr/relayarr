using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using Microsoft.Win32;
using Microsoft.Win32.SafeHandles;

// The folders a service was given by its Setup, for the person it's moved to (Mover.cs): a folder that Setup made lets
// only the service change what's in it, so without this the person could read it and no more. And for any other program's
// service here that uses the same folders (movedfrom's sharedwith), which may go on as a service after this one has moved.
//
// This runs as SYSTEM, in folders other people of the PC may be able to rename or swap for a link meanwhile, and what a
// settings file says is no reason to open any folder. So each one, and each thing in it, is opened once, never through a
// link, and its access list is read and written by that handle alone; and only where that very list names the service, as its
// Setup writes it, is anyone added to it, beside the service and with what it has. Nobody is taken away.
static class Library
{
    public static void Open(Settings old, string person, Action<string> say)
    {
        List<SecurityIdentifier> who = new List<SecurityIdentifier> { new SecurityIdentifier(person) };
        foreach (string service in old.SharedWith)
            using (RegistryKey key = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\" + service))
                if (key != null) who.Add(Native.ServiceSid(service));
        foreach (string folder in Mover.Folders(old))
        {
            // A share's access is its own to say.
            if (folder.StartsWith(@"\\") || !System.IO.Directory.Exists(folder)) continue;
            try { Open(folder, Native.ServiceSid(old.OldService), who, say); }
            catch (Win32Exception e) { say(folder + " is left as it is: " + e.Message); }
        }
    }

    // As Windows writes it: D:/Media is read as D:\Media by everything but \\?\.
    public static string Full(string folder)
    {
        try { folder = System.IO.Path.IsPathRooted(folder) ? System.IO.Path.GetFullPath(folder) : folder; }
        catch (ArgumentException) { }
        catch (NotSupportedException) { }
        catch (System.IO.PathTooLongException) { }
        return folder.Length > 3 ? folder.TrimEnd('\\') : folder;
    }

    public static void Open(string folder, SecurityIdentifier service, List<SecurityIdentifier> who, Action<string> say)
    {
        folder = Full(folder);
        using (SafeFileHandle at = Native.OpenItself(folder))
        {
            bool isFolder;
            if (Native.IsLink(at, out isFolder) || !isFolder) { say(folder + " is a link, so it's left as it is."); return; }
            List<string> added = new List<string>();
            int left = 0;
            // Its own rule, not one it takes from a folder above, which would go again with the next change there.
            if (!Add(at, service, who, false, added)) { if (!HasAll(at, who)) say(folder + " never named the service, so it's left as it is."); return; }
            Inside(at, service, who, ref left);
            if (added.Count > 0) say(folder + " can now be changed by " + string.Join(", ", added) + " too.");
            if (left > 0) say(left + " of the things in " + folder + " couldn't be changed, and are left as they are.");
        }
    }

    // What takes its access from the folder, as Windows itself would pass the change on, but by each one's own handle.
    static void Inside(SafeFileHandle folder, SecurityIdentifier service, List<SecurityIdentifier> who, ref int left)
    {
        foreach (string name in Native.Names(folder))
            try
            {
                using (SafeFileHandle at = Native.OpenIn(folder, name))
                {
                    bool isFolder;
                    if (Native.IsLink(at, out isFolder) || !Add(at, service, who, true, null)) continue;
                    if (isFolder) Inside(at, service, who, ref left);
                }
            }
            catch (Win32Exception) { left++; } // gone meanwhile, or kept apart by someone
    }

    // Whether it names SERVICE, by a rule of its own or by one it INHERITED. Then each of WHO has the same, right beside it.
    static bool Add(SafeFileHandle at, SecurityIdentifier service, List<SecurityIdentifier> who, bool inherited, List<string> added)
    {
        RawSecurityDescriptor access = Native.Access(at);
        RawAcl list = access.DiscretionaryAcl;
        int found = -1;
        for (int i = 0; list != null && i < list.Count && found < 0; i++)
            if (Lets(list[i], service) && ((list[i].AceFlags & AceFlags.Inherited) != 0) == inherited) found = i;
        if (found < 0) return false;
        CommonAce its = (CommonAce)list[found];
        bool changed = false;
        foreach (SecurityIdentifier one in who)
        {
            if (Has(list, one)) continue;
            list.InsertAce(found + 1, new CommonAce(its.AceFlags, its.AceQualifier, its.AccessMask, one, false, null));
            if (added != null) added.Add(one.Value);
            changed = true;
        }
        if (changed) Native.SetAccess(at, access);
        return true;
    }

    static bool HasAll(SafeFileHandle at, List<SecurityIdentifier> who)
    {
        RawAcl list = Native.Access(at).DiscretionaryAcl;
        return list == null || who.All(one => Has(list, one));
    }

    static bool Has(RawAcl list, SecurityIdentifier one)
    {
        foreach (GenericAce rule in list) if (Lets(rule, one)) return true;
        return false;
    }

    // Lets ONE change it, and, of a folder, all that's in it.
    static bool Lets(GenericAce rule, SecurityIdentifier one)
    {
        CommonAce its = rule as CommonAce;
        return its != null && its.AceQualifier == AceQualifier.AccessAllowed && !its.IsCallback && its.SecurityIdentifier == one &&
            (its.AceFlags & AceFlags.InheritOnly) == 0 && (its.AccessMask & (int)FileSystemRights.Modify) == (int)FileSystemRights.Modify;
    }
}
