using System.Drawing;
using System.IO;
using System.Windows.Forms;

namespace GallerySync.Tray;

internal sealed class TrayController : IDisposable
{
    private readonly NotifyIcon _icon;
    private readonly Stream? _iconStream;
    private readonly ToolStripMenuItem _pauseItem;
    private bool _settingPause;

    public TrayController(App app)
    {
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open GallerySync", null, (_, _) => app.ShowWindow());
        menu.Items.Add("Sync now", null, (_, _) => app.SyncNow());
        menu.Items.Add("Open photos folder", null, (_, _) => OpenFolder(
            new GallerySync.Core.SettingsStore().Load()?.DestinationRoot));
        menu.Items.Add("Open logs", null, (_, _) => OpenFolder(Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync", "logs")));

        _pauseItem = new ToolStripMenuItem("Pause syncing") { CheckOnClick = true };
        _pauseItem.CheckedChanged += (_, _) =>
        {
            if (!_settingPause) app.SetPaused(_pauseItem.Checked);
        };
        menu.Items.Add(_pauseItem);

        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Exit", null, (_, _) => app.ExitApplication());

        var (icon, stream) = LoadIcon();
        _iconStream = stream;

        _icon = new NotifyIcon
        {
            Icon = icon,
            Text = "GallerySync",
            Visible = true,
            ContextMenuStrip = menu,
        };
        _icon.DoubleClick += (_, _) => app.ShowWindow();
    }

    public bool Exiting { get; set; }

    public void SetStatus(string text) =>
        _icon.Text = text.Length > 63 ? text[..63] : text;

    /// <summary>Reflects the window's state without echoing the change back.</summary>
    public void SetPaused(bool paused)
    {
        _settingPause = true;
        _pauseItem.Checked = paused;
        _settingPause = false;
    }

    /// <summary>A balloon, which Windows 10+ shows as a toast.</summary>
    public void Notify(string title, string text) =>
        _icon.ShowBalloonTip(5000, title, text, ToolTipIcon.Info);

    private static void OpenFolder(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return;

        System.IO.Directory.CreateDirectory(path);
        System.Diagnostics.Process.Start(
            new System.Diagnostics.ProcessStartInfo("explorer.exe", $"\"{path}\"") { UseShellExecute = true });
    }

    /// <summary>A stream-based Icon has to outlive the icon, so the stream is kept as a field.</summary>
    private static (Icon Icon, Stream? Stream) LoadIcon()
    {
        try
        {
            var resource = System.Windows.Application.GetResourceStream(
                new Uri("pack://application:,,,/assets/GallerySync.ico"));
            if (resource is not null)
            {
                var stream = resource.Stream;
                return (new Icon(stream), stream);
            }
        }
        catch (IOException)
        {
            // Fall through to the stock icon rather than failing to start.
        }

        return (SystemIcons.Application, null);
    }

    public void Dispose()
    {
        _icon.Visible = false;
        _icon.Dispose();
        _iconStream?.Dispose();
    }
}
