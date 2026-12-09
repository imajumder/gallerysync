using System.IO;

namespace GallerySync.Tray;

/// <summary>
/// The activity box forgets everything when the window closes; this file does
/// not. One file per day under %APPDATA%\GallerySync\logs, pruned after two
/// weeks. Nothing secret is ever written here - the same rule as the UI log.
/// </summary>
internal sealed class ActivityLog : IDisposable
{
    private readonly StreamWriter _writer;

    public string DirectoryPath { get; }

    public ActivityLog()
    {
        DirectoryPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync", "logs");
        System.IO.Directory.CreateDirectory(DirectoryPath);
        Prune();

        FilePath = Path.Combine(DirectoryPath, $"sync-{DateTime.Now:yyyyMMdd}.log");
        _writer = new StreamWriter(FilePath, append: true) { AutoFlush = true };
    }

    public string FilePath { get; }

    public void Write(string message) =>
        _writer.WriteLine($"{DateTime.Now:yyyy-MM-dd HH:mm:ss}  {message}");

    private void Prune()
    {
        var cutoff = DateTime.Now.AddDays(-14);
        foreach (var file in new DirectoryInfo(DirectoryPath).GetFiles("sync-*.log"))
        {
            if (file.LastWriteTime < cutoff) file.Delete();
        }
    }

    public void Dispose() => _writer.Dispose();
}
