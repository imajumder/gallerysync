using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GallerySync.IconGen;

/// <summary>
/// Draws the GallerySync mark - a rounded white tile with eight petals in spectrum order - and
/// writes it everywhere it is needed: the Windows .ico (tray, window, installer) and the Android
/// launcher mipmaps. One drawing means the phone and the laptop can never show different logos.
/// Deliberately our own drawing: the iOS Photos icon is Apple's trademark, this one is MIT.
/// Run after changing the drawing; the generated assets are committed.
/// </summary>
internal static class Program
{
    private static readonly int[] IcoSizes = [16, 20, 24, 32, 40, 48, 64, 128, 256];

    // Android launcher densities, in px, for the legacy (non-adaptive) icon.
    private static readonly (string Folder, int Size)[] AndroidSizes =
    [
        ("mipmap-mdpi", 48),
        ("mipmap-hdpi", 72),
        ("mipmap-xhdpi", 96),
        ("mipmap-xxhdpi", 144),
        ("mipmap-xxxhdpi", 192),
    ];

    /// <summary>The brand red behind the white card.</summary>
    private static readonly Color Background = Color.FromRgb(0xE4, 0x00, 0x2B);

    [STAThread]
    private static int Main(string[] args)
    {
        var root = FindRepoRoot();
        var icoPath = Path.GetFullPath(args.Length > 0
            ? args[0]
            : Path.Combine(root, "windows", "assets", "GallerySync.ico"));
        var resDir = Path.GetFullPath(args.Length > 1
            ? args[1]
            : Path.Combine(root, "android", "app", "src", "main", "res"));

        var frames = IcoSizes.Select(size => (Size: size, Png: Render(size))).ToList();
        var icon = BuildIco(frames);

        Directory.CreateDirectory(Path.GetDirectoryName(icoPath)!);
        File.WriteAllBytes(icoPath, icon);
        Console.WriteLine($"{icoPath}  {icon.Length} bytes  {IcoSizes.Length} sizes ({string.Join(", ", IcoSizes)})");

        foreach (var (folder, size) in AndroidSizes)
        {
            var directory = Path.Combine(resDir, folder);
            Directory.CreateDirectory(directory);
            File.WriteAllBytes(Path.Combine(directory, "ic_launcher.png"), Render(size));
            File.WriteAllBytes(Path.Combine(directory, "ic_launcher_round.png"), Render(size, round: true));
            Console.WriteLine($"{Path.Combine(directory, "ic_launcher.png")}  {size}px (+ round)");
        }

        // The in-app brand mark and the adaptive layers, at xxxhdpi so the
        // system scales down rather than up.
        var drawables = Path.Combine(resDir, "drawable-xxxhdpi");
        Directory.CreateDirectory(drawables);
        File.WriteAllBytes(Path.Combine(drawables, "ic_brand.png"), Render(192));
        File.WriteAllBytes(Path.Combine(drawables, "ic_launcher_foreground.png"), RenderForeground(432, monochrome: false));
        File.WriteAllBytes(Path.Combine(drawables, "ic_launcher_monochrome.png"), RenderForeground(432, monochrome: true));
        Console.WriteLine($"{drawables}  ic_brand.png, adaptive foreground and monochrome layers");

        return 0;
    }

    /// <summary>
    /// The adaptive foreground: the white card and flower, scaled into the safe
    /// zone (the red tile is the background layer). Monochrome drops the card -
    /// the launcher tints only the flower's alpha.
    /// </summary>
    private static byte[] RenderForeground(int size, bool monochrome)
    {
        var visual = new DrawingVisual();
        using (var dc = visual.RenderOpen())
        {
            const double cardFraction = 0.52;
            // The flower is 0.696 of the canvas at scale 1; this keeps it inside
            // the card with a small margin.
            var flowerScale = cardFraction / 0.77;

            if (!monochrome)
            {
                var side = size * cardFraction;
                var card = new Rect((size - side) / 2, (size - side) / 2, side, side);
                var radius = size * 0.10;
                dc.DrawRoundedRectangle(Brushes.White, null, card, radius, radius);
            }

            DrawFlower(dc, size, flowerScale, monochrome);
        }

        var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(visual);

        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        return stream.ToArray();
    }

    /// <summary>Works from the repo root or from bin/, so the tool needs no arguments in practice.</summary>
    private static string FindRepoRoot()
    {
        var directory = new DirectoryInfo(AppContext.BaseDirectory);
        while (directory is not null && !Directory.Exists(Path.Combine(directory.FullName, "android")))
        {
            directory = directory.Parent;
        }
        return directory?.FullName ?? Directory.GetCurrentDirectory();
    }

    private static byte[] Render(int size, bool round = false)
    {
        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);

        using (var dc = visual.RenderOpen())
        {
            DrawMark(dc, size, round);
        }

        var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(visual);

        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        return stream.ToArray();
    }

    private static void DrawMark(DrawingContext dc, double size, bool round)
    {
        var center = new Point(size / 2.0, size / 2.0);
        var red = new SolidColorBrush(Background);
        red.Freeze();

        // Red field, a white card, then the flower: the icon the owner picked.
        if (round)
        {
            dc.DrawEllipse(red, null, center, size / 2, size / 2);
        }
        else
        {
            var radius = size * 0.225;
            dc.DrawRoundedRectangle(red, null, new Rect(0, 0, size, size), radius, radius);
        }

        var inset = size * 0.115;
        var cardRadius = size * 0.165;
        dc.DrawRoundedRectangle(
            Brushes.White,
            null,
            new Rect(inset, inset, size - (2 * inset), size - (2 * inset)),
            cardRadius,
            cardRadius);

        DrawFlower(dc, size, scale: 1.0, monochrome: false);
    }

    /// <summary>
    /// The eight spectrum petals and the core. [scale] shrinks the whole flower
    /// around the centre - the adaptive icon needs it inside the safe zone.
    /// </summary>
    private static void DrawFlower(DrawingContext dc, double size, double scale, bool monochrome)
    {
        var center = new Point(size / 2.0, size / 2.0);

        for (var petal = 0; petal < 8; petal++)
        {
            var hue = petal * 45.0;
            Brush brush = monochrome ? Brushes.Black : new SolidColorBrush(FromHsl(hue, 0.82, 0.55));
            if (brush.CanFreeze) brush.Freeze();

            dc.PushTransform(new RotateTransform(hue, center.X, center.Y));
            dc.DrawEllipse(brush, null, new Point(center.X, center.Y - (size * 0.185 * scale)),
                size * 0.072 * scale, size * 0.163 * scale);
            dc.Pop();
        }

        // A small core keeps the petals reading as one flower at 16 px.
        dc.DrawEllipse(monochrome ? Brushes.Black : Brushes.White, null, center,
            size * 0.055 * scale, size * 0.055 * scale);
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

        writer.Write((ushort)0); // reserved
        writer.Write((ushort)1); // type: icon
        writer.Write((ushort)frames.Count);

        var offset = 6 + (16 * frames.Count);
        foreach (var frame in frames)
        {
            writer.Write((byte)(frame.Size >= 256 ? 0 : frame.Size));
            writer.Write((byte)(frame.Size >= 256 ? 0 : frame.Size));
            writer.Write((byte)0); // palette entries
            writer.Write((byte)0); // reserved
            writer.Write((ushort)1); // colour planes
            writer.Write((ushort)32); // bits per pixel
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
