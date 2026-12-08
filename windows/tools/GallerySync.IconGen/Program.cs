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

    /// <summary>
    /// The logo as a fraction of the adaptive canvas. The launcher may show only
    /// the central 72 of 108 units, and the safe zone is 66, so a 0.611 image is
    /// never clipped by any mask shape.
    /// </summary>
    private const double AdaptiveScale = 0.611;

    private static BitmapSource _source = null!;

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

        _source = Load(sourcePath);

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

        // The in-app brand mark and the adaptive foreground, at xxxhdpi so the
        // system scales down rather than up.
        var drawables = Path.Combine(resDir, "drawable-xxxhdpi");
        Directory.CreateDirectory(drawables);
        File.WriteAllBytes(Path.Combine(drawables, "ic_brand.png"), Render(192));
        File.WriteAllBytes(
            Path.Combine(drawables, "ic_launcher_foreground.png"),
            Render(432, transparent: true, scale: AdaptiveScale));
        Console.WriteLine($"{drawables}  ic_brand.png, adaptive foreground");

        Console.WriteLine(
            $"adaptive background colour (average of the art's border): {BorderColor()}");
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

    private static byte[] Render(int size, bool round = false, bool transparent = false, double scale = 1.0)
    {
        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);

        using (var dc = visual.RenderOpen())
        {
            if (round)
            {
                dc.PushClip(new EllipseGeometry(new Point(size / 2.0, size / 2.0), size / 2.0, size / 2.0));
            }

            if (transparent)
            {
                var side = size * scale;
                dc.DrawImage(_source, new Rect((size - side) / 2, (size - side) / 2, side, side));
            }
            else
            {
                dc.DrawImage(_source, new Rect(0, 0, size, size));
            }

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

    /// <summary>
    /// The average colour of the art's outer border. The adaptive background is
    /// painted with it, so the scaled foreground's own field blends into it
    /// instead of showing a square edge.
    /// </summary>
    private static string BorderColor()
    {
        var converted = new FormatConvertedBitmap(_source, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);

        long r = 0, g = 0, b = 0, n = 0;
        void Sample(int x, int y)
        {
            var index = (y * stride) + (x * 4);
            b += pixels[index];
            g += pixels[index + 1];
            r += pixels[index + 2];
            n++;
        }

        for (var x = 0; x < converted.PixelWidth; x += 8)
        {
            Sample(x, 0);
            Sample(x, converted.PixelHeight - 1);
        }
        for (var y = 0; y < converted.PixelHeight; y += 8)
        {
            Sample(0, y);
            Sample(converted.PixelWidth - 1, y);
        }

        return $"#{r / n:X2}{g / n:X2}{b / n:X2}";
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
