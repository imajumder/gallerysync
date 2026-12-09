using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace GallerySync.Core;

/// <summary>
/// Protocol primitives for version 1 (docs/PROTOCOL.md), ported from
/// tools/loopcheck/lib/protocol.mjs. Both implementations answer to the same
/// shared/testvectors/*.json, so a divergence is a red test and not a surprise in the field.
/// </summary>
public static partial class Protocol
{
    public const int Version = 2;

    /// <summary>The Free-plan ceiling: 50 MiB, rejected on the producer before any network call.</summary>
    public const long MaxUploadBytes = 50L * 1024 * 1024;

    public const int MaxFilenameChars = 120;

    public static readonly IReadOnlyList<string> States = ["pending", "uploaded", "downloaded", "purged"];

    private static readonly Dictionary<string, string> MimeToExtension = new(StringComparer.Ordinal)
    {
        ["image/jpeg"] = "jpg",
        ["image/png"] = "png",
        ["image/webp"] = "webp",
        ["image/heic"] = "heic",
        ["image/heif"] = "heif",
        ["video/mp4"] = "mp4",
        ["video/3gpp"] = "3gp",
        ["video/webm"] = "webm",
        ["video/quicktime"] = "mov",
    };

    private static readonly Dictionary<(string From, string To), string[]> AllowedTransitions = new()
    {
        [("pending", "uploaded")] = ["producer"],
        [("pending", "purged")] = ["producer", "consumer"],
        [("uploaded", "downloaded")] = ["consumer"],
        [("downloaded", "purged")] = ["consumer"],
    };

    [GeneratedRegex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")]
    private static partial Regex OwnerIdPattern();

    [GeneratedRegex("^[0-9a-f]{64}$")]
    private static partial Regex ContentHashPattern();

    [GeneratedRegex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])$", RegexOptions.IgnoreCase)]
    private static partial Regex ReservedDeviceNamePattern();

    [GeneratedRegex("[\\u0000-\\u001f\\u007f<>:\"/\\\\|?*]")]
    private static partial Regex IllegalFilenamePattern();

    [GeneratedRegex("\\s+")]
    private static partial Regex WhitespaceRunPattern();

    [GeneratedRegex("^[.\\s]+")]
    private static partial Regex LeadingDotsOrSpacesPattern();

    [GeneratedRegex("[.\\s]+$")]
    private static partial Regex TrailingDotsOrSpacesPattern();

    // ------------------------------------------------------------------ hashing

    public static string Sha256Hex(ReadOnlySpan<byte> bytes) => Convert.ToHexStringLower(SHA256.HashData(bytes));

    public static string Sha256Hex(string utf8) => Sha256Hex(Encoding.UTF8.GetBytes(utf8));

    public static string Sha256HexOfFile(string path)
    {
        using var stream = File.OpenRead(path);
        return Convert.ToHexStringLower(SHA256.HashData(stream));
    }

    // -------------------------------------------------------------- object keys

    public static string ExtensionForMime(string mimeType)
    {
        if (MimeToExtension.TryGetValue(mimeType ?? string.Empty, out var ext)) return ext;
        var allowed = string.Join(", ", MimeToExtension.Keys);
        throw new ProtocolException("E_UNSUPPORTED_MIME", $"{mimeType} (allowed: {allowed})");
    }

    /// <summary>Content-addressed key: owner/hh/&lt;sha256&gt;.ext. Never depends on time, device or filename.</summary>
    public static string ObjectKey(string? ownerId, string? contentHash, string mimeType)
    {
        var owner = ownerId ?? string.Empty;
        var hash = contentHash ?? string.Empty;

        if (!OwnerIdPattern().IsMatch(owner))
        {
            throw new ProtocolException("E_BAD_OWNER", ownerId ?? "(null)");
        }
        if (!ContentHashPattern().IsMatch(hash))
        {
            throw new ProtocolException("E_BAD_HASH", contentHash ?? "(null)");
        }
        return $"{owner}/{hash[..2]}/{hash}.{ExtensionForMime(mimeType)}";
    }

    // ---------------------------------------------------------------- state machine

    public static bool IsTransitionAllowed(string from, string to, string actor)
    {
        if (!States.Contains(from) || !States.Contains(to)) return false;
        if (from == to) return from != "purged";
        return AllowedTransitions.TryGetValue((from, to), out var actors) && actors.Contains(actor);
    }

    public static void AssertTransition(string from, string to, string actor)
    {
        if (!States.Contains(from) || !States.Contains(to))
        {
            throw new ProtocolException("E_STATE", $"unknown state {from} -> {to}");
        }
        if (!IsTransitionAllowed(from, to, actor))
        {
            throw new ProtocolException("E_STATE", $"illegal transition {from} -> {to} by {actor}");
        }
    }

    // ------------------------------------------------------------------ filenames

    /// <summary>
    /// The name to write on Windows, from hostile metadata (§8). The extension always comes
    /// from mime_type, never from the supplied name.
    /// </summary>
    public static string SanitizeFilename(string? originalFilename, string contentHash, string mimeType)
    {
        var ext = ExtensionForMime(mimeType);
        var name = originalFilename ?? string.Empty;

        var lastSeparator = name.LastIndexOfAny(['/', '\\']);
        if (lastSeparator >= 0) name = name[(lastSeparator + 1)..];

        name = IllegalFilenamePattern().Replace(name, string.Empty);
        name = WhitespaceRunPattern().Replace(name, " ").Trim();
        name = LeadingDotsOrSpacesPattern().Replace(name, string.Empty);
        name = TrailingDotsOrSpacesPattern().Replace(name, string.Empty);

        var stem = name;
        var dot = stem.LastIndexOf('.');
        if (dot > 0) stem = stem[..dot];
        stem = TrailingDotsOrSpacesPattern().Replace(stem, string.Empty).Trim();

        if (ReservedDeviceNamePattern().IsMatch(stem)) stem = "_" + stem;

        var maxStem = MaxFilenameChars - 1 - ext.Length;
        if (stem.Length > maxStem) stem = stem[..maxStem];
        if (stem.Length == 0)
        {
            var fallback = (contentHash ?? string.Empty).PadRight(8, '0')[..8];
            stem = $"photo-{fallback}";
        }

        return $"{stem}.{ext}";
    }

    // ------------------------------------------------------------------- folder

    public const string LayoutYearMonth = "year-month";
    public const string LayoutFlat = "flat";

    /// <summary>
    /// {root}\yyyy\MM from the photo's time (else the row's creation time), or
    /// the root itself when the user chose a flat library (§6, §8).
    /// </summary>
    public static string DestinationFolder(string root, DateTimeOffset whenUtc, string? layout = null)
    {
        if (layout == LayoutFlat) return root;

        var local = whenUtc.ToLocalTime();
        return Path.Combine(root, local.ToString("yyyy"), local.ToString("MM"));
    }
}

/// <summary>A failure that maps to one of the shared codes (docs/PROTOCOL.md §7).</summary>
public sealed class ProtocolException(string code, string message) : Exception($"{code}: {message}")
{
    public string Code { get; } = code;
}

/// <summary>
/// Writes a downloaded body to disk while hashing it, and fsyncs on close, so the bytes can be
/// renamed into place only once their hash is known and durable (§5.5).
/// </summary>
public sealed class HashingFileStream : Stream
{
    private readonly FileStream _inner;
    private readonly IncrementalHash _hash;
    private string? _digest;
    private bool _disposed;

    private HashingFileStream(FileStream inner, IncrementalHash hash)
    {
        _inner = inner;
        _hash = hash;
    }

    public static HashingFileStream Create(string path) => new(
        new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.None, 64 * 1024, FileOptions.WriteThrough),
        IncrementalHash.CreateHash(HashAlgorithmName.SHA256));

    /// <summary>
    /// Continues a partial download: the bytes already on disk are hashed first,
    /// so the digest at the end still covers the whole file.
    /// </summary>
    public static HashingFileStream CreateAppending(string path)
    {
        var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        using (var existing = File.OpenRead(path))
        {
            var buffer = new byte[64 * 1024];
            int read;
            while ((read = existing.Read(buffer, 0, buffer.Length)) > 0)
            {
                hash.AppendData(buffer, 0, read);
            }
        }

        return new HashingFileStream(
            new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.None, 64 * 1024, FileOptions.WriteThrough),
            hash);
    }

    /// <summary>Lowercase hex of everything written so far. Flushes and closes first.</summary>
    public string FinishAndDigest()
    {
        if (_digest is not null) return _digest;
        _inner.Flush(true);
        _inner.Dispose();
        _digest = Convert.ToHexStringLower(_hash.GetHashAndReset());
        return _digest;
    }

    public override bool CanRead => false;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position
    {
        get => throw new NotSupportedException();
        set => throw new NotSupportedException();
    }

    public override void Write(byte[] buffer, int offset, int count)
    {
        _inner.Write(buffer, offset, count);
        _hash.AppendData(buffer, offset, count);
    }

    public override void Write(ReadOnlySpan<byte> buffer)
    {
        _inner.Write(buffer);
        _hash.AppendData(buffer);
    }

    public override async Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken)
    {
        await _inner.WriteAsync(buffer.AsMemory(offset, count), cancellationToken).ConfigureAwait(false);
        _hash.AppendData(buffer, offset, count);
    }

    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken cancellationToken = default)
    {
        await _inner.WriteAsync(buffer, cancellationToken).ConfigureAwait(false);
        _hash.AppendData(buffer.Span);
    }

    public override void Flush() => _inner.Flush();

    public override Task FlushAsync(CancellationToken cancellationToken) => _inner.FlushAsync(cancellationToken);

    public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();

    protected override void Dispose(bool disposing)
    {
        if (disposing && !_disposed)
        {
            _disposed = true;
            _inner.Dispose();
            _hash.Dispose();
        }
        base.Dispose(disposing);
    }
}
