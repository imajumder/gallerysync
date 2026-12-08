using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace GallerySync.IconGen;

/// <summary>
/// Draws the GallerySync mark once and writes it everywhere it is needed: the
/// Windows .ico (tray, window, installer) and the Android launcher mipmaps. One
/// drawing means the phone and the laptop can never show different logos.
///
/// The mark: a photo card (accent) with a sun and a mountain cut out, a second
/// card behind it, and a sync arc around the pair - the arc is dropped below
/// 32 px where it would only be mud. Run after changing the drawing:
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

    private static readonly Color Background = Color.FromRgb(0x11, 0x11, 0x14);
    private static readonly Color Accent = Color.FromRgb(0x8B, 0x8C, 0xF8);
    private static readonly Color AccentDeep = Color.FromRgb(0x2A, 0x2A, 0x55);
    private static readonly Color Ink = Color.FromRgb(0xF2, 0xF2, 0xF4);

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

        return 0;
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
        var background = new SolidColorBrush(Background);
        background.Freeze();

        var bounds = new Rect(0, 0, size, size);
        if (round)
        {
            dc.DrawEllipse(background, null, new Point(size / 2, size / 2), size / 2, size / 2);
        }
        else
        {
            var windowRadius = size * 0.225;
            dc.DrawRoundedRectangle(background, null, bounds, windowRadius, windowRadius);
        }

        var accent = new SolidColorBrush(Accent);
        var deep = new SolidColorBrush(AccentDeep);
        var ink = new SolidColorBrush(Ink);
        accent.Freeze();
        deep.Freeze();
        ink.Freeze();

        var padding = size * 0.20;
        var card = new Rect(padding, padding, size - (2 * padding), size - (2 * padding));
        var cardRadius = size * 0.135;

        // The back card gives the mark depth at 48 px and up; at 16 px it is
        // only noise, so it is skipped there.
        if (size >= 32)
        {
            var back = new Rect(
                card.X + (size * 0.055),
                card.Y - (size * 0.055),
                card.Width,
                card.Height);
            dc.DrawRoundedRectangle(deep, null, back, cardRadius, cardRadius);
        }

        dc.DrawRoundedRectangle(accent, null, card, cardRadius, cardRadius);

        // Details are cut out of the card in the background colour, so the mark
        // stays two-colour and survives a monochrome launcher.
        dc.PushClip(new RectangleGeometry(card, cardRadius, cardRadius));

        var sun = new Point(card.X + (card.Width * 0.30), card.Y + (card.Height * 0.30));
        dc.DrawEllipse(background, null, sun, size * 0.055, size * 0.055);

        var mountain = new StreamGeometry();
        using (var ctx = mountain.Open())
        {
            ctx.BeginFigure(new Point(card.X - 1, card.Bottom + 1), true, true);
            ctx.LineTo(new Point(card.X + (card.Width * 0.34), card.Y + (card.Height * 0.54)), true, false);
            ctx.LineTo(new Point(card.X + (card.Width * 0.54), card.Y + (card.Height * 0.76)), true, false);
            ctx.LineTo(new Point(card.X + (card.Width * 0.70), card.Y + (card.Height * 0.60)), true, false);
            ctx.LineTo(new Point(card.Right + 1, card.Bottom + 1), true, false);
        }
        mountain.Freeze();
        dc.DrawGeometry(background, null, mountain);
        dc.Pop();

        if (size < 32) return;

        // One 270-degree arc with an arrowhead: the "sync" half of the name.
        var center = new Point(size / 2, size / 2);
        var arcRadius = (card.Width / 2) + (size * 0.085);
        var pen = new Pen(ink, size * 0.05)
        {
            StartLineCap = PenLineCap.Round,
            EndLineCap = PenLineCap.Round,
        };
        pen.Freeze();

        const double startAngle = 315; // gap across the top: 315 -> 225 clockwise
        const double endAngle = 225;

        var arc = new StreamGeometry();
        using (var ctx = arc.Open())
        {
            ctx.BeginFigure(OnCircle(center, arcRadius, startAngle), false, false);
            ctx.ArcTo(
                OnCircle(center, arcRadius, endAngle),
                new Size(arcRadius, arcRadius),
                rotationAngle: 0,
                isLargeArc: true,
                SweepDirection.Clockwise,
                isStroked: true,
                isSmoothJoin: false);
        }
        arc.Freeze();
        dc.DrawGeometry(null, pen, arc);

        // Arrowhead at the end of the arc, along its tangent.
        var tip = OnCircle(center, arcRadius, endAngle);
        var radians = endAngle * Math.PI / 180;
        var tangent = new Vector(-Math.Sin(radians), Math.Cos(radians));
        var normal = new Vector(-tangent.Y, tangent.X);
        var head = size * 0.075;

        var arrow = new StreamGeometry();
        using (var ctx = arrow.Open())
        {
            ctx.BeginFigure(tip, true, true);
            ctx.LineTo(tip - (tangent * head) + (normal * head * 0.75), true, false);
            ctx.LineTo(tip - (tangent * head) - (normal * head * 0.75), true, false);
        }
        arrow.Freeze();
        dc.DrawGeometry(ink, null, arrow);
    }

    private static Point OnCircle(Point center, double radius, double degrees)
    {
        var radians = degrees * Math.PI / 180;
        return new Point(
            center.X + (radius * Math.Cos(radians)),
            center.Y + (radius * Math.Sin(radians)));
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
