namespace GallerySync.Core;

public sealed class SyncReport
{
    public int Downloaded { get; set; }
    public int Verified { get; set; }
    public int Reused { get; set; }
    public int Purged { get; set; }
    public long BytesDownloaded { get; set; }
    public List<string> Problems { get; } = [];
    public bool Ok => Problems.Count == 0;

    public string Summary =>
        $"{Downloaded} downloaded, {Verified} verified, {Reused} already on disk, "
        + $"{Purged} purged, {BytesDownloaded / (1024.0 * 1024.0):F1} MiB";
}

/// <summary>
/// The consumer half of docs/PROTOCOL.md, in the order the invariants require:
/// download → hash → write → re-hash the file on disk → mark downloaded → delete the object → purge.
/// There is no resume path: every step is idempotent and the rows describe what is left to do.
/// </summary>
public sealed class SyncEngine(
    ICloudStore store,
    string destinationRoot,
    Action<string> log,
    string layout = Protocol.LayoutYearMonth,
    long maxBytesPerSecond = 0)
{
    private const int MaxPasses = 4;
    private const int PageSize = 20;

    public async Task<SyncReport> RunOnceAsync(CancellationToken cancellationToken = default)
    {
        var report = new SyncReport();
        Directory.CreateDirectory(destinationRoot);

        for (var pass = 0; pass < MaxPasses; pass++)
        {
            // Repair first: a `downloaded` row whose object survived a crash is the case where
            // deleting without checking would lose the photo on the other side.
            var rows = new List<PhotoRow>();
            rows.AddRange(await store.ListByStateAsync("downloaded", PageSize, cancellationToken).ConfigureAwait(false));
            rows.AddRange(await store.ListByStateAsync("uploaded", PageSize, cancellationToken).ConfigureAwait(false));

            if (rows.Count == 0) return report;

            foreach (var row in rows)
            {
                cancellationToken.ThrowIfCancellationRequested();
                await CompleteAsync(row, report, cancellationToken).ConfigureAwait(false);
            }
        }

        var remaining = (await store.ListByStateAsync("downloaded", PageSize, cancellationToken).ConfigureAwait(false)).Count
                        + (await store.ListByStateAsync("uploaded", PageSize, cancellationToken).ConfigureAwait(false)).Count;
        if (remaining > 0)
        {
            report.Problems.Add($"{remaining} row(s) still in flight after {MaxPasses} passes");
        }
        return report;
    }

    private async Task CompleteAsync(PhotoRow row, SyncReport report, CancellationToken cancellationToken)
    {
        var folder = Protocol.DestinationFolder(destinationRoot, row.WhenUtc, layout);
        Directory.CreateDirectory(folder);

        var name = Protocol.SanitizeFilename(row.OriginalFilename, row.ContentHash, row.MimeType);
        var target = ResolveTarget(folder, name, row.ContentHash);

        var onDisk = File.Exists(target) && Protocol.Sha256HexOfFile(target) == row.ContentHash;
        if (onDisk)
        {
            report.Reused++;
        }
        else
        {
            if (!HasDiskSpace(destinationRoot, row.ByteSize))
            {
                // Leave the row uploaded: the object stays until there is room.
                report.Problems.Add($"not enough disk space for {Path.GetFileName(target)}");
                return;
            }

            await DownloadAndWriteAsync(row, target, report, cancellationToken).ConfigureAwait(false);
        }

        if (row.State == "uploaded")
        {
            // Only now, with the bytes durable and re-hashed, may the row claim `downloaded` (I2).
            var marked = await store.MarkStateAsync(row.Id, "uploaded", "downloaded", null, cancellationToken)
                .ConfigureAwait(false);
            if (marked is null)
            {
                var current = await store.GetRowAsync(row.Id, cancellationToken).ConfigureAwait(false);
                if (current is null || current.State != "downloaded") return;
                row = current;
            }
            else
            {
                row = marked;
            }
            report.Verified++;
        }

        if (row.State != "downloaded") return;

        var (exists, _) = await store.HeadObjectAsync(row.ObjectKey, cancellationToken).ConfigureAwait(false);
        if (exists)
        {
            await store.DeleteObjectAsync(row.ObjectKey, cancellationToken).ConfigureAwait(false);
            log($"deleted the cloud copy of {Path.GetFileName(target)}");
        }

        var purged = await store.MarkStateAsync(row.Id, "downloaded", "purged", "synced", cancellationToken)
            .ConfigureAwait(false);
        if (purged is null)
        {
            log($"{Path.GetFileName(target)} was already purged by another process");
        }
        report.Purged++;
        log($"synced {Path.GetFileName(target)}");
    }

    private async Task DownloadAndWriteAsync(PhotoRow row, string target, SyncReport report, CancellationToken cancellationToken)
    {
        var part = target + ".part";

        for (var attempt = 1; attempt <= 2; attempt++)
        {
            // Resume what an earlier attempt - or an earlier run after a drop -
            // already wrote. The hash at the end covers the whole file either way.
            var existing = File.Exists(part) ? new FileInfo(part).Length : 0;
            if (existing >= row.ByteSize)
            {
                // Longer than the object: stale or corrupt, so start over.
                File.Delete(part);
                existing = 0;
            }

            try
            {
                var download = await store.DownloadAsync(row.ObjectKey, existing, cancellationToken).ConfigureAwait(false);
                await using var source = download.Content;

                if (download.StartOffset != existing)
                {
                    // The server ignored the range and sent the whole object.
                    if (File.Exists(part)) File.Delete(part);
                    existing = 0;
                }

                var sink = existing > 0
                    ? HashingFileStream.CreateAppending(part)
                    : HashingFileStream.Create(part);
                try
                {
                    await CopyAsync(source, sink, cancellationToken).ConfigureAwait(false);
                    var digest = sink.FinishAndDigest();
                    var size = new FileInfo(part).Length;

                    if (digest != row.ContentHash)
                    {
                        throw new StoreException(
                            new ErrorInfo(ErrorCodes.HashMismatch, false, "fail"),
                            $"{row.ObjectKey} hashed {digest}, expected {row.ContentHash}");
                    }

                    // Same folder, same volume: the rename is atomic, so no reader ever sees a
                    // half-written photo, and the hash above covers exactly the bytes in the file.
                    File.Move(part, target, overwrite: false);
                    ApplyTimestamps(target, row.WhenUtc);

                    // Only the bytes that crossed the network count as egress.
                    report.BytesDownloaded += size - existing;
                    report.Downloaded++;
                    return;
                }
                finally
                {
                    await sink.DisposeAsync().ConfigureAwait(false);
                }
            }
            catch (StoreException exception) when (exception.Code == ErrorCodes.HashMismatch)
            {
                // §5.5: delete the .part, retry once, then leave the row uploaded and surface it.
                if (File.Exists(part)) File.Delete(part);
                if (attempt == 1) log($"hash mismatch reading {row.ObjectKey}; retrying once");
            }
            // Any other failure keeps the .part: the next run resumes instead of
            // re-downloading the whole video.
        }

        throw new StoreException(
            new ErrorInfo(ErrorCodes.HashMismatch, false, "fail"),
            $"{row.ObjectKey} did not match after a retry; the row stays uploaded");
    }

    /// <summary>
    /// {name}.ext if free, {name} (2).ext if occupied by different bytes, and the existing file
    /// when it already holds this photo. Existing files are never overwritten (§8).
    /// </summary>
    private static string ResolveTarget(string folder, string name, string contentHash)
    {
        var extension = Path.GetExtension(name);
        var stem = Path.GetFileNameWithoutExtension(name);

        for (var attempt = 1; attempt <= 50; attempt++)
        {
            var candidate = Path.Combine(folder, attempt == 1 ? name : $"{stem} ({attempt}){extension}");
            if (!File.Exists(candidate)) return candidate;
            if (Protocol.Sha256HexOfFile(candidate) == contentHash) return candidate;
        }

        throw new ProtocolException("E_LOCAL_NAME_COLLISION", name);
    }

    /// <summary>
    /// The download copy loop, paced to the configured cap. A token bucket would
    /// be smoother, but "sleep until the elapsed time catches up with the bytes"
    /// is enough for a background sync and has no state to get wrong.
    /// </summary>
    private async Task CopyAsync(Stream source, Stream sink, CancellationToken cancellationToken)
    {
        var buffer = new byte[81920];
        long total = 0;
        var started = System.Diagnostics.Stopwatch.GetTimestamp();

        int read;
        while ((read = await source.ReadAsync(buffer, cancellationToken).ConfigureAwait(false)) > 0)
        {
            await sink.WriteAsync(buffer.AsMemory(0, read), cancellationToken).ConfigureAwait(false);
            total += read;

            if (maxBytesPerSecond <= 0) continue;

            var expectedMs = total * 1000.0 / maxBytesPerSecond;
            var elapsedMs = (System.Diagnostics.Stopwatch.GetTimestamp() - started)
                * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
            if (expectedMs > elapsedMs)
            {
                await Task.Delay(TimeSpan.FromMilliseconds(expectedMs - elapsedMs), cancellationToken)
                    .ConfigureAwait(false);
            }
        }
    }

    /// <summary>
    /// Room for this file plus a margin, checked before a download starts so a
    /// full disk is a problem line, not a half-written file.
    /// </summary>
    public static bool HasDiskSpace(string folder, long needed, long margin = 100L * 1024 * 1024)
    {
        try
        {
            var root = Path.GetPathRoot(Path.GetFullPath(folder));
            if (string.IsNullOrEmpty(root)) return true;
            return new DriveInfo(root).AvailableFreeSpace >= needed + margin;
        }
        catch (Exception exception) when (exception is DriveNotFoundException
            or IOException or UnauthorizedAccessException or ArgumentException)
        {
            // Cannot know: do not block a sync on a guess.
            return true;
        }
    }

    private static void ApplyTimestamps(string path, DateTimeOffset when)
    {
        var utc = when.UtcDateTime;
        File.SetLastWriteTimeUtc(path, utc);
        File.SetCreationTimeUtc(path, utc);
    }
}
