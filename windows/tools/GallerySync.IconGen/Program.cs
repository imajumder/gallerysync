using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GallerySync.IconGen;

/// <summary>
/// Turns the owner's icon art (icon.png) into every asset both apps need: the
/// Windows .ico, the Android launcher mipmaps (square and round), the in-app
/// brand mark and the adaptive-icon foreground. One source image means the
/// phone and the laptop can never show different logos.
///
/// The art has transparent margins, so it is first cropped to its opaque
/// bounds: otherwise the mark shrinks with the margin at every size, which is
/// exactly what a 16 px tray icon cannot afford.
///
///   dotnet run --project windows/tools/GallerySync.IconGen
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

    /// <summary>The app canvas, also the adaptive icon's background.</summary>
    private static readonly Color Canvas = Color.FromRgb(0x14, 0x13, 0x11);

    /// <summary>How much of an icon the mark fills when it sits on a tile.</summary>
    private const double TileScale = 0.82;

    /// <summary>The mark alone (tray, brand row): a little larger.</summary>
    private const double BareScale = 0.94;

    /// <summary>
    /// Inside the adaptive canvas: the launcher may show only the central 72
    /// of 108 units, and the safe zone is 66, so 0.60 is never clipped.
    /// </summary>
    private const double AdaptiveScale = 0.60;

    private static BitmapSource _mark = null!;

    [STAThread]
    private static int Main(string[] args)
    {
        var root = FindRepoRoot();
        var sourcePath = Path.GetFullPath(args.Length > 0 ? args[0] : Path.Combine(root, "icon.png"));
        var icoPath = Path.GetFullPath(args.Length > 1
            ? args[1]
            : Path.Combine(root, "windows", "assets", "GallerySync.ico"));
        var resDir = Path.GetFullPath(args.Length > 2
            ? args[2]
            : Path.Combine(root, "android", "app", "src", "main", "res"));

        _mark = Trim(Load(sourcePath));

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

        var drawables = Path.Combine(resDir, "drawable-xxxhdpi");
        Directory.CreateDirectory(drawables);
        File.WriteAllBytes(Path.Combine(drawables, "ic_brand.png"), Render(192, transparent: true));
        File.WriteAllBytes(
            Path.Combine(drawables, "ic_launcher_foreground.png"),
            Render(432, transparent: true, scale: AdaptiveScale));
        Console.WriteLine($"{drawables}  ic_brand.png, adaptive foreground");

        // The in-app brand mark on Windows: a real PNG, not the .ico. WPF's icon
        // decoder hands back a small frame for the 34 px sidebar row, which is
        // exactly why it looked blurry.
        var markPath = Path.Combine(Path.GetDirectoryName(icoPath)!, "GallerySync-mark.png");
        File.WriteAllBytes(markPath, Render(512, transparent: true));
        Console.WriteLine($"{markPath}  512px in-app mark");

        return 0;
    }

    private static BitmapSource Load(string path)
    {
        var image = new BitmapImage();
        image.BeginInit();
        image.UriSource = new Uri(path);
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.EndInit();
        image.Freeze();
        return image;
    }

    /// <summary>Crops the transparent margin so the mark fills the space it is given.</summary>
    private static BitmapSource Trim(BitmapSource source)
    {
        var converted = new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);

        int minX = converted.PixelWidth, minY = converted.PixelHeight, maxX = -1, maxY = -1;
        for (var y = 0; y < converted.PixelHeight; y++)
        {
            for (var x = 0; x < converted.PixelWidth; x++)
            {
                if (pixels[(y * stride) + (x * 4) + 3] <= 10) continue;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
            }
        }

        if (maxX < minX || maxY < minY) return source;

        var cropped = new CroppedBitmap(source, new Int32Rect(minX, minY, maxX - minX + 1, maxY - minY + 1));
        cropped.Freeze();
        return cropped;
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

    private static byte[] Render(int size, bool round = false, bool transparent = false, double scale = 0)
    {
        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);

        using (var dc = visual.RenderOpen())
        {
            var center = new Point(size / 2.0, size / 2.0);
            var fill = new SolidColorBrush(Canvas);
            fill.Freeze();

            if (round)
            {
                dc.PushClip(new EllipseGeometry(center, size / 2.0, size / 2.0));
            }

            if (!transparent)
            {
                if (round)
                {
                    dc.DrawEllipse(fill, null, center, size / 2.0, size / 2.0);
                }
                else
                {
                    var radius = size * 0.225;
                    dc.DrawRoundedRectangle(fill, null, new Rect(0, 0, size, size), radius, radius);
                }
            }

            var contentScale = scale > 0 ? scale : (transparent ? BareScale : TileScale);
            var side = size * contentScale;
            dc.DrawImage(_mark, new Rect((size - side) / 2, (size - side) / 2, side, side));

            if (round) dc.Pop();
        }

        var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(visual);

        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        return stream.ToArray();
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
