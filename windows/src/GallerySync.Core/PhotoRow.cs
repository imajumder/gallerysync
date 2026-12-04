using System.Text.Json.Serialization;

namespace GallerySync.Core;

/// <summary>One row of public.photos (docs/PROTOCOL.md §3, §5). Only the columns a consumer needs.</summary>
public sealed record PhotoRow
{
    [JsonPropertyName("id")] public string Id { get; init; } = string.Empty;

    [JsonPropertyName("content_hash")] public string ContentHash { get; init; } = string.Empty;

    [JsonPropertyName("byte_size")] public long ByteSize { get; init; }

    [JsonPropertyName("mime_type")] public string MimeType { get; init; } = string.Empty;

    [JsonPropertyName("object_key")] public string ObjectKey { get; init; } = string.Empty;

    [JsonPropertyName("original_filename")] public string? OriginalFilename { get; init; }

    [JsonPropertyName("captured_at")] public DateTimeOffset? CapturedAt { get; init; }

    [JsonPropertyName("created_at")] public DateTimeOffset? CreatedAt { get; init; }

    [JsonPropertyName("state")] public string State { get; init; } = string.Empty;

    [JsonPropertyName("download_count")] public int DownloadCount { get; init; }

    /// <summary>The photo's own time, falling back to when the row was created (§6).</summary>
    public DateTimeOffset WhenUtc => CapturedAt ?? CreatedAt ?? DateTimeOffset.UtcNow;
}

/// <summary>The columns listed in §5.4, so a poll is small.</summary>
public static class PhotoColumns
{
    public const string List =
        "id,content_hash,byte_size,mime_type,object_key,original_filename,captured_at,created_at,state,download_count";
}
