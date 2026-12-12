using System.Net;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace GallerySync.Core;

/// <summary>
/// What the status page shows: how many rows are in each state and how much
/// the bucket holds. `Waiting` is the laptop's own backlog (uploaded or
/// verified but not yet purged); `Purged` is everything already delivered.
/// </summary>
public sealed record QueueSnapshot(int Pending, int Uploaded, int Downloaded, int Purged, long BufferBytes)
{
    public const long Capacity = 1024L * 1024 * 1024;

    public int Waiting => Uploaded + Downloaded;
    public double BufferFraction => Math.Clamp(BufferBytes / (double)Capacity, 0, 1);
}

/// <summary>
/// Supabase over plain HTTPS/REST: PostgREST for rows, Storage for objects (docs/PROTOCOL.md §5).
/// No SDK, because the phone does the same thing by hand and this is the reference consumer.
/// </summary>
public sealed class SupabaseClient : ICloudStore, IDisposable
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    private readonly HttpClient _http;
    private readonly string _baseUrl;
    private readonly string _apiKey;
    private Session? _session;

    public SupabaseClient(string projectUrl, string publishableKey, HttpMessageHandler? handler = null)
    {
        if (!Uri.TryCreate(projectUrl ?? string.Empty, UriKind.Absolute, out var uri)
            || (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            throw new StoreException(ErrorCodes.Config, "the project URL must be an http(s) URL");
        }
        _baseUrl = projectUrl!.TrimEnd('/');

        var key = (publishableKey ?? string.Empty).Trim();
        if (key.Length == 0)
        {
            throw new StoreException(ErrorCodes.Config, "the publishable key is required");
        }

        // Requirement 2: only the publishable key may ever be in a client.
        if (key.StartsWith("sb_secret_", StringComparison.OrdinalIgnoreCase))
        {
            throw new StoreException(ErrorCodes.Config,
                "that is an sb_secret_ key; clients use the publishable key (sb_publishable_…)");
        }
        if (JwtRole(key) == "service_role")
        {
            throw new StoreException(ErrorCodes.Config,
                "that is a service_role key; refusing to run with a key that bypasses RLS");
        }

        _apiKey = key;
        _http = handler is null
            ? new HttpClient { Timeout = TimeSpan.FromSeconds(120) }
            : new HttpClient(handler, disposeHandler: false) { Timeout = TimeSpan.FromSeconds(120) };
    }

    public string? UserId => _session?.UserId;

    /// <summary>The signed-in JWT, for the Realtime channel's access_token.</summary>
    public string? AccessToken => _session?.AccessToken;

    // ------------------------------------------------------------------ session

    public async Task SignInAsync(string email, string password, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(email) || string.IsNullOrEmpty(password))
        {
            throw new StoreException(ErrorCodes.Config, "the email and password are required to sign in");
        }

        var payload = JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, string>
        {
            ["email"] = email,
            ["password"] = password,
        });

        using var response = await SendAsync(
            () => TokenRequest("password", payload), auth: false, cancellationToken, retryOn401: false)
            .ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        _session = ParseSession(body);
    }

    private async Task RefreshAsync(CancellationToken cancellationToken)
    {
        if (_session?.RefreshToken is null)
        {
            _session = null;
            throw new StoreException(new ErrorInfo(ErrorCodes.AuthInvalid, false, "fail"), "the session cannot be refreshed");
        }

        var payload = JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, string>
        {
            ["refresh_token"] = _session.RefreshToken,
        });

        using var response = await SendAsync(
            () => TokenRequest("refresh_token", payload), auth: false, cancellationToken, retryOn401: false)
            .ConfigureAwait(false);
        if (!response.IsSuccessStatusCode)
        {
            var expired = _session.RefreshToken;
            _session = null;
            using var failure = response;
            var body = await failure.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
            var info = ErrorClassifier.Classify((int)failure.StatusCode, body);
            throw new StoreException(info, body[..Math.Min(body.Length, 300)], (int)failure.StatusCode);
        }

        var text = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        _session = ParseSession(text, _session.RefreshToken);
    }

    private Session ParseSession(string json, string? fallbackRefreshToken = null)
    {
        using var document = JsonDocument.Parse(json);
        var root = document.RootElement;

        if (!root.TryGetProperty("access_token", out var access) || access.GetString() is not { Length: > 0 } token)
        {
            throw new StoreException(new ErrorInfo(ErrorCodes.AuthInvalid, false, "fail"), "the token response had no access token");
        }

        var refresh = root.TryGetProperty("refresh_token", out var r) && r.ValueKind == JsonValueKind.String
            ? r.GetString()
            : fallbackRefreshToken;

        var userId = root.TryGetProperty("user", out var user) && user.TryGetProperty("id", out var id)
            ? id.GetString()
            : null;

        if (string.IsNullOrEmpty(userId))
        {
            throw new StoreException(new ErrorInfo(ErrorCodes.AuthInvalid, false, "fail"), "the token response had no user id");
        }

        return new Session(token, refresh, userId);
    }

    // -------------------------------------------------------------------- rows

    public async Task<IReadOnlyList<PhotoRow>> ListByStateAsync(
        string state, int limit = 20, CancellationToken cancellationToken = default)
    {
        var path = $"/rest/v1/photos?state=eq.{Uri.EscapeDataString(state)}"
                   + $"&select={PhotoColumns.List}&order=created_at.asc&limit={Math.Clamp(limit, 1, 100)}";

        using var response = await SendAsync(() => RestRequest(HttpMethod.Get, path), auth: true, cancellationToken)
            .ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        return JsonSerializer.Deserialize<List<PhotoRow>>(body, Json) ?? [];
    }

    public async Task<PhotoRow?> GetRowAsync(string id, CancellationToken cancellationToken = default)
    {
        var path = $"/rest/v1/photos?id=eq.{Uri.EscapeDataString(id)}&select={PhotoColumns.List}&limit=1";
        using var response = await SendAsync(() => RestRequest(HttpMethod.Get, path), auth: true, cancellationToken)
            .ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var rows = JsonSerializer.Deserialize<List<PhotoRow>>(
            await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false), Json);
        return rows is { Count: > 0 } ? rows[0] : null;
    }

    /// <summary>
    /// Compare-and-set: the filter is the concurrency control, so two clients racing on the same
    /// row both succeed-and-noop rather than clobbering (§5.3, §5.7).
    /// </summary>
    public async Task<PhotoRow?> MarkStateAsync(
        string id,
        string from,
        string to,
        string? purgedReason = null,
        CancellationToken cancellationToken = default)
    {
        Protocol.AssertTransition(from, to, "consumer");

        var patch = new Dictionary<string, string> { ["state"] = to };
        if (purgedReason is not null) patch["purged_reason"] = purgedReason;

        var body = JsonSerializer.SerializeToUtf8Bytes(patch);
        var path = $"/rest/v1/photos?id=eq.{Uri.EscapeDataString(id)}&state=eq.{Uri.EscapeDataString(from)}";

        using var response = await SendAsync(() => RestRequest(HttpMethod.Patch, path, body), auth: true, cancellationToken)
            .ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var rows = JsonSerializer.Deserialize<List<PhotoRow>>(
            await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false), Json);
        return rows is { Count: > 0 } ? rows[0] : null;
    }

    public async Task KeepAliveAsync(CancellationToken cancellationToken = default)
    {
        using var response = await SendAsync(
            () => RestRequest(HttpMethod.Get, "/rest/v1/photos?select=id&limit=1"), auth: true, cancellationToken)
            .ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// Counts per state plus the bytes still held in the bucket. Requires a
    /// signed-in session (RLS scopes every count to the user).
    /// </summary>
    public async Task<QueueSnapshot> SnapshotAsync(CancellationToken cancellationToken = default)
    {
        var pending = await CountAsync("pending", cancellationToken).ConfigureAwait(false);
        var uploaded = await CountAsync("uploaded", cancellationToken).ConfigureAwait(false);
        var downloaded = await CountAsync("downloaded", cancellationToken).ConfigureAwait(false);
        var purged = await CountAsync("purged", cancellationToken).ConfigureAwait(false);
        var buffer = await BufferBytesAsync(cancellationToken).ConfigureAwait(false);

        return new QueueSnapshot(pending, uploaded, downloaded, purged, buffer);
    }

    /// <summary>
    /// The tombstone hashes, newest first (capped): the server's record of what
    /// this account has ever delivered, which is what a local integrity check
    /// compares against.
    /// </summary>
    public async Task<IReadOnlyList<string>> ListPurgedHashesAsync(
        int limit = 1000, CancellationToken cancellationToken = default)
    {
        using var response = await SendAsync(
            () => RestRequest(
                HttpMethod.Get,
                $"/rest/v1/photos?state=eq.purged&select=content_hash&order=purged_at.desc&limit={Math.Clamp(limit, 1, 1000)}"),
            auth: true,
            cancellationToken).ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        using var document = JsonDocument.Parse(body);
        return document.RootElement.EnumerateArray()
            .Select(row => row.TryGetProperty("content_hash", out var hash) ? hash.GetString() : null)
            .Where(hash => !string.IsNullOrEmpty(hash))
            .Select(hash => hash!)
            .ToList();
    }

    /// <summary>
    /// PostgREST answers `Prefer: count=exact` with a `Content-Range: 0-0/N`
    /// header; HEAD keeps the response body empty.
    /// </summary>
    private async Task<int> CountAsync(string state, CancellationToken cancellationToken)
    {
        using var response = await SendAsync(
            () =>
            {
                var request = RestRequest(HttpMethod.Head, $"/rest/v1/photos?state=eq.{Uri.EscapeDataString(state)}&select=id");
                request.Headers.TryAddWithoutValidation("Prefer", "count=exact");
                return request;
            },
            auth: true,
            cancellationToken).ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var range = response.Content.Headers.TryGetValues("Content-Range", out var values)
            ? values.FirstOrDefault()
            : null;
        var total = range?.Split('/').LastOrDefault();
        return int.TryParse(total, out var count) ? count : 0;
    }

    /// <summary>The bytes held by rows that still have an object (Sum of size over non-purged).</summary>
    private async Task<long> BufferBytesAsync(CancellationToken cancellationToken)
    {
        using var response = await SendAsync(
            () => RestRequest(HttpMethod.Get, "/rest/v1/photos?select=byte_size&state=neq.purged&limit=1000"),
            auth: true,
            cancellationToken).ConfigureAwait(false);
        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        using var document = JsonDocument.Parse(body);
        return document.RootElement.EnumerateArray()
            .Sum(row => row.TryGetProperty("byte_size", out var size) ? size.GetInt64() : 0);
    }

    // ----------------------------------------------------------------- objects

    public async Task<DownloadStream> DownloadAsync(
        string objectKey,
        long offset = 0,
        CancellationToken cancellationToken = default)
    {
        var response = await SendAsync(
            () =>
            {
                var request = StorageRequest(HttpMethod.Get, objectKey);
                if (offset > 0) request.Headers.Range = new RangeHeaderValue(offset, null);
                return request;
            },
            auth: true,
            cancellationToken).ConfigureAwait(false);

        if (!response.IsSuccessStatusCode)
        {
            using (response)
            {
                await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);
            }
        }

        // 206 = the range was honoured; 200 = it was ignored and the body starts
        // at zero, which the caller must know before appending.
        var startOffset = offset > 0 && response.StatusCode == HttpStatusCode.OK ? 0 : offset;

        var stream = await response.Content.ReadAsStreamAsync(cancellationToken).ConfigureAwait(false);
        return new DownloadStream(new ResponseStream(stream, response), startOffset);
    }

    public async Task<(bool Exists, long Size)> HeadObjectAsync(string objectKey, CancellationToken cancellationToken = default)
    {
        using var response = await SendAsync(() => StorageRequest(HttpMethod.Head, objectKey), auth: true, cancellationToken)
            .ConfigureAwait(false);

        if (response.StatusCode == HttpStatusCode.OK)
        {
            return (true, response.Content.Headers.ContentLength ?? 0);
        }
        if (response.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.BadRequest)
        {
            return (false, 0);
        }

        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);
        return (false, 0);
    }

    public async Task DeleteObjectAsync(string objectKey, CancellationToken cancellationToken = default)
    {
        using var response = await SendAsync(() => StorageRequest(HttpMethod.Delete, objectKey), auth: true, cancellationToken)
            .ConfigureAwait(false);

        // Supabase answers 400/404 for an object that is already gone: that is success here.
        if (response.StatusCode is HttpStatusCode.OK or HttpStatusCode.NoContent
            or HttpStatusCode.BadRequest or HttpStatusCode.NotFound)
        {
            return;
        }

        await EnsureSuccessAsync(response, cancellationToken).ConfigureAwait(false);
    }

    // ----------------------------------------------------------------- plumbing

    private HttpRequestMessage TokenRequest(string grantType, byte[] payload)
    {
        var request = new HttpRequestMessage(HttpMethod.Post, $"{_baseUrl}/auth/v1/token?grant_type={grantType}");
        request.Headers.TryAddWithoutValidation("apikey", _apiKey);
        request.Content = new ByteArrayContent(payload);
        request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");
        return request;
    }

    private HttpRequestMessage RestRequest(HttpMethod method, string path, byte[]? body = null)
    {
        var request = new HttpRequestMessage(method, _baseUrl + path);
        request.Headers.TryAddWithoutValidation("apikey", _apiKey);
        request.Headers.TryAddWithoutValidation("Prefer", "return=representation");
        if (body is not null)
        {
            request.Content = new ByteArrayContent(body);
            request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");
        }
        return request;
    }

    private HttpRequestMessage StorageRequest(HttpMethod method, string objectKey)
    {
        var request = new HttpRequestMessage(method, $"{_baseUrl}/storage/v1/object/photos/{objectKey}");
        request.Headers.TryAddWithoutValidation("apikey", _apiKey);
        return request;
    }

    private async Task<HttpResponseMessage> SendAsync(
        Func<HttpRequestMessage> factory, bool auth, CancellationToken cancellationToken, bool retryOn401 = true)
    {
        var request = factory();
        if (auth && _session is not null)
        {
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", _session.AccessToken);
        }

        HttpResponseMessage response;
        try
        {
            response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            throw new StoreException(ErrorClassifier.Classify(transportCode: "ETIMEDOUT"), "the request timed out");
        }
        catch (Exception exception) when (exception is HttpRequestException or IOException)
        {
            throw new StoreException(
                ErrorClassifier.Classify(transportCode: ErrorClassifier.TransportCodeOf(exception)),
                exception.Message);
        }

        // A single 401 is retried after a refresh; a second one is a real sign-in problem (§4).
        if (response.StatusCode == HttpStatusCode.Unauthorized && retryOn401 && _session?.RefreshToken is not null)
        {
            response.Dispose();
            await RefreshAsync(cancellationToken).ConfigureAwait(false);
            return await SendAsync(factory, auth, cancellationToken, retryOn401: false).ConfigureAwait(false);
        }

        return response;
    }

    private static async Task EnsureSuccessAsync(HttpResponseMessage response, CancellationToken cancellationToken)
    {
        if (response.IsSuccessStatusCode) return;

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var header in response.Headers.Concat(response.Content.Headers))
        {
            headers[header.Key] = string.Join(",", header.Value);
        }

        var info = ErrorClassifier.Classify((int)response.StatusCode, body, headers: headers);
        throw new StoreException(info, body[..Math.Min(body.Length, 500)], (int)response.StatusCode);
    }

    private static string? JwtRole(string key)
    {
        var parts = key.Split('.');
        if (parts.Length != 3) return null;

        try
        {
            var padded = parts[1].Replace('-', '+').Replace('_', '/');
            padded = padded.PadRight(padded.Length + ((4 - (padded.Length % 4)) % 4), '=');
            using var document = JsonDocument.Parse(Convert.FromBase64String(padded));
            return document.RootElement.TryGetProperty("role", out var role) && role.ValueKind == JsonValueKind.String
                ? role.GetString()
                : null;
        }
        catch (FormatException)
        {
            return null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public void Dispose() => _http.Dispose();

    private sealed record Session(string AccessToken, string? RefreshToken, string UserId);

    /// <summary>Keeps the owning response alive until the caller has finished reading the body.</summary>
    private sealed class ResponseStream(Stream inner, HttpResponseMessage owner) : Stream
    {
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => inner.Length;
        public override long Position
        {
            get => inner.Position;
            set => throw new NotSupportedException();
        }

        public override int Read(byte[] buffer, int offset, int count) => inner.Read(buffer, offset, count);
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default) =>
            inner.ReadAsync(buffer, cancellationToken);
        public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken) =>
            inner.ReadAsync(buffer, offset, count, cancellationToken);

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                inner.Dispose();
                owner.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
