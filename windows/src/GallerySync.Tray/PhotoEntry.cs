using System.ComponentModel;
using System.IO;
using System.Windows.Media.Imaging;

namespace GallerySync.Tray;

/// <summary>
/// One downloaded photo on this laptop, as the library page shows it: a small
/// thumbnail, the name and size, and a selection flag for the bulk delete.
/// </summary>
public sealed class PhotoEntry : INotifyPropertyChanged
{
    public PhotoEntry(FileInfo file)
    {
        Path = file.FullName;
        Name = file.Name;
        Detail = $"{FormatSize(file.Length)} · {file.LastWriteTime:d MMM yyyy}";
        Thumbnail = TryLoad(file.FullName);
    }

    public string Path { get; }
    public string Name { get; }
    public string Detail { get; }

    /// <summary>Null when WPF has no decoder for the format (HEIC); the card still lists it.</summary>
    public BitmapImage? Thumbnail { get; }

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

    private static string FormatSize(long bytes) => bytes switch
    {
        < 1024 * 1024 => $"{bytes / 1024} KiB",
        < 1024L * 1024 * 1024 => $"{bytes / (1024.0 * 1024.0):F1} MiB",
        _ => $"{bytes / (1024.0 * 1024 * 1024):F2} GB",
    };
}
