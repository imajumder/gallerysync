using System.Text.Json;

namespace GallerySync.Core;

/// <summary>
/// Asks GitHub for the latest release and compares it with the running build.
/// The API is public and needs no token; a failure is silent, because an update
/// hint is never worth interrupting a sync for.
/// </summary>
public sealed class UpdateChecker(HttpClient? http = null)
{
    public const string LatestReleaseApi = "https://api.github.com/repos/imajumder/gallerysync/releases/latest";
    public const string ReleasesPage = "https://github.com/imajumder/gallerysync/releases/latest";

    private readonly HttpClient _http = http ?? new HttpClient { Timeout = TimeSpan.FromSeconds(15) };

    /// <summary>The newer tag (e.g. "v0.1.6"), or null when up to date or offline.</summary>
    public async Task<string?> LatestVersionAsync(string currentVersion, CancellationToken cancellationToken = default)
    {
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, LatestReleaseApi);
            // GitHub rejects an API request without a User-Agent.
            request.Headers.TryAddWithoutValidation("User-Agent", "GallerySync");
            request.Headers.TryAddWithoutValidation("Accept", "application/vnd.github+json");

            using var response = await _http.SendAsync(request, cancellationToken).ConfigureAwait(false);
            if (!response.IsSuccessStatusCode) return null;

            using var document = JsonDocument.Parse(
                await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false));
            if (!document.RootElement.TryGetProperty("tag_name", out var tag) || tag.GetString() is not { } name)
            {
                return null;
            }

            return IsNewer(name, currentVersion) ? name : null;
        }
        catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or JsonException)
        {
            return null;
        }
    }

    /// <summary>
    /// A plain dotted-number comparison (a leading v is ignored): 0.1.10 is newer
    /// than 0.1.9, which a string comparison gets wrong.
    /// </summary>
    public static bool IsNewer(string candidate, string current)
    {
        var left = Numbers(candidate);
        var right = Numbers(current);
        var length = Math.Max(left.Count, right.Count);

        for (var index = 0; index < length; index++)
        {
            var a = index < left.Count ? left[index] : 0;
            var b = index < right.Count ? right[index] : 0;
            if (a != b) return a > b;
        }

        return false;
    }

    private static List<int> Numbers(string version) => version
        .Trim()
        .TrimStart('v', 'V')
        .Split('.', '-')
        .Select(part => int.TryParse(part, out var number) ? number : 0)
        .ToList();
}
