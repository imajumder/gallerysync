using System.Text.Json;
using System.Text.Json.Serialization;

namespace GallerySync.Core;

/// <summary>
/// What the Windows pairing QR carries: where the project is and which account
/// to use. Never the password - the phone asks for it, so a photographed code
/// is not an account. The phone's PairingPayload.kt parses exactly this shape;
/// a change here is a change there (and a version bump).
/// </summary>
public sealed record PairingPayload(
    [property: JsonPropertyName("v")] int V,
    [property: JsonPropertyName("url")] string Url,
    [property: JsonPropertyName("key")] string Key,
    [property: JsonPropertyName("email")] string Email)
{
    public const int Version = 1;

    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    public static PairingPayload FromSettings(AppSettings settings) => new(
        Version,
        settings.ProjectUrl.Trim().TrimEnd('/'),
        settings.PublishableKey,
        settings.Email);

    public string ToJson() => JsonSerializer.Serialize(this, Json);

    /// <summary>Null when the text is not a QR this version understands or would refuse.</summary>
    public static PairingPayload? Parse(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;

        PairingPayload? payload;
        try
        {
            payload = JsonSerializer.Deserialize<PairingPayload>(text, Json);
        }
        catch (JsonException)
        {
            return null;
        }

        if (payload is null) return null;
        if (payload.V != Version) return null;
        if (!payload.Url.StartsWith("http://", StringComparison.OrdinalIgnoreCase)
            && !payload.Url.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) return null;
        if (string.IsNullOrWhiteSpace(payload.Key)) return null;
        if (payload.Key.StartsWith("sb_secret_", StringComparison.OrdinalIgnoreCase)) return null;
        if (string.IsNullOrWhiteSpace(payload.Email)) return null;

        return payload with { Url = payload.Url.TrimEnd('/') };
    }
}
