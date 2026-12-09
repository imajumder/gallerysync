namespace GallerySync.Core.Tests;

public class UsageAndUpdateTests : IDisposable
{
    private readonly string _directory = Path.Combine(Path.GetTempPath(), "galleriesync-tests-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        if (Directory.Exists(_directory)) Directory.Delete(_directory, recursive: true);
    }

    [Fact]
    public void Usage_accumulates_within_a_month_and_resets_on_the_next()
    {
        var store = new UsageStore(_directory);
        var december = new DateTimeOffset(2026, 12, 8, 12, 0, 0, TimeSpan.Zero);

        Assert.Equal(0, store.Snapshot(december).Bytes);
        Assert.Equal(1_000, store.Add(1_000, december).Bytes);
        Assert.Equal(2_500, store.Add(1_500, december).Bytes);
        Assert.Equal("2026-12", store.Snapshot(december).Month);

        // January reads as zero even though the file says December.
        Assert.Equal(0, store.Snapshot(december.AddMonths(1)).Bytes);
        Assert.Equal(700, store.Add(700, december.AddMonths(1)).Bytes);
    }

    [Fact]
    public void A_corrupt_usage_file_reads_as_zero_instead_of_crashing()
    {
        Directory.CreateDirectory(_directory);
        File.WriteAllText(Path.Combine(_directory, "usage.json"), "{not json");

        Assert.Equal(0, new UsageStore(_directory).Snapshot().Bytes);
    }

    [Theory]
    [InlineData("v0.1.6", "0.1.5", true)]
    [InlineData("0.1.10", "0.1.9", true)] // string order would say otherwise
    [InlineData("v0.2.0", "0.1.9", true)]
    [InlineData("v0.1.5", "0.1.5", false)]
    [InlineData("v0.1.4", "0.1.5", false)]
    [InlineData("V1.0", "0.9.9", true)]
    public void Version_comparison_is_numeric(string candidate, string current, bool newer)
    {
        Assert.Equal(newer, UpdateChecker.IsNewer(candidate, current));
    }
}
