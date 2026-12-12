using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GallerySync.Tray;

/// <summary>
/// One downloaded file on this laptop, as the library page shows it: a small
/// thumbnail (a play card for videos), the name and size, and a selection flag
/// for the bulk delete.
/// </summary>
public sealed class PhotoEntry : INotifyPropertyChanged
{
    private static readonly HashSet<string> VideoExtensions =
        [".mp4", ".3gp", ".webm", ".mov"];

    public PhotoEntry(FileInfo file, bool kept = false)
    {
        Path = file.FullName;
        Name = file.Name;
        Size = file.Length;
        Modified = file.LastWriteTime;
        _kept = kept;
        IsVideo = VideoExtensions.Contains(file.Extension.ToLowerInvariant());
        Detail = $"{(IsVideo ? "video · " : "")}{FormatSize(file.Length)} · {file.LastWriteTime:d MMM yyyy}";

        // Three chances: WPF's own decoder, then the Windows shell (a real
        // video frame or a HEIC preview), then the drawn play card.
        Thumbnail = TryLoad(file.FullName)
            ?? ShellThumbnail.TryGet(file.FullName, 320)
            ?? (IsVideo ? VideoPlaceholder() : null);
    }

    public string Path { get; }
    public string Name { get; }
    public string Detail { get; }
    public bool IsVideo { get; }
    public long Size { get; }
    public DateTime Modified { get; }

    private bool _kept;

    /// <summary>Pinned by the user: bulk delete and duplicate cleanup never touch it.</summary>
    public bool IsKept
    {
        get => _kept;
        set
        {
            if (_kept == value) return;
            _kept = value;
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsKept)));
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(KeepGlyph)));
        }
    }

    public string KeepGlyph => _kept ? "★" : "☆";

    /// <summary>Null only when neither WPF nor the shell can produce one.</summary>
    public BitmapSource? Thumbnail { get; }

    private bool _selected;

    public bool IsSelected
    {
        get => _selected;
        set
        {
            if (_selected == value) return;
            _selected = value;
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsSelected)));
        }
    }

    public event PropertyChangedEventHandler? PropertyChanged;

    private static BitmapImage? TryLoad(string path)
    {
        try
        {
            var image = new BitmapImage();
            image.BeginInit();
            image.UriSource = new Uri(path);
            // The card is ~176 px wide; decoding bigger wastes memory on a library page.
            image.DecodePixelWidth = 320;
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.EndInit();
            image.Freeze();
            return image;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>A dark card with a play triangle: WPF cannot decode a video frame.</summary>
    private static BitmapImage VideoPlaceholder()
    {
        const int width = 320;
        const int height = 180;

        var visual = new DrawingVisual();
        using (var dc = visual.RenderOpen())
        {
            var background = new SolidColorBrush(System.Windows.Media.Color.FromRgb(0x24, 0x22, 0x1E));
            background.Freeze();
            dc.DrawRectangle(background, null, new Rect(0, 0, width, height));

            var play = new StreamGeometry();
            using (var ctx = play.Open())
            {
                ctx.BeginFigure(new System.Windows.Point(140, 60), isFilled: true, isClosed: true);
                ctx.LineTo(new System.Windows.Point(200, 90), isStroked: false, isSmoothJoin: false);
                ctx.LineTo(new System.Windows.Point(140, 120), isStroked: false, isSmoothJoin: false);
            }
            play.Freeze();

            var accent = new SolidColorBrush(System.Windows.Media.Color.FromRgb(0xF5, 0xB8, 0x4C));
            accent.Freeze();
            dc.DrawGeometry(accent, null, play);
        }

        var bitmap = new RenderTargetBitmap(width, height, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(visual);

        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        stream.Position = 0;

        var image = new BitmapImage();
        image.BeginInit();
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.StreamSource = stream;
        image.EndInit();
        image.Freeze();
        return image;
    }

    private static string FormatSize(long bytes) => bytes switch
    {
        < 1024 * 1024 => $"{bytes / 1024} KiB",
        < 1024L * 1024 * 1024 => $"{bytes / (1024.0 * 1024.0):F1} MiB",
        _ => $"{bytes / (1024.0 * 1024 * 1024):F2} GB",
    };
}
