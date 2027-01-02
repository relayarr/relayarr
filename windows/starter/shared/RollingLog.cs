using System;
using System.IO;
using System.Threading;

// What the program prints, and what the starter does, in one file kept small: at 1 MB it's set aside (.1, .2, .3). Nothing
// that goes wrong with it may stop the program, which waits for what it prints to be read.
sealed class RollingLog : IDisposable
{
    const long Most = 1 << 20;
    readonly string path;
    FileStream file;
    bool done;

    public RollingLog(string path) { this.path = path; }

    // Until the program closes its end, whatever becomes of the writing.
    public void Keep(Stream from)
    {
        Thread thread = new Thread(() =>
        {
            byte[] buffer = new byte[8192];
            try { for (int read; (read = from.Read(buffer, 0, buffer.Length)) > 0; ) Write(buffer, read); }
            catch (IOException) { }
            catch (ObjectDisposedException) { }
        });
        thread.IsBackground = true;
        thread.Start();
    }

    public void Say(string text)
    {
        byte[] line = System.Text.Encoding.UTF8.GetBytes(DateTime.Now.ToString("s") + " [starter] " + text + Environment.NewLine);
        Write(line, line.Length);
    }

    void Write(byte[] bytes, int count)
    {
        lock (this)
        {
            if (done) return;
            try
            {
                if (file == null) Open();
                if (file.Length + count > Most) Roll();
                file.Write(bytes, 0, count);
                file.Flush();
            }
            catch (Exception e)
            {
                // A full disk, or a file something else holds: what it prints is lost, and the next line tries again.
                if (!(e is IOException || e is UnauthorizedAccessException)) throw;
                Close();
            }
        }
    }

    void Open()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path));
        file = new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete);
    }

    void Close() { if (file != null) { FileStream was = file; file = null; try { was.Dispose(); } catch (IOException) { } } }

    void Roll()
    {
        Close();
        try
        {
            File.Delete(path + ".3");
            for (int i = 2; i >= 1; i--) if (File.Exists(path + "." + i)) File.Move(path + "." + i, path + "." + (i + 1));
            File.Move(path, path + ".1");
        }
        catch (Exception e)
        {
            // An older one is open in something that won't share it: this one starts over instead, so it's still kept small.
            if (!(e is IOException || e is UnauthorizedAccessException)) throw;
            using (new FileStream(path, FileMode.Truncate, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete)) { }
        }
        Open();
    }

    public void Dispose() { lock (this) { done = true; Close(); } }
}
