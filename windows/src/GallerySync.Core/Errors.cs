using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text.RegularExpressions;

namespace GallerySync.Core;

/// <summary>The shared codes from docs/PROTOCOL.md §7. One failure, one code, one decision.</summary>
public static class ErrorCodes
{
    public const string Unreachable = "E_UNREACHABLE";
    public const string ProjectPaused = "E_PROJECT_PAUSED";
    public const string AuthExpired = "E_AUTH_EXPIRED";
    public const string AuthInvalid = "E_AUTH_INVALID";
    public const string AuthMissing = "E_AUTH_MISSING";
    public const string Forbidden = "E_FORBIDDEN";
    public const string Conflict = "E_CONFLICT";
    public const string TooLarge = "E_TOO_LARGE";
    public const string StorageQuota = "E_STORAGE_QUOTA";
    public const string RateLimited = "E_RATE_LIMITED";
    public const string NotFound = "E_NOT_FOUND";
    public const string HashMismatch = "E_HASH_MISMATCH";
    public const string State = "E_STATE";
    public const string Schema = "E_SCHEMA";
    public const string Server = "E_SERVER";
    public const string Unknown = "E_UNKNOWN";
    public const string Config = "E_CONFIG";
}

/// <summary>What a caller does with a failure: retry it, repair from the row, or stop.</summary>
public readonly record struct ErrorInfo(
    string Code,
    bool Retryable,
    string Action,
    bool MaybePaused = false,
    TimeSpan? RetryAfter = null);

public sealed class StoreException : Exception
{
    public StoreException(ErrorInfo info, string? detail = null, int? status = null)
        : base(Describe(info.Code, status, detail))
    {
        Info = info;
        Status = status;
        Detail = detail;
    }

    public StoreException(string code, string detail, int? status = null)
        : this(new ErrorInfo(code, false, "fail"), detail, status)
    {
    }

    public ErrorInfo Info { get; }
    public string Code => Info.Code;
    public bool Retryable => Info.Retryable;
    public string Action => Info.Action;
    public bool MaybePaused => Info.MaybePaused;
    public TimeSpan? RetryAfter => Info.RetryAfter;
    public int? Status { get; }
    public string? Detail { get; }

    private static string Describe(string code, int? status, string? detail)
    {
        var head = status is null ? code : $"{code} (HTTP {status})";
        return string.IsNullOrEmpty(detail) ? head : $"{head}: {detail}";
    }
}

/// <summary>
/// The executable form of the §7 table, kept byte-for-byte in step with
/// tools/loopcheck/lib/protocol.mjs: same order of tests, same outcomes.
/// </summary>
public static partial class ErrorClassifier
{
    [GeneratedRegex("^(ENOTFOUND|EAI_AGAIN|ENETUNREACH|EHOSTUNREACH|ECONNREFUSED|ECONNRESET|ETIMEDOUT|EPIPE|UND_ERR_)$")]
    private static partial Regex TransportPattern();

    [GeneratedRegex("pgrst20[45]|42703|schema cache|column .* does not exist|relation .* does not exist")]
    private static partial Regex SchemaPattern();

    public static ErrorInfo Classify(
        int? status = null,
        string? body = null,
        string? transportCode = null,
        IReadOnlyDictionary<string, string>? headers = null)
    {
        var text = body ?? string.Empty;
        var lower = text.ToLowerInvariant();

        if (!string.IsNullOrEmpty(transportCode) && TransportPattern().IsMatch(transportCode))
        {
            // A dead hostname is also exactly how a paused Free project looks.
            return new ErrorInfo(ErrorCodes.Unreachable, true, "retry", MaybePaused: true);
        }

        if (lower.Contains("23505") || lower.Contains("duplicate key value"))
        {
            return new ErrorInfo(ErrorCodes.Conflict, false, "duplicate");
        }

        if (status == 540)
        {
            return new ErrorInfo(ErrorCodes.ProjectPaused, true, "resume-project", MaybePaused: true);
        }

        if (SchemaPattern().IsMatch(lower))
        {
            return new ErrorInfo(ErrorCodes.Schema, false, "migrate");
        }

        // The server's own schema refused the row or the object type: a check
        // constraint (23514) or a storage MIME refusal (415) means the project
        // is behind this client, exactly like a missing column.
        if (status == 415 || lower.Contains("23514"))
        {
            return new ErrorInfo(ErrorCodes.Schema, false, "migrate");
        }

        if (status == 401)
        {
            if (lower.Contains("expired")) return new ErrorInfo(ErrorCodes.AuthExpired, true, "refresh-then-retry");
            if (lower.Contains("missing") || lower.Contains("no api key") || lower.Contains("api key"))
            {
                return new ErrorInfo(ErrorCodes.AuthMissing, false, "fail");
            }
            return new ErrorInfo(ErrorCodes.AuthInvalid, false, "fail");
        }

        if (status == 403 || lower.Contains("42501") || lower.Contains("row-level security"))
        {
            return new ErrorInfo(ErrorCodes.Forbidden, false, "fail");
        }

        if (lower.Contains("storage limit") || lower.Contains("quota"))
        {
            return new ErrorInfo(ErrorCodes.StorageQuota, false, "fail");
        }

        if (status == 413 || lower.Contains("maximum allowed size") || lower.Contains("payload too large"))
        {
            return new ErrorInfo(ErrorCodes.TooLarge, false, "fail");
        }

        if (status == 429)
        {
            return new ErrorInfo(ErrorCodes.RateLimited, true, "retry", RetryAfter: RetryAfterOf(headers));
        }

        if (status == 404) return new ErrorInfo(ErrorCodes.NotFound, false, "repair");
        if (status == 409) return new ErrorInfo(ErrorCodes.Conflict, false, "duplicate");

        if (lower.Contains("22000") || lower.Contains("illegal transition"))
        {
            return new ErrorInfo(ErrorCodes.State, false, "repair");
        }

        if (status >= 500)
        {
            return new ErrorInfo(ErrorCodes.Server, true, "retry", RetryAfter: RetryAfterOf(headers));
        }

        return new ErrorInfo(ErrorCodes.Unknown, false, "fail");
    }

    /// <summary>Turns a transport failure into the ERR_* style token the shared table expects.</summary>
    public static string? TransportCodeOf(Exception? exception) => exception switch
    {
        null => null,
        HttpRequestException http => http.HttpRequestError switch
        {
            HttpRequestError.NameResolutionError => "ENOTFOUND",
            HttpRequestError.ConnectionError => "ECONNREFUSED",
            HttpRequestError.SecureConnectionError => "ECONNRESET",
            _ => http.InnerException is { } inner ? TransportCodeOf(inner) : null,
        },
        SocketException socket => socket.SocketErrorCode switch
        {
            SocketError.HostNotFound => "ENOTFOUND",
            SocketError.TryAgain => "EAI_AGAIN",
            SocketError.TimedOut => "ETIMEDOUT",
            SocketError.ConnectionRefused => "ECONNREFUSED",
            SocketError.NetworkUnreachable => "ENETUNREACH",
            SocketError.HostUnreachable => "EHOSTUNREACH",
            SocketError.ConnectionReset => "ECONNRESET",
            _ => null,
        },
        TaskCanceledException or TimeoutException or OperationCanceledException => "ETIMEDOUT",
        IOException => "ECONNRESET",
        _ => exception.InnerException is { } inner ? TransportCodeOf(inner) : null,
    };

    public static TimeSpan? RetryAfterOf(IReadOnlyDictionary<string, string>? headers)
    {
        if (headers is null) return null;
        if (!headers.TryGetValue("retry-after", out var raw) || string.IsNullOrWhiteSpace(raw)) return null;

        if (double.TryParse(raw, out var seconds))
        {
            return TimeSpan.FromMilliseconds(Math.Max(0, Math.Round(seconds * 1000)));
        }
        if (DateTimeOffset.TryParse(raw, out var when))
        {
            var delta = when - DateTimeOffset.UtcNow;
            return delta > TimeSpan.Zero ? delta : TimeSpan.Zero;
        }
        return null;
    }

    /// <summary>Capped exponential backoff; a Retry-After always wins (§7).</summary>
    public static TimeSpan Backoff(int attempt, TimeSpan? retryAfter = null)
    {
        if (retryAfter is { } hint) return hint;
        var capped = Math.Min(300_000, 1_000 * Math.Pow(2, Math.Max(0, attempt - 1)));
        var jitter = 0.8 + (Random.Shared.NextDouble() * 0.4);
        return TimeSpan.FromMilliseconds(Math.Round(capped * jitter));
    }

    public static string Describe(Exception exception) => exception switch
    {
        StoreException store => store.Message,
        ProtocolException protocol => protocol.Message,
        _ => $"{exception.GetType().Name}: {exception.Message}",
    };
}
