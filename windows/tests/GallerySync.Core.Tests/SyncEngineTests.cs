using System.Text;
using GallerySync.Core;

namespace GallerySync.Core.Tests;

public sealed class SyncEngineTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "gallerysync-tests", Guid.NewGuid().ToString("N"));
    private readonly FakeStore _store = new();

    public SyncEngineTests() => Directory.CreateDirectory(_root);

    public void Dispose()
    {
        _store.Dispose();
        try
        {
            Directory.Delete(_root, recursive: true);
        }
        catch (IOException)
        {
            // A leftover temp folder is not worth failing a green test over.
        }
    }

    private SyncEngine Engine() => new(_store, _root, _ => { });

    private PhotoRow Queue(string originalFilename, string mimeType, byte[] bytes, DateTimeOffset? capturedAt = null)
    {
        var hash = Protocol.Sha256Hex(bytes);
        var key = Protocol.ObjectKey(_store.UserId, hash, mimeType);
        var row = new PhotoRow
        {
            Id = Guid.NewGuid().ToString(),
            ContentHash = hash,
            ByteSize = bytes.LongLength,
            MimeType = mimeType,
            ObjectKey = key,
            OriginalFilename = originalFilename,
            CapturedAt = capturedAt ?? new DateTimeOffset(2026, 12, 4, 10, 15, 0, TimeSpan.Zero),
            CreatedAt = new DateTimeOffset(2026, 12, 4, 10, 16, 0, TimeSpan.Zero),
            State = "uploaded",
        };
        _store.Rows[row.Id] = row;
        _store.Objects[key] = bytes;
        return row;
    }

    [Fact]
    public async Task A_queued_photo_lands_byte_identical_and_the_object_goes()
    {
        var bytes = Encoding.UTF8.GetBytes("not really a jpeg, but the hash does not care");
        var row = Queue("IMG_0001.jpg", "image/jpeg", bytes);

        var report = await Engine().RunOnceAsync();

        var expected = Path.Combine(_root, "2026", "12", "IMG_0001.jpg");
        Assert.True(File.Exists(expected), $"expected {expected}");
        Assert.Equal(row.ContentHash, Protocol.Sha256HexOfFile(expected));
        Assert.Equal(row.CapturedAt!.Value.UtcDateTime, File.GetLastWriteTimeUtc(expected));
        Assert.Equal(row.CapturedAt!.Value.UtcDateTime, File.GetCreationTimeUtc(expected));
        Assert.DoesNotContain(row.ObjectKey, _store.Objects.Keys);
        Assert.Equal("purged", _store.Rows[row.Id].State);
        Assert.Equal(1, report.Downloaded);
        Assert.Equal(1, report.Purged);
        Assert.True(report.Ok);
        Assert.Empty(Directory.GetFiles(Path.GetDirectoryName(expected)!, "*.part"));
    }

    [Fact]
    public async Task A_downloaded_row_with_the_object_still_there_is_deleted_without_downloading_again()
    {
        var bytes = Encoding.UTF8.GetBytes("already on disk after a crash between write and delete");
        var row = Queue("IMG_0002.jpg", "image/jpeg", bytes);

        // Simulate the crash: file written and row advanced, object not deleted.
        var folder = Path.Combine(_root, "2026", "12");
        Directory.CreateDirectory(folder);
        var target = Path.Combine(folder, "IMG_0002.jpg");
        await File.WriteAllBytesAsync(target, bytes);
        _store.Rows[row.Id] = row with { State = "downloaded" };

        var report = await Engine().RunOnceAsync();

        Assert.Equal(0, _store.Downloads);
        Assert.Equal(1, report.Reused);
        Assert.DoesNotContain(row.ObjectKey, _store.Objects.Keys);
        Assert.Equal("purged", _store.Rows[row.Id].State);
        Assert.Equal(row.ContentHash, Protocol.Sha256HexOfFile(target));
    }

    [Fact]
    public async Task Bytes_that_do_not_match_the_hash_never_become_a_file()
    {
        var bytes = Encoding.UTF8.GetBytes("what the row says");
        var row = Queue("IMG_0003.jpg", "image/jpeg", bytes);
        _store.Objects[row.ObjectKey] = Encoding.UTF8.GetBytes("something else entirely");

        var exception = await Assert.ThrowsAsync<StoreException>(() => Engine().RunOnceAsync());

        Assert.Equal(ErrorCodes.HashMismatch, exception.Code);
        var folder = Path.Combine(_root, "2026", "12");
        Assert.False(File.Exists(Path.Combine(folder, "IMG_0003.jpg")));
        Assert.Empty(Directory.GetFiles(folder, "*.part"));
        Assert.Equal("uploaded", _store.Rows[row.Id].State);
        Assert.Contains(row.ObjectKey, _store.Objects.Keys);
        Assert.Equal(2, _store.Downloads); // one retry, per §5.5
    }

    [Fact]
    public void The_disk_guard_refuses_an_impossible_download_but_allows_a_normal_one()
    {
        Assert.True(SyncEngine.HasDiskSpace(_root, 1024));
        Assert.False(SyncEngine.HasDiskSpace(_root, long.MaxValue / 2));
    }

    [Fact]
    public async Task A_partial_download_resumes_from_what_is_on_disk()
    {
        var bytes = Encoding.UTF8.GetBytes(new string('x', 5000) + "the end");
        var row = Queue("VID_0001.mp4", "video/mp4", bytes);

        var folder = Path.Combine(_root, "2026", "12");
        Directory.CreateDirectory(folder);
        var part = Path.Combine(folder, "VID_0001.mp4.part");
        await File.WriteAllBytesAsync(part, bytes.Take(2000).ToArray());

        var report = await Engine().RunOnceAsync();

        var expected = Path.Combine(folder, "VID_0001.mp4");
        Assert.True(File.Exists(expected));
        Assert.Equal(row.ContentHash, Protocol.Sha256HexOfFile(expected));
        Assert.Equal(2000, _store.LastOffset);
        // Only the bytes that crossed the network count as egress.
        Assert.Equal(bytes.Length - 2000, report.BytesDownloaded);
    }

    [Fact]
    public async Task A_name_taken_by_other_bytes_becomes_a_numbered_copy()
    {
        var bytes = Encoding.UTF8.GetBytes("the new photo");
        Queue("IMG_0004.jpg", "image/jpeg", bytes);

        var folder = Path.Combine(_root, "2026", "12");
        Directory.CreateDirectory(folder);
        await File.WriteAllBytesAsync(Path.Combine(folder, "IMG_0004.jpg"), Encoding.UTF8.GetBytes("a different photo"));

        await Engine().RunOnceAsync();

        Assert.True(File.Exists(Path.Combine(folder, "IMG_0004 (2).jpg")));
        Assert.Equal("a different photo",
            Encoding.UTF8.GetString(await File.ReadAllBytesAsync(Path.Combine(folder, "IMG_0004.jpg"))));
    }

    [Fact]
    public async Task Hostile_filenames_are_sanitised_into_the_destination_folder()
    {
        Queue("../../etc/passwd", "image/jpeg", Encoding.UTF8.GetBytes("traversal"));

        await Engine().RunOnceAsync();

        Assert.True(File.Exists(Path.Combine(_root, "2026", "12", "passwd.jpg")));
    }

    /// <summary>In-memory store with the same semantics the server enforces.</summary>
    private sealed class FakeStore : ICloudStore, IDisposable
    {
        public string? UserId => "0b7b1f4e-9a3c-4e6b-8f2d-1c5a7e9b0d31";
        public Dictionary<string, PhotoRow> Rows { get; } = [];
        public Dictionary<string, byte[]> Objects { get; } = [];
        public int Downloads { get; private set; }

        public Task SignInAsync(string email, string password, CancellationToken cancellationToken = default) =>
            Task.CompletedTask;

        public Task<IReadOnlyList<PhotoRow>> ListByStateAsync(string state, int limit = 20, CancellationToken cancellationToken = default) =>
            Task.FromResult<IReadOnlyList<PhotoRow>>(Rows.Values
                .Where(row => row.State == state)
                .OrderBy(row => row.CreatedAt)
                .Take(limit)
                .ToList());

        public Task<DownloadStream> DownloadAsync(string objectKey, long offset = 0, CancellationToken cancellationToken = default)
        {
            Downloads++;
            LastOffset = offset;
            if (!Objects.TryGetValue(objectKey, out var bytes))
            {
                throw new StoreException(new ErrorInfo(ErrorCodes.NotFound, false, "repair"), objectKey, 404);
            }

            var start = (int)Math.Min(offset, bytes.Length);
            return Task.FromResult(new DownloadStream(
                new MemoryStream(bytes, start, bytes.Length - start, writable: false),
                start));
        }

        public long LastOffset { get; private set; }

        public Task<(bool Exists, long Size)> HeadObjectAsync(string objectKey, CancellationToken cancellationToken = default) =>
            Task.FromResult(Objects.TryGetValue(objectKey, out var bytes) ? (true, bytes.LongLength) : (false, 0L));

        public Task DeleteObjectAsync(string objectKey, CancellationToken cancellationToken = default)
        {
            Objects.Remove(objectKey);
            return Task.CompletedTask;
        }

        public Task<PhotoRow?> MarkStateAsync(
            string id, string from, string to, string? purgedReason = null, CancellationToken cancellationToken = default)
        {
            if (!Rows.TryGetValue(id, out var row) || row.State != from) return Task.FromResult<PhotoRow?>(null);
            var updated = row with { State = to };
            Rows[id] = updated;
            return Task.FromResult<PhotoRow?>(updated);
        }

        public Task<PhotoRow?> GetRowAsync(string id, CancellationToken cancellationToken = default) =>
            Task.FromResult(Rows.GetValueOrDefault(id));

        public Task KeepAliveAsync(CancellationToken cancellationToken = default) => Task.CompletedTask;

        public void Dispose() => Objects.Clear();
    }
}
