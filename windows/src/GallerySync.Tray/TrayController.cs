using System.Drawing;
using System.IO;
using System.Windows.Forms;

namespace GallerySync.Tray;

internal sealed class TrayController : IDisposable
{
    private readonly NotifyIcon _icon;
    private readonly Stream? _iconStream;

    public TrayController(App app)
    {
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open GallerySync", null, (_, _) => app.ShowWindow());
        menu.Items.Add("Sync now", null, (_, _) => app.SyncNow());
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
