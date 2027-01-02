using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

// The program's icon in the system tray: a click opens it, as the Start menu does, and its menu says whether it's running
// and stops, starts or restarts it. Nothing of ours hides it: Windows' taskbar settings do, and know it by where this
// program's file is, which is why that stays the same through updates.
sealed class Tray : IDisposable
{
    enum Shown { Running, Starting, Stopping, Stopped, CantStart, Silent }

    readonly Settings settings;
    readonly Asked asked;
    readonly Control there; // the window's thread, for what's found on another
    readonly NotifyIcon icon;
    readonly Icon lively, grey;
    readonly MenuItem says, why, open, restart, stop, start;
    readonly System.Windows.Forms.Timer keeps = new System.Windows.Forms.Timer();
    volatile bool gone;
    Process opening;
    int opened = Environment.TickCount - 10000;

    public Tray(Settings settings, Asked asked, Control there)
    {
        this.settings = settings;
        this.asked = asked;
        this.there = there;
        IntPtr handle = there.Handle; // made on this thread
        lively = OwnIcon();
        grey = Grey(lively);
        // Only said: choosing one does nothing. Not disabled, which Windows draws too faint to read, nor drawn here, which has it
        // draw the whole menu the old way, never dark.
        says = new MenuItem();
        why = new MenuItem();
        open = new MenuItem("Open " + settings.Name, delegate { Open(); }) { DefaultItem = true };
        restart = new MenuItem("Restart " + settings.Name, delegate { asked.Again.Set(); });
        stop = new MenuItem("Stop " + settings.Name, delegate { asked.Stop.Set(); });
        start = new MenuItem("Start " + settings.Name, delegate { asked.Start.Set(); });
        icon = new NotifyIcon { ContextMenu = Menu() };
        icon.MouseDown += delegate(object sender, MouseEventArgs e) { if (e.Button == MouseButtons.Right) icon.ContextMenu = Menu(); };
        icon.MouseClick += delegate(object sender, MouseEventArgs e) { if (e.Button == MouseButtons.Left) Open(); };
        icon.DoubleClick += delegate { Open(); }; // Enter's too
        Show(Shown.Starting, "");
        icon.Visible = true;
        keeps.Tick += delegate { LookForIcon(); };
        Keep();
        Thread looks = new Thread(Look);
        looks.IsBackground = true;
        looks.Start();
    }

    // Windows may not take the icon, with a taskbar that's only just starting or too busy to answer, and NotifyIcon doesn't
    // notice: so it's put there again until it is, each time Explorer starts.
    public void Keep()
    {
        keeps.Stop();
        keeps.Interval = 2000;
        keeps.Start();
    }
    void LookForIcon()
    {
        keeps.Stop();
        if (gone || IsThere()) return;
        icon.Visible = false;
        icon.Visible = true;
        keeps.Interval = Math.Min(60000, keeps.Interval * 2);
        keeps.Start();
    }
    // By what NotifyIcon says it is to Windows, which it has no other way to tell. Left as it is where that can't be known.
    bool IsThere()
    {
        const BindingFlags its = BindingFlags.NonPublic | BindingFlags.Instance;
        FieldInfo window = typeof(NotifyIcon).GetField("window", its), id = typeof(NotifyIcon).GetField("id", its);
        NativeWindow theirs = window == null ? null : window.GetValue(icon) as NativeWindow;
        return theirs == null || id == null || Win32.TaskbarHas(theirs.Handle, Convert.ToInt32(id.GetValue(icon)));
    }

    // A new one each time it's asked for: Windows keeps one as wide as the longest it ever said.
    ContextMenu Menu()
    {
        ContextMenu menu = new ContextMenu(new[] { says, why, new MenuItem("-"), open, restart, stop, start });
        Win32.MenusAsWindows();
        menu.Popup += delegate { Win32.MenusAsWindows(); };
        return menu;
    }

    // By the same way as the Start menu, which starts it where it's stopped and says what's wrong where it can't be.
    void Open()
    {
        if (opening != null && !opening.HasExited || unchecked(Environment.TickCount - opened) < 1000) return;
        opened = Environment.TickCount;
        if (opening != null) opening.Dispose();
        opening = null;
        try { opening = Process.Start(new ProcessStartInfo(Assembly.GetExecutingAssembly().Location, "open") { UseShellExecute = false }); }
        catch (Win32Exception) { } // its file is being replaced, or is gone: a click then does nothing
    }

    // What it's doing, found out on a thread of its own, as asking it may take seconds.
    void Look()
    {
        string cant = null;
        DateTime nextWhy = DateTime.MinValue;
        Silence silence = new Silence();
        while (!gone)
        {
            Doing doing = asked.Now;
            Shown shown = Shown.Stopped;
            try
            {
                if (doing == Doing.Stopping) shown = Shown.Stopping;
                else if (doing != Doing.Stopped)
                {
                    if (Runner.Answers(settings)) { shown = Shown.Running; cant = null; nextWhy = DateTime.MinValue; silence.Ends(); }
                    else
                    {
                        // Seldom, as it may take another program to find out.
                        if (DateTime.UtcNow > nextWhy) { cant = Own.WhyNot(settings); nextWhy = DateTime.UtcNow.AddSeconds(30); }
                        shown = cant != null || doing == Doing.Failing ? Shown.CantStart : silence.IsLong(DateTime.UtcNow, asked.For, settings.StartWithin) ? Shown.Silent : Shown.Starting;
                    }
                }
            }
            catch (Exception) { shown = Shown.Starting; } // Windows wouldn't say just now; and an icon never ends what it's for
            string because = shown == Shown.CantStart ? cant ?? "" : "";
            // Since it was asked, it may be doing something else, which Changed then says.
            if (asked.Now == doing && !gone)
                try { there.BeginInvoke((Action)(() => Show(shown, because))); } catch (InvalidOperationException) { return; } // gone just then
            asked.Changed.WaitOne(shown == Shown.Stopped ? Timeout.Infinite : shown == Shown.Running ? 15000 : 3000);
        }
    }

    void Show(Shown shown, string because)
    {
        string words = settings.Name + (shown == Shown.Running ? " is running" : shown == Shown.Starting ? " is starting" : shown == Shown.Stopping ? " is stopping"
            : shown == Shown.Stopped ? " is stopped" : shown == Shown.CantStart ? " can't start" : " isn't responding");
        says.Text = words;
        why.Text = shown == Shown.Stopped ? "It starts when you next sign in to Windows" : because.Replace("&", "&&"); // a program's name may have one
        why.Visible = why.Text != "";
        start.Visible = shown == Shown.Stopped;
        restart.Visible = stop.Visible = !start.Visible;
        open.Enabled = restart.Enabled = stop.Enabled = shown != Shown.Stopping;
        icon.Text = words;
        icon.Icon = shown == Shown.Running || shown == Shown.Starting || shown == Shown.Stopping ? lively : grey;
        bool now = shown == Shown.Stopped || shown == Shown.CantStart;
        if (idle != now) { idle = now; PowerChanged(); }
    }
    bool idle = true; // nothing to stay awake for; so the first look says there is

    public void PowerChanged() { if (settings.KeepsAwake) KeepAwake.Look(idle); }

    static Icon OwnIcon()
    {
        IntPtr own = Win32.OwnIcon(SystemInformation.SmallIconSize.Width);
        return own == IntPtr.Zero ? SystemIcons.Application : Icon.FromHandle(own);
    }

    // The same without its colors, and fainter: it isn't running.
    public static Icon Grey(Icon icon)
    {
        using (Bitmap from = icon.ToBitmap())
        using (Bitmap to = new Bitmap(from.Width, from.Height, PixelFormat.Format32bppArgb))
        using (Graphics graphics = Graphics.FromImage(to))
        using (ImageAttributes how = new ImageAttributes())
        {
            how.SetColorMatrix(new ColorMatrix(new[]
            {
                new[] { .3f, .3f, .3f, 0, 0 }, new[] { .59f, .59f, .59f, 0, 0 }, new[] { .11f, .11f, .11f, 0, 0 }, new[] { 0, 0, 0, .85f, 0 }, new[] { .25f, .25f, .25f, 0, 1 }
            }));
            graphics.DrawImage(from, new Rectangle(0, 0, to.Width, to.Height), 0, 0, from.Width, from.Height, GraphicsUnit.Pixel, how);
            return Icon.FromHandle(to.GetHicon());
        }
    }

    public void Dispose()
    {
        gone = true;
        keeps.Dispose();
        asked.Changed.Set();
        icon.Visible = false;
        icon.Dispose();
        Win32.DestroyIcon(lively.Handle);
        Win32.DestroyIcon(grey.Handle);
    }
}

// How long it hasn't answered: since it was started, or since it last did where that's later, as it also starts again
// inside what runs it (an update, a restart from its own pages).
sealed class Silence
{
    DateTime? since;
    public void Ends() { since = null; }
    public bool IsLong(DateTime now, TimeSpan started, int seconds)
    {
        if (since == null) since = now;
        return Math.Min(started.TotalSeconds, (now - since.Value).TotalSeconds) > seconds;
    }
}
