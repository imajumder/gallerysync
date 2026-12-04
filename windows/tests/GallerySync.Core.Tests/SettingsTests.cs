using GallerySync.Core;

namespace GallerySync.Core.Tests;

public sealed class SettingsTests
{
    [Fact]
    public void Poll_interval_defaults_to_five_minutes()
    {
        var settings = new AppSettings();
        Assert.Equal(300, settings.PollIntervalSeconds);
        Assert.Equal(TimeSpan.FromMinutes(5), settings.PollInterval);
    }

    [Theory]
    [InlineData(0, 60)]
    [InlineData(30, 60)]
    [InlineData(300, 300)]
    [InlineData(7200, 3600)]
    public void Poll_interval_is_clamped_to_the_allowed_range(int requested, int expectedSeconds)
    {
        var settings = new AppSettings { PollIntervalSeconds = requested };
        Assert.Equal(TimeSpan.FromSeconds(expectedSeconds), settings.PollInterval);
    }

    [Fact]
    public void Autostart_is_on_by_default_and_can_be_turned_off()
    {
        Assert.True(new AppSettings().Autostart);
        Assert.False(new AppSettings { Autostart = false }.Autostart);
    }

    [Fact]
    public void Settings_without_a_password_are_not_complete()
    {
        var settings = new AppSettings
        {
            ProjectUrl = "https://abcdefghijklmnopqrst.supabase.co",
            PublishableKey = "sb_publishable_x",
            Email = "a@b.co",
            DestinationRoot = @"C:\Pictures\GallerySync",
        };

        Assert.False(settings.IsComplete);
        Assert.True((settings with { ProtectedPassword = "Zml4dHVyZQ==" }).IsComplete);
    }
}
