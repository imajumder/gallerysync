using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using GallerySync.Core;

namespace GallerySync.Core.Tests;

/// <summary>
/// One real photo through a real project: seed a row and its bytes over REST exactly as §5.1–§5.3
/// describe, then let <see cref="SyncEngine"/> consume it with the same code the app runs.
/// Opt-in, because it touches the network and someone's project: GALLERYSYNC_LIVE=1.
/// The .env at the repository root supplies the four values; nothing is printed from it.
/// </summary>
public sealed class LiveIntegrationTests
{
    [Fact]
    public async Task Syncs_one_real_photo_from_the_project()
    {
        if (Environment.GetEnvironmentVariable("GALLERYSYNC_LIVE") != "1") return;

        var env = ReadDotEnv();
        if (env is null) return;

        var baseUrl = env["SUPABASE_URL"].TrimEnd('/');
        var apiKey = env.GetValueOrDefault("SUPABASE_PUBLISHABLE_KEY")
                     ?? env.GetValueOrDefault("SUPABASE_ANON_KEY") ?? string.Empty;
        var email = env["SUPABASE_EMAIL"];
        var password = env["SUPABASE_PASSWORD"];

        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(60) };
        http.DefaultRequestHeaders.TryAddWithoutValidation("apikey", apiKey);

        // --- producer side (the phone does this for real in Phase 3) -----------------
        var token = await SignInAsync(http, baseUrl, email, password);
        http.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", token);

        var secret = $"live-{Guid.NewGuid():N}";
        var bytes = BuildJpegPayload(secret, 128 * 1024);
        var hash = Protocol.Sha256Hex(bytes);

        using var auth = new SupabaseClient(baseUrl, apiKey);
        await auth.SignInAsync(email, password);
        var ownerId = auth.UserId!;
        var objectKey = Protocol.ObjectKey(ownerId, hash, "image/jpeg");

        var capturedAt = DateTimeOffset.UtcNow.AddMinutes(-1);
        var rowId = await InsertRowAsync(http, baseUrl, hash, bytes.LongLength, objectKey, capturedAt);
        await UploadAsync(http, baseUrl, objectKey, bytes);
        await MarkUploadedAsync(http, baseUrl, rowId);

        // --- consumer side: the code the tray app runs -------------------------------
        var destination = Path.Combine(Path.GetTempPath(), "gallerysync-live", Guid.NewGuid().ToString("N"));
        try
        {
            using var store = new SupabaseClient(baseUrl, apiKey);
            await store.SignInAsync(email, password);

            var report = await new SyncEngine(store, destination, _ => { }).RunOnceAsync();

            var saved = Path.Combine(Protocol.DestinationFolder(destination, capturedAt), "gallerysync-live.jpg");
            Assert.True(File.Exists(saved), $"expected {saved}; report: {report.Summary}");
            Assert.Equal(hash, Protocol.Sha256HexOfFile(saved));
            Assert.Equal(capturedAt.UtcDateTime, File.GetLastWriteTimeUtc(saved), TimeSpan.FromSeconds(2));

            var row = await store.GetRowAsync(rowId);
            Assert.Equal("purged", row!.State);

            var (exists, _) = await store.HeadObjectAsync(objectKey);
            Assert.False(exists, "the object should be gone once the file was verified on disk");

            Assert.True(report.Purged >= 1);
            Assert.True(report.Ok, string.Join("; ", report.Problems));
        }
        finally
        {
            try
            {
                if (Directory.Exists(destination)) Directory.Delete(destination, recursive: true);
            }
            catch (IOException)
            {
                // Leaving a temp folder behind is not a test failure.
            }
        }
    }

    private static async Task<string> SignInAsync(HttpClient http, string baseUrl, string email, string password)
    {
        var payload = JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, string>
        {
            ["email"] = email,
            ["password"] = password,
        });

        using var content = new ByteArrayContent(payload);
        content.Headers.ContentType = new MediaTypeHeaderValue("application/json");

        using var response = await http.PostAsync($"{baseUrl}/auth/v1/token?grant_type=password", content);
        response.EnsureSuccessStatusCode();

        using var document = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        return document.RootElement.GetProperty("access_token").GetString()!;
    }

    private static async Task<string> InsertRowAsync(
        HttpClient http, string baseUrl, string hash, long size, string objectKey, DateTimeOffset capturedAt)
    {
        var row = new Dictionary<string, object?>
        {
            ["content_hash"] = hash,
            ["byte_size"] = size,
            ["mime_type"] = "image/jpeg",
            ["object_key"] = objectKey,
            ["original_filename"] = "gallerysync-live.jpg",
            ["captured_at"] = capturedAt.ToString("O"),
            ["device_id"] = "windows-live-test",
            ["state"] = "pending",
        };

        using var request = new HttpRequestMessage(HttpMethod.Post, $"{baseUrl}/rest/v1/photos");
        request.Headers.TryAddWithoutValidation("Prefer", "return=representation,resolution=ignore-duplicates");
        request.Content = new ByteArrayContent(JsonSerializer.SerializeToUtf8Bytes(row));
        request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");

        using var response = await http.SendAsync(request);
        var body = await response.Content.ReadAsStringAsync();
        Assert.True(response.IsSuccessStatusCode, $"insert: {(int)response.StatusCode} {body}");

        using var document = JsonDocument.Parse(body);
        var rows = document.RootElement;
        Assert.Equal(JsonValueKind.Array, rows.ValueKind);
        Assert.True(rows.GetArrayLength() > 0, "the row already existed (duplicate hash)");
        return rows[0].GetProperty("id").GetString()!;
    }

    private static async Task UploadAsync(HttpClient http, string baseUrl, string objectKey, byte[] bytes)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, $"{baseUrl}/storage/v1/object/photos/{objectKey}");
        request.Headers.TryAddWithoutValidation("x-upsert", "true");
        request.Content = new ByteArrayContent(bytes);
        request.Content.Headers.ContentType = new MediaTypeHeaderValue("image/jpeg");

        using var response = await http.SendAsync(request);
        Assert.True(response.IsSuccessStatusCode,
            $"upload: {(int)response.StatusCode} {await response.Content.ReadAsStringAsync()}");
    }

    private static async Task MarkUploadedAsync(HttpClient http, string baseUrl, string rowId)
    {
        using var request = new HttpRequestMessage(
            HttpMethod.Patch, $"{baseUrl}/rest/v1/photos?id=eq.{Uri.EscapeDataString(rowId)}&state=eq.pending");
        request.Headers.TryAddWithoutValidation("Prefer", "return=representation");
        request.Content = new ByteArrayContent(JsonSerializer.SerializeToUtf8Bytes(
            new Dictionary<string, string> { ["state"] = "uploaded" }));
        request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");

        using var response = await http.SendAsync(request);
        Assert.True(response.IsSuccessStatusCode,
            $"mark uploaded: {(int)response.StatusCode} {await response.Content.ReadAsStringAsync()}");
    }

    private static byte[] BuildJpegPayload(string seed, int size)
    {
        var bytes = new byte[size];
        var magic = new byte[] { 0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01 };
        magic.CopyTo(bytes, 0);

        var block = Encoding.UTF8.GetBytes(seed);
        var offset = magic.Length;
        while (offset < size)
        {
            block = System.Security.Cryptography.SHA256.HashData(block);
            var take = Math.Min(block.Length, size - offset);
            block.AsSpan(0, take).CopyTo(bytes.AsSpan(offset));
            offset += take;
        }
        return bytes;
    }

    /// <summary>The four values from the repository .env; never logged, never asserted on.</summary>
    private static Dictionary<string, string>? ReadDotEnv()
    {
        var directory = new DirectoryInfo(AppContext.BaseDirectory);
        while (directory is not null)
        {
            var candidate = Path.Combine(directory.FullName, ".env");
            if (File.Exists(candidate) && Directory.Exists(Path.Combine(directory.FullName, "shared", "testvectors")))
            {
                var values = new Dictionary<string, string>(StringComparer.Ordinal);
                foreach (var line in File.ReadAllLines(candidate))
                {
                    var trimmed = line.Trim();
                    if (trimmed.Length == 0 || trimmed.StartsWith('#')) continue;
                    var split = trimmed.IndexOf('=');
                    if (split <= 0) continue;
                    values[trimmed[..split].Trim()] = trimmed[(split + 1)..].Trim();
                }

                return values.ContainsKey("SUPABASE_URL")
                       && (values.ContainsKey("SUPABASE_PUBLISHABLE_KEY") || values.ContainsKey("SUPABASE_ANON_KEY"))
                       && values.ContainsKey("SUPABASE_EMAIL")
                       && values.ContainsKey("SUPABASE_PASSWORD")
                    ? values
                    : null;
            }

            directory = directory.Parent;
        }

        return null;
    }
}
