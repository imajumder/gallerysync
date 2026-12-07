namespace GallerySync.Core.Tests;

public class PairingPayloadTests
{
    private static readonly PairingPayload Payload = new(
        PairingPayload.Version,
        "https://abcdefgh.supabase.co/",
        "sb_publishable_test",
        "user@example.com");

    [Fact]
    public void Round_trips_and_drops_the_trailing_slash()
    {
        var parsed = PairingPayload.Parse(Payload.ToJson())!;
        Assert.Equal("https://abcdefgh.supabase.co", parsed.Url);
        Assert.Equal(Payload.Key, parsed.Key);
        Assert.Equal(Payload.Email, parsed.Email);
    }

    [Fact]
    public void The_settings_form_carries_the_project_and_account_but_no_password()
    {
        var settings = new AppSettings
        {
            ProjectUrl = "https://abcdefgh.supabase.co/",
            PublishableKey = "sb_publishable_test",
            Email = "user@example.com",
            ProtectedPassword = "sealed-blob",
        };

        var payload = PairingPayload.FromSettings(settings);
        Assert.Equal("https://abcdefgh.supabase.co", payload.Url);
        Assert.DoesNotContain("sealed-blob", payload.ToJson());
    }

    [Theory]
    [InlineData(2, "https://abcdefgh.supabase.co", "sb_publishable_test", "user@example.com")]
    [InlineData(1, "abcdefgh.supabase.co", "sb_publishable_test", "user@example.com")]
    [InlineData(1, "https://abcdefgh.supabase.co", "sb_secret_x", "user@example.com")]
    [InlineData(1, "https://abcdefgh.supabase.co", "sb_publishable_test", "")]
    public void Refuses_what_the_phone_would_refuse(int v, string url, string key, string email)
    {
        var json = new PairingPayload(v, url, key, email).ToJson();
        Assert.Null(PairingPayload.Parse(json));
    }

    [Theory]
    [InlineData("")]
    [InlineData("not a qr")]
    [InlineData("{\"v\":")]
    public void Refuses_junk(string text) => Assert.Null(PairingPayload.Parse(text));
}
