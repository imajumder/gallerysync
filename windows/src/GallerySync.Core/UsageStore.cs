using System.Text.Json;
using System.Text.Json.Serialization;

namespace GallerySync.Core;

/// <summary>
/// How many bytes this laptop has downloaded this calendar month - the app-side
/// answer to "how much of the free 5 GB egress have I used?". Supabase's own
/// org-level figure needs a Management API token, which a client must never
/// hold, so this is deliberately labelled as app-side accounting.
/// </summary>
public sealed class UsageStore(string? directory = null)
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web) { WriteIndented = true };

    public string Directory { get; } = directory ?? Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync");

    public string FilePath => Path.Combine(Directory, "usage.json");

    public sealed record Usage(string Month, long Bytes);

    /// <summary>This month's total. A stored month that is not the current one reads as zero.</summary>
    public Usage Snapshot(DateTimeOffset? now = null)
    {
        var month = MonthOf(now ?? DateTimeOffset.Now);
        var stored = Read();
        return stored is not null && stored.Month == month ? stored : new Usage(month, 0);
    }

    /// <summary>Adds one run's downloaded bytes and returns the new total.</summary>
    public Usage Add(long downloadedBytes, DateTimeOffset? now = null)
    {
        var current = Snapshot(now);
        var updated = current with { Bytes = current.Bytes + Math.Max(0, downloadedBytes) };

        System.IO.Directory.CreateDirectory(Directory);
        File.WriteAllText(FilePath, JsonSerializer.Serialize(updated, Json));
        return updated;
    }

    private Usage? Read()
    {
        try
        {
            if (!File.Exists(FilePath)) return null;
            return JsonSerializer.Deserialize<Usage>(File.ReadAllText(FilePath), Json);
        }
        catch (Exception exception) when (exception is IOException or JsonException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    private static string MonthOf(DateTimeOffset now) => now.ToString("yyyy-MM");
}
