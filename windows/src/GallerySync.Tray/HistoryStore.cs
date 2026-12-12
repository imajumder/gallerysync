using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace GallerySync.Tray;

/// <summary>
/// Structured run history for the History page. The log file is for reading in
/// full; this is the same runs reduced to what is worth skimming, capped so the
/// file cannot grow forever.
/// </summary>
internal sealed class HistoryStore
{
    public sealed record Run(
        DateTime At,
        int Downloaded,
        int Verified,
        int Purged,
        long Bytes,
        bool Ok,
        string Summary)
    {
        [JsonIgnore]
        public string When => At.ToString("d MMM HH:mm");

        [JsonIgnore]
        public string Detail =>
            $"{Downloaded} downloaded · {Verified} verified · {Purged} purged · {Bytes / (1024.0 * 1024.0):F1} MiB";

        [JsonIgnore]
        public string Tone => Ok ? "ok" : "problem";
    }

    private readonly string _path = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync", "history.json");

    public IReadOnlyList<Run> Load()
    {
        try
        {
            if (!File.Exists(_path)) return [];
            return JsonSerializer.Deserialize<List<Run>>(File.ReadAllText(_path)) ?? [];
        }
        catch (Exception exception) when (exception is IOException or JsonException or UnauthorizedAccessException)
        {
            return [];
        }
    }

    public void Add(Run run)
    {
        var all = Load().Prepend(run).Take(200).ToList();
        System.IO.Directory.CreateDirectory(System.IO.Path.GetDirectoryName(_path)!);
        File.WriteAllText(_path, JsonSerializer.Serialize(all));
    }
}
