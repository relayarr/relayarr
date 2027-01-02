using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security.Principal;
using System.Xml.Linq;

// What the starter runs and where, read from the .xml beside it, named as it is (Relayarr.exe, Relayarr.xml). Nothing in
// the code names Relayarr, as the same starter runs other programs installed this way, each with its own xml.
sealed class Settings
{
    // Where the person's own folders are: theirs, which aren't whoever runs this when a move does it for them.
    public readonly string Sid;
    readonly string localAppData;
    readonly string baseFolder;
    readonly XElement root;

    Settings(string baseFolder, XElement root, string sid, string localAppData)
    {
        this.baseFolder = baseFolder;
        this.root = root;
        this.localAppData = localAppData;
        Sid = sid;
    }

    public static Settings Mine()
    {
        string exe = System.Reflection.Assembly.GetExecutingAssembly().Location;
        using (WindowsIdentity me = WindowsIdentity.GetCurrent())
            return new Settings(Path.GetDirectoryName(exe), XDocument.Load(Path.ChangeExtension(exe, ".xml")).Root, me.User.Value,
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData));
    }

    // For a test.
    public static Settings For(string folder, string xml) { return new Settings(folder, XElement.Parse(xml), "S-1-5-0", folder); }

    // The same, as another person has it installed in their profile.
    public Settings Of(string sid, string theirLocalAppData)
    {
        return new Settings(Path.Combine(theirLocalAppData, "Programs", Id), root, sid, theirLocalAppData);
    }

    public string Id { get { return Text("id"); } }
    // What people call it, where that isn't its id.
    public string Name { get { return root.Element("name") == null ? Id : Text("name"); } }
    public string Description { get { return Text("description"); } }
    public string Base { get { return baseFolder; } }
    public string Executable { get { return Text("executable"); } }
    public string Arguments { get { return Text("arguments"); } }
    public string WorkingDirectory { get { return Text("workingdirectory"); } }
    public string Logs { get { return Text("logpath"); } }
    public string Data { get { return Text("data"); } }
    public string FirewallRule { get { return Text("firewallrule"); } }
    public string UpdateScript { get { return Text("updatescript"); } }

    // Each person's tasks are their own, in the one list Windows keeps of everyone's, so their names say whose.
    public string Task { get { return Id + "-" + Sid; } }
    public string UpdateTask { get { return Id + "-Update-" + Sid; } }
    public string Lock { get { return "Global\\" + Id + "-" + Sid; } }
    // There while a Setup of theirs, its files in place, has a move made (relayarr.iss).
    public string SetupLock { get { return "Global\\" + Id + "-Setup-" + Sid; } }
    public string StopEvent { get { return "Global\\" + Id + "-" + Sid + "-stop"; } }
    public string StartEvent { get { return "Global\\" + Id + "-" + Sid + "-start"; } }
    // Set once what it runs has ended and been started again (Own.Look).
    public string AgainEvent { get { return "Global\\" + Id + "-" + Sid + "-again"; } }

    public IEnumerable<KeyValuePair<string, string>> Env
    {
        get
        {
            return root.Elements("env").Select(e => new KeyValuePair<string, string>(e.Attribute("name").Value, Expand(e.Attribute("value").Value)));
        }
    }

    // As it's installed in the person's profile, whatever this runs from (Setup unpacks one of its own).
    public Settings Installed() { return Of(Sid, localAppData); }

    // The port, where the PC's environment or its settings file names another, as the server reads it: the environment
    // first. What the person set for their own work isn't in it (Running.Start).
    public int Port { get { return PortIn(Text("settingsfile")); } }
    // The service's, which the person's is too once its data is theirs.
    public int OldPort { get { return PortIn(OldSettingsFile); } }

    int PortIn(string file)
    {
        int set;
        return int.TryParse(Set(PortName, file), out set) ? set : int.Parse(Text("port"));
    }

    // What NAME is set to, in the PC's environment or else in FILE. Null where it's in neither.
    static string Set(string name, string file)
    {
        string value = Environment.GetEnvironmentVariable(name, EnvironmentVariableTarget.Machine);
        if (!string.IsNullOrWhiteSpace(value)) return value.Trim();
        try { return Named(File.ReadAllLines(file), name); }
        catch (IOException) { return null; }
        catch (UnauthorizedAccessException) { return null; }
    }

    // Every port it can't start without: its page's, then the ones the xml adds (alsoport), each but where its own setting, or
    // the one UNLESS names, turns it off.
    public int[] Ports
    {
        get
        {
            string file = Text("settingsfile");
            var ports = new List<int> { Port };
            foreach (XElement also in root.Elements("alsoport"))
            {
                string given = Set(also.Attribute("name").Value, file);
                XAttribute unless = also.Attribute("unless");
                if (IsOff(given) || unless != null && IsOff(Set(unless.Value, file))) continue;
                int set;
                ports.Add(int.TryParse(given, out set) ? set : int.Parse(also.Value));
            }
            return ports.ToArray();
        }
    }
    static bool IsOff(string value) { return value != null && Off.Contains(value.ToLowerInvariant()); }
    static readonly string[] Off = { "off", "false", "0", "none", "no" };

    // The setting that names another port: PORT, unless the xml's port says name="…".
    string PortName { get { return Named(root.Element("port"), "PORT"); } }

    // Where it answers on this PC: a program that can be told to listen on one address only says which setting does it.
    public string Host { get { return HostIn(Text("settingsfile")); } }
    public string OldHost { get { return HostIn(OldSettingsFile); } }

    string HostIn(string file)
    {
        XElement e = root.Element("host");
        string host = null;
        if (e != null)
        {
            host = Set(Named(e, null), file);
        }
        return string.IsNullOrWhiteSpace(host) || host == "0.0.0.0" || host == "::" ? "127.0.0.1" : host;
    }
    // The one address it listens on, where a setting names one. Null where it's every address.
    public IPAddress Only
    {
        get
        {
            XElement e = root.Element("host");
            string set = e == null ? null : Set(Named(e, null), Text("settingsfile"));
            if (string.IsNullOrWhiteSpace(set)) return null;
            IPAddress only;
            if (!IPAddress.TryParse(set, out only))
            {
                IPAddress[] named;
                try { named = Dns.GetHostAddresses(set); } catch (SocketException) { return null; }
                // IPv4 first, as Java has it.
                only = named.OrderBy(one => one.AddressFamily == AddressFamily.InterNetwork ? 0 : 1).FirstOrDefault();
            }
            return only == null || only.Equals(IPAddress.Any) || only.Equals(IPAddress.IPv6Any) ? null : only;
        }
    }
    // Its page, for a browser here.
    public string Page { get { return "http://" + (Host == "127.0.0.1" ? "localhost" : Host) + ":" + Port + "/"; } }

    static string Named(XElement e, string otherwise) { return e.Attribute("name") == null ? otherwise : e.Attribute("name").Value; }

    // What a settings file's lines set NAME to, as the server reads them: the last one, spaces around either side
    // and quotes around the value taken off. Null where none does.
    public static string Named(string[] lines, string name)
    {
        string value = null;
        foreach (string line in lines)
        {
            int at = line.IndexOf('=');
            if (at < 0 || line.Substring(0, at).Trim() != name) continue;
            value = line.Substring(at + 1).Trim();
            if (value.Length >= 2 && value[0] == value[value.Length - 1] && (value[0] == '"' || value[0] == '\'')) value = value.Substring(1, value.Length - 2);
        }
        return value;
    }

    // The services of other programs here that use the same folders (movedfrom's sharedwith): let in as the person is.
    public string[] SharedWith { get { XAttribute a = root.Element("movedfrom").Attribute("sharedwith"); return a == null ? new string[0] : a.Value.Split(';'); } }

    // What Windows shows as someone signs out or shuts down, should it take more than a few seconds.
    public string Saving { get { return Text("saving"); } }
    // What someone can do who finds another person's on the port, beside having them uninstall it.
    public string ForTheirs { get { return root.Element("fortheirs") == null ? "" : Text("fortheirs") + " "; } }
    public bool KeepsAwake { get { return root.Element("keepawake") != null; } }
    // There while Setup puts files in place (relayarr.iss), so there after it only when it was cut off.
    public string Installing { get { return Path.Combine(Base, "installing"); } }

    public string HealthField { get { return Text("healthfield"); } }
    // How long a first start may take before it's said not to have started.
    public int StartWithin { get { return int.Parse(Text("startwithin")); } }

    // What it was as a service, before it ran as the person. A program that never was one has no movedfrom.
    public bool WasService { get { return root.Element("movedfrom") != null; } }
    public string OldService { get { return Old("service"); } }
    public string OldData { get { return Old("data"); } }
    public string OldUninstallKey { get { return @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\" + Old("appid") + "_is1"; } }
    public string OldProgram { get { return Old("program"); } }
    public string OldUpdateTask { get { return Old("updatetask"); } }
    public string OldFirewallRule { get { return Old("firewallrule"); } }
    public string[] OldShortcuts { get { return Old("shortcuts").Split(';'); } }
    // Folders of its data that aren't worth copying.
    public string[] NotCopied { get { return Old("notcopied").Split(';'); } }
    // The settings naming folders the person must be able to use as the service did: "folder" or "kind:folder,…".
    public string[] OldFolders { get { return Old("folders").Split(';'); } }
    // Left in the data by a move, and taken by the server as it starts on it: how it's known to be running on that data.
    public string Marker { get { return Old("marker"); } }
    // Left there for good, with where that data was copied from; none where the xml names none.
    public string MovedFrom { get { XAttribute a = root.Element("movedfrom").Attribute("movedfrom"); return a == null ? null : a.Value; } }
    public string OldSettingsFile { get { return Path.Combine(OldData, Old("settingsfile")); } }
    // Whether the person has set theirs up: SETTINGS is there, and NOTSETUP, which is only there until they do, isn't.
    public bool SetUp { get { return File.Exists(Path.Combine(Data, Old("settings"))) && !File.Exists(Path.Combine(Data, Old("notsetup"))); } }
    // The data of a service that was uninstalled is taken too, where the xml says how to tell that theirs isn't set up yet.
    public bool TakesKeptData { get { return WasService && root.Element("movedfrom").Attribute("notsetup") != null; } }

    string Old(string name) { return Environment.ExpandEnvironmentVariables(root.Element("movedfrom").Attribute(name).Value); }

    string Text(string name)
    {
        XElement e = root.Element(name);
        if (e == null) throw new InvalidDataException("The starter's xml has no " + name);
        return Expand(e.Value.Trim());
    }

    string Expand(string text)
    {
        text = text.Replace("%BASE%", baseFolder).Replace("%LOCALAPPDATA%", localAppData)
            .Replace("%UPDATETASK%", "\\" + root.Element("id").Value.Trim() + "-Update-" + Sid);
        return Environment.ExpandEnvironmentVariables(text);
    }
}
