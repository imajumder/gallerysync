namespace GallerySync.Core;

/// <summary>A download body and the object offset it starts at.</summary>
public sealed record DownloadStream(Stream Content, long StartOffset) : IAsyncDisposable
{
    public ValueTask DisposeAsync() => Content.DisposeAsync();
}

/// <summary>
/// What the laptop needs from a backend. Both apps implement one store interface so a second
/// backend is additive; v1 has exactly one implementation, <see cref="SupabaseClient"/>.
/// </summary>
public interface ICloudStore
{
    /// <summary>auth.users id, which is also the owner_id inside every object key.</summary>
    string? UserId { get; }

    Task SignInAsync(string email, string password, CancellationToken cancellationToken = default);

    /// <summary>Rows in one state, oldest first (§5.4).</summary>
    Task<IReadOnlyList<PhotoRow>> ListByStateAsync(string state, int limit = 20, CancellationToken cancellationToken = default);

    /// <summary>
    /// The object's bytes from [offset] (§5.5). StartOffset is where the stream
    /// actually begins: the server may ignore a range and send the whole object,
    /// and the caller must then restart its partial file instead of appending.
    /// </summary>
    Task<DownloadStream> DownloadAsync(string objectKey, long offset = 0, CancellationToken cancellationToken = default);

    /// <summary>HEAD, with the size when the object is there (§5.6).</summary>
    Task<(bool Exists, long Size)> HeadObjectAsync(string objectKey, CancellationToken cancellationToken = default);

    /// <summary>404/400 count as already gone (§5.8).</summary>
    Task DeleteObjectAsync(string objectKey, CancellationToken cancellationToken = default);

    /// <summary>Compare-and-set; null means the row was no longer in <paramref name="from"/>.</summary>
    Task<PhotoRow?> MarkStateAsync(
        string id,
        string from,
        string to,
        string? purgedReason = null,
        CancellationToken cancellationToken = default);

    Task<PhotoRow?> GetRowAsync(string id, CancellationToken cancellationToken = default);

    /// <summary>A real authenticated query, small enough to be free (§5.10).</summary>
    Task KeepAliveAsync(CancellationToken cancellationToken = default);
}
