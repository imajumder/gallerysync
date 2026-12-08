using System.Windows;
using System.Windows.Input;
using System.Windows.Media.Imaging;

namespace GallerySync.Tray;

/// <summary>
/// A closer look at one downloaded photo: the full-resolution file, zoomed with
/// the wheel and panned by dragging. Read-only by design - deleting lives on the
/// library page, where the selection is explicit.
/// </summary>
public partial class PhotoViewerWindow : Window
{
    private double _scale = 1;
    private System.Windows.Point _dragStart;
    private bool _dragging;

    public PhotoViewerWindow(PhotoEntry photo)
    {
        InitializeComponent();

        NameText.Text = photo.Name;

        // The card's thumbnail is a 320 px decode; this one is the real file.
        var image = new BitmapImage();
        image.BeginInit();
        image.UriSource = new Uri(photo.Path);
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.EndInit();
        image.Freeze();
        ViewerImage.Source = image;

        KeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape) Close();
        };
    }

    private void Close_Click(object sender, RoutedEventArgs e) => Close();

    private void OnMouseWheel(object sender, MouseWheelEventArgs e)
    {
        _scale = Math.Clamp(_scale * (e.Delta > 0 ? 1.2 : 1 / 1.2), 0.5, 8);
        Scale.ScaleX = _scale;
        Scale.ScaleY = _scale;
        e.Handled = true;
    }

    private void OnMouseDown(object sender, MouseButtonEventArgs e)
    {
        _dragging = true;
        _dragStart = e.GetPosition(Scroll);
        ViewerImage.CaptureMouse();
    }

    private void OnMouseUp(object sender, MouseButtonEventArgs e)
    {
        _dragging = false;
        ViewerImage.ReleaseMouseCapture();
    }

    private void OnMouseMove(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (!_dragging) return;

        var position = e.GetPosition(Scroll);
        Scroll.ScrollToHorizontalOffset(Scroll.HorizontalOffset - (position.X - _dragStart.X));
        Scroll.ScrollToVerticalOffset(Scroll.VerticalOffset - (position.Y - _dragStart.Y));
        _dragStart = position;
    }
}
