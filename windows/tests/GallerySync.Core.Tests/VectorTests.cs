using System.Text;
using System.Text.Json;
using GallerySync.Core;

namespace GallerySync.Core.Tests;

/// <summary>
/// The C# implementation answers to the same shared/testvectors/*.json as the Node harness.
/// If the two ever disagree, one of these tests goes red instead of the field finding out.
/// </summary>
public sealed class VectorTests
{
    private static readonly string Root = FindRepositoryRoot();

    private static string FindRepositoryRoot()
    {
        var directory = new DirectoryInfo(AppContext.BaseDirectory);
        while (directory is not null)
        {
            if (Directory.Exists(Path.Combine(directory.FullName, "shared", "testvectors")))
            {
                return directory.FullName;
            }
            directory = directory.Parent;
        }

        throw new InvalidOperationException("shared/testvectors was not found above the test binaries");
    }

    private static JsonElement Load(string fileName)
    {
        var path = Path.Combine(Root, "shared", "testvectors", fileName);
        using var document = JsonDocument.Parse(File.ReadAllText(path));
        return document.RootElement.Clone().GetProperty("cases");
    }

    private static string Text(JsonElement element, string name) =>
        element.TryGetProperty(name, out var value) ? value.GetString() ?? string.Empty : string.Empty;

    [Fact]
    public void Hashing_vectors()
    {
        var cases = Load("hashing.json");
        Assert.NotEmpty(cases.EnumerateArray());

        foreach (var vector in cases.EnumerateArray())
        {
            var name = vector.GetProperty("name").GetString();
            var expected = vector.GetProperty("sha256").GetString();

            byte[] bytes;
            if (vector.TryGetProperty("utf8", out var utf8))
            {
                bytes = Encoding.UTF8.GetBytes(utf8.GetString() ?? string.Empty);
            }
            else if (vector.TryGetProperty("bytesHex", out var hex))
            {
                bytes = Convert.FromHexString(hex.GetString() ?? string.Empty);
            }
            else
            {
                var repeat = vector.GetProperty("bytesRepeat");
                bytes = Enumerable.Repeat((byte)repeat.GetProperty("byte").GetInt32(),
                    repeat.GetProperty("count").GetInt32()).ToArray();
            }

            Assert.True(expected == Protocol.Sha256Hex(bytes), $"{name}: expected {expected}");
        }
    }

    [Fact]
    public void Object_key_vectors()
    {
        var cases = Load("keys.json");

        foreach (var vector in cases.EnumerateArray())
        {
            var name = vector.GetProperty("name").GetString();
            var ownerId = Text(vector, "ownerId");
            var contentHash = Text(vector, "contentHash");
            var mimeType = Text(vector, "mimeType");

            if (vector.TryGetProperty("expectedError", out var error))
            {
                var exception = Assert.Throws<ProtocolException>(() => Protocol.ObjectKey(ownerId, contentHash, mimeType));
                Assert.True(exception.Code == error.GetString(), $"{name}: got {exception.Code}");
            }
            else
            {
                var expected = vector.GetProperty("objectKey").GetString();
                Assert.True(expected == Protocol.ObjectKey(ownerId, contentHash, mimeType), name);
            }
        }
    }

    [Fact]
    public void Transition_vectors()
    {
        var cases = Load("transitions.json");

        foreach (var vector in cases.EnumerateArray())
        {
            var from = Text(vector, "from");
            var to = Text(vector, "to");
            var actor = Text(vector, "actor");
            var allowed = vector.GetProperty("allowed").GetBoolean();
            var why = Text(vector, "why");

            Assert.True(allowed == Protocol.IsTransitionAllowed(from, to, actor), $"{from}->{to} by {actor}: {why}");
        }
    }

    [Fact]
    public void Filename_vectors()
    {
        var cases = Load("filenames.json");

        // The root object (not the cases array) carries the fallback hash.
        using var root = JsonDocument.Parse(File.ReadAllText(Path.Combine(Root, "shared", "testvectors", "filenames.json")));
        var hash = root.RootElement.GetProperty("contentHashForFallback").GetString()!;
        var maxChars = root.RootElement.GetProperty("maxChars").GetInt32();

        foreach (var vector in cases.EnumerateArray())
        {
            var name = vector.GetProperty("name").GetString();
            var input = vector.GetProperty("input");
            var mimeType = input.GetProperty("mimeType").GetString()!;

            string originalFilename;
            if (input.TryGetProperty("originalFilename", out var filename))
            {
                originalFilename = filename.GetString() ?? string.Empty;
            }
            else
            {
                var repeat = input.GetProperty("originalFilenameRepeat");
                originalFilename = new string(
                    char.Parse(repeat.GetProperty("char").GetString()!),
                    repeat.GetProperty("count").GetInt32()) + repeat.GetProperty("suffix").GetString();
            }

            string expected;
            if (vector.TryGetProperty("expected", out var scalar))
            {
                expected = scalar.GetString()!;
            }
            else
            {
                var repeat = vector.GetProperty("expectedRepeat");
                expected = new string(
                    char.Parse(repeat.GetProperty("char").GetString()!),
                    repeat.GetProperty("count").GetInt32()) + repeat.GetProperty("suffix").GetString();
            }

            var actual = Protocol.SanitizeFilename(originalFilename, hash, mimeType);
            Assert.True(expected == actual, $"{name}: expected '{expected}', got '{actual}'");
            Assert.True(actual.Length <= maxChars, $"{name}: {actual.Length} characters");
        }
    }

    [Fact]
    public void Error_vectors()
    {
        var cases = Load("errors.json");

        foreach (var vector in cases.EnumerateArray())
        {
            var name = vector.GetProperty("name").GetString();
            var input = vector.GetProperty("input");
            var expected = vector.GetProperty("expected");

            int? status = input.TryGetProperty("status", out var statusElement) ? statusElement.GetInt32() : null;
            var body = Text(input, "body");
            var transport = input.TryGetProperty("cause", out var cause) ? cause.GetString() : null;

            Dictionary<string, string>? headers = null;
            if (input.TryGetProperty("headers", out var headerElement))
            {
                headers = [];
                foreach (var header in headerElement.EnumerateObject())
                {
                    headers[header.Name] = header.Value.GetString() ?? string.Empty;
                }
            }

            var actual = ErrorClassifier.Classify(status, body, transport, headers);

            Assert.True(expected.GetProperty("code").GetString() == actual.Code, $"{name}: code {actual.Code}");
            Assert.True(expected.GetProperty("retryable").GetBoolean() == actual.Retryable, $"{name}: retryable");
            Assert.True(expected.GetProperty("action").GetString() == actual.Action, $"{name}: action {actual.Action}");
            Assert.True(expected.GetProperty("maybePaused").GetBoolean() == actual.MaybePaused, $"{name}: maybePaused");

            if (expected.TryGetProperty("retryAfterMs", out var retryAfter))
            {
                Assert.True(actual.RetryAfter is not null, $"{name}: expected a Retry-After");
                Assert.True(
                    Math.Abs(retryAfter.GetInt32() - actual.RetryAfter!.Value.TotalMilliseconds) < 1,
                    $"{name}: retry-after {actual.RetryAfter}");
            }
            else
            {
                Assert.True(actual.RetryAfter is null, $"{name}: unexpected Retry-After");
            }
        }
    }

    [Fact]
    public void Service_role_and_secret_keys_are_refused()
    {
        var secret = Assert.Throws<StoreException>(() => new SupabaseClient("https://x.supabase.co", "sb_secret_abc"));
        Assert.Equal(ErrorCodes.Config, secret.Code);

        // {"role":"service_role"} in a JWT payload.
        var payload = Convert.ToBase64String(Encoding.UTF8.GetBytes("{\"role\":\"service_role\"}"))
            .TrimEnd('=').Replace('+', '-').Replace('/', '_');
        var serviceRole = Assert.Throws<StoreException>(() => new SupabaseClient("https://x.supabase.co", $"a.{payload}.c"));
        Assert.Equal(ErrorCodes.Config, serviceRole.Code);
    }
}
