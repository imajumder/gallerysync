using System.IO;
using System.Text.Json;

namespace GallerySync.Tray;

/// <summary>
/// The user's "keep" pins, in their own small file: they survive uninstall (like
/// the settings) and are deliberately independent of a complete project setup,
/// since a library can exist before credentials do.
/// </summary>
internal sealed class KeptStore
{
    private readonly string _path = System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync", "kept.json");

    public HashSet<string> Load()
    {
        try
        {
            if (!File.Exists(_path)) return [];
            return JsonSerializer.Deserialize<HashSet<string>>(File.ReadAllText(_path)) ?? [];
        }
        catch (Exception exception) when (exception is IOException or JsonException or UnauthorizedAccessException)
        {
            return [];
        }
    }

    public void Save(HashSet<string> kept)
    {
        System.IO.Directory.CreateDirectory(System.IO.Path.GetDirectoryName(_path)!);
        File.WriteAllText(_path, JsonSerializer.Serialize(kept));
    }
}
