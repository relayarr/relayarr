using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using Microsoft.Win32;

// The folders a service was given by its Setup, for the person it's moved to (Mover.cs): a folder that Setup made lets
// only the service change what's in it, so without this the person could read it and no more. And for any other program's
// service here that uses the same folders (movedfrom's sharedwith), which may go on as a service after this one has moved.
//
// Only a folder whose own access list names the service, as its Setup writes it: this runs as SYSTEM, and what a settings
// file says is no reason to open any other. Added, never taken away: each keeps who could use it, and what the service made
// in it takes the change too, as it takes its access from the folder.
static class Library
{
    public static void Open(Settings old, string person, Action<string> say)
    {
        List<SecurityIdentifier> who = new List<SecurityIdentifier> { new SecurityIdentifier(person) };
        foreach (string service in old.SharedWith)
            using (RegistryKey key = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\" + service))
                if (key != null) who.Add(Account(service));
        SecurityIdentifier its = Account(old.OldService);
        foreach (string folder in Mover.Folders(old))
        {
            // A share's access is its own to say.
            if (folder.StartsWith(@"\\") || !Directory.Exists(folder)) continue;
            DirectorySecurity access = Directory.GetAccessControl(folder, AccessControlSections.Access);
            if (!Names(access, its)) { say(folder + " never named the service, so it's left as it is."); continue; }
            List<SecurityIdentifier> added = who.Where(one => !Names(access, one)).ToList();
            if (added.Count == 0) continue;
            foreach (SecurityIdentifier one in added)
                access.AddAccessRule(new FileSystemAccessRule(one, FileSystemRights.Modify,
                    InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, AccessControlType.Allow));
            Directory.SetAccessControl(folder, access);
            say(folder + " can now be changed by " + string.Join(", ", added) + " too.");
        }
    }

    // Whether ACCESS, by a rule of the folder's own, lets ONE change what's in it.
    static bool Names(DirectorySecurity access, SecurityIdentifier one)
    {
        return access.GetAccessRules(true, false, typeof(SecurityIdentifier)).Cast<FileSystemAccessRule>().Any(rule =>
            rule.IdentityReference.Equals(one) && rule.AccessControlType == AccessControlType.Allow &&
            (rule.FileSystemRights & FileSystemRights.Modify) == FileSystemRights.Modify &&
            rule.InheritanceFlags == (InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit));
    }

    static SecurityIdentifier Account(string service)
    {
        return (SecurityIdentifier)new NTAccount("NT SERVICE", service).Translate(typeof(SecurityIdentifier));
    }
}
