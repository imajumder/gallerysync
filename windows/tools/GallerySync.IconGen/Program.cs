using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GallerySync.IconGen;

/// <summary>
/// Draws the GallerySync mark — a rounded white tile with eight petals in spectrum order — and
/// writes every tray size into one .ico. Deliberately our own drawing: the iOS Photos icon is
/// Apple's trademark, this one is MIT and shippable. Run it after changing the drawing;
/// the generated windows/assets/GallerySync.ico is committed so the build does not depend on it.
/// </summary>
internal static class Program
{
    private static readonly int[] Sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256];

    [STAThread]
    private static int Main(string[] args)
    {
        var output = Path.GetFullPath(args.Length > 0
            ? args[0]
            : Path.Combine(AppContext.BaseDirectory, "GallerySync.ico"));

        var frames = Sizes.Select(size => (Size: size, Png: Render(size))).ToList();
        var icon = BuildIco(frames);

        Directory.CreateDirectory(Path.GetDirectoryName(output)!);
        File.WriteAllBytes(output, icon);

        Console.WriteLine($"{output}  {icon.Length} bytes  {Sizes.Length} sizes ({string.Join(", ", Sizes)})");
        return 0;
    }

    private static byte[] Render(int size)
    {
        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);

        using (var dc = visual.RenderOpen())
        {
            var bounds = new Rect(0, 0, size, size);
            var radius = size * 0.225;
            dc.DrawRoundedRectangle(Brushes.White, null, bounds, radius, radius);

            var center = new Point(size / 2.0, size / 2.0);
            for (var petal = 0; petal < 8; petal++)
            {
                var hue = petal * 45.0;
                var brush = new SolidColorBrush(FromHsl(hue, 0.82, 0.55));
                brush.Freeze();

                dc.PushTransform(new RotateTransform(hue, center.X, center.Y));
                dc.DrawEllipse(brush, null, new Point(center.X, center.Y - (size * 0.185)),
                    size * 0.072, size * 0.163);
                dc.Pop();
            }

            // A small white core keeps the petals reading as one flower at 16 px.
            dc.DrawEllipse(Brushes.White, null, center, size * 0.055, size * 0.055);
        }

        var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(visual);

        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        return stream.ToArray();
    }

    private static Color FromHsl(double hueDegrees, double saturation, double lightness)
    {
        var c = (1 - Math.Abs((2 * lightness) - 1)) * saturation;
        var h = hueDegrees / 60.0;
        var x = c * (1 - Math.Abs((h % 2) - 1));

        var (r, g, b) = h switch
        {
            < 1 => (c, x, 0.0),
            < 2 => (x, c, 0.0),
            < 3 => (0.0, c, x),
            < 4 => (0.0, x, c),
            < 5 => (x, 0.0, c),
            _ => (c, 0.0, x),
        };

        var m = lightness - (c / 2);
        return Color.FromRgb(
            (byte)Math.Round((r + m) * 255),
            (byte)Math.Round((g + m) * 255),
            (byte)Math.Round((b + m) * 255));
    }

    /// <summary>ICO with PNG-compressed frames, which Windows Vista and later accept.</summary>
    private static byte[] BuildIco(IReadOnlyList<(int Size, byte[] Png)> frames)
    {
        using var stream = new MemoryStream();
        using var writer = new BinaryWriter(stream);

        writer.Write((ushort)0);          // reserved
        writer.Write((ushort)1);          // type: icon
        writer.Write((ushort)frames.Count);

        var offset = 6 + (16 * frames.Count);
        foreach (var frame in frames)
        {
            writer.Write((byte)(frame.Size >= 256 ? 0 : frame.Size));
            writer.Write((byte)(frame.Size >= 256 ? 0 : frame.Size));
            writer.Write((byte)0);        // palette entries
            writer.Write((byte)0);        // reserved
            writer.Write((ushort)1);      // colour planes
            writer.Write((ushort)32);     // bits per pixel
            writer.Write(frame.Png.Length);
            writer.Write(offset);
            offset += frame.Png.Length;
        }

        foreach (var frame in frames)
        {
            writer.Write(frame.Png);
        }

        writer.Flush();
        return stream.ToArray();
    }
}
