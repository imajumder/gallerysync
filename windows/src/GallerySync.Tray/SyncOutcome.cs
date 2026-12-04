namespace GallerySync.Tray;

/// <summary>
/// One sync attempt, reduced to what the tray and the scheduler need: did it run, was it fine,
/// what to show, and whether waiting and trying again is the right response.
/// </summary>
internal readonly record struct SyncOutcome(bool Ran, bool Ok, string Status, bool Retryable, bool Paused)
{
    public static SyncOutcome Skipped(string status) => new(false, false, status, false, false);
}
