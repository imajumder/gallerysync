using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media.Imaging;

namespace GallerySync.Tray;

/// <summary>
/// The system's own thumbnail for a file - the frame Explorer shows for a video,
/// or a preview of a HEIC photo. WPF can decode neither, and the shell already
/// has the codecs, so asking it is both smaller and more accurate than shipping
/// our own video decoder.
/// </summary>
internal static class ShellThumbnail
{
    /// <summary>Null when the shell has no thumbnail (or no codec) for this file.</summary>
    public static BitmapSource? TryGet(string path, int size)
    {
        try
        {
            var iid = typeof(IShellItemImageFactory).GUID;
            var factory = SHCreateItemFromParsingName(path, IntPtr.Zero, ref iid);
            if (factory is null) return null;

            try
            {
                factory.GetImage(new SIZE { cx = size, cy = size }, SIIGBFThumbnailOnly, out var handle);
                if (handle == IntPtr.Zero) return null;

                try
                {
                    var source = Imaging.CreateBitmapSourceFromHBitmap(
                        handle, IntPtr.Zero, Int32Rect.Empty, BitmapSizeOptions.FromEmptyOptions());
                    source.Freeze();
                    return source;
                }
                finally
                {
                    DeleteObject(handle);
                }
            }
            finally
            {
                Marshal.ReleaseComObject(factory);
            }
        }
        catch (Exception)
        {
            // A missing codec, a strange file or a shell failure: the caller
            // falls back to the play card.
            return null;
        }
    }

    private const int SIIGBFThumbnailOnly = 0x08;

    [ComImport]
    [Guid("bcc18b79-ba16-442f-80c4-8a59c30c463b")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellItemImageFactory
    {
        void GetImage(SIZE size, int flags, out IntPtr phbm);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SIZE
    {
        public int cx;
        public int cy;
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = false)]
    private static extern IShellItemImageFactory SHCreateItemFromParsingName(
        string path, IntPtr pbc, ref Guid riid);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteObject(IntPtr hObject);
}
