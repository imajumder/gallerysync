using System.IO;
using System.Windows;
using System.Windows.Media.Imaging;
using GallerySync.Core;
using QRCoder;

namespace GallerySync.Tray;

/// <summary>
/// Shows the pairing QR for the current settings. The code holds the project
/// URL, the publishable key and the email - never the password.
/// </summary>
public partial class PairingWindow : Window
{
    public PairingWindow(AppSettings settings)
    {
        InitializeComponent();

        var payload = PairingPayload.FromSettings(settings);

        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(payload.ToJson(), QRCodeGenerator.ECCLevel.Q);
        var png = new PngByteQRCode(data).GetGraphic(pixelsPerModule: 10);

        var image = new BitmapImage();
        using (var stream = new MemoryStream(png))
        {
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = stream;
            image.EndInit();
        }
        image.Freeze();
        QrImage.Source = image;

        DetailText.Text = $"{settings.Email}\n{settings.ProjectUrl}";
    }

    private void Close_Click(object sender, RoutedEventArgs e) => Close();
}
