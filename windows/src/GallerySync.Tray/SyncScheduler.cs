using System.Windows.Threading;

namespace GallerySync.Tray;

/// <summary>
/// The heartbeat: one sync shortly after start, then every <see cref="TimeSpan"/> the settings ask
/// for. When the project is unreachable or paused the interval backs off (5 → 15 → 60 minutes)
/// instead of hammering a dead host, and a success resets it. One sync at a time, always.
/// </summary>
internal sealed class SyncScheduler : IDisposable
{
    private static readonly TimeSpan FirstRunDelay = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan SoonDelay = TimeSpan.FromSeconds(2);

    private readonly Func<Task<SyncOutcome>> _run;
    private readonly Func<TimeSpan> _baseInterval;
    private readonly Action<SyncOutcome> _report;
    private readonly Action<string> _log;
    private readonly Func<bool>? _shouldHold;
    private readonly DispatcherTimer _timer;

    private int _running;
    private int _failures;
    private bool _disposed;

    public SyncScheduler(
        Func<Task<SyncOutcome>> run,
        Func<TimeSpan> baseInterval,
        Action<SyncOutcome> report,
        Action<string> log,
        Dispatcher dispatcher,
        Func<bool>? shouldHold = null,
        TimeSpan? firstRunDelay = null)
    {
        _run = run;
        _baseInterval = baseInterval;
        _report = report;
        _log = log;
        _shouldHold = shouldHold;

        _timer = new DispatcherTimer(DispatcherPriority.Background, dispatcher)
        {
            Interval = firstRunDelay ?? FirstRunDelay,
        };
        _timer.Tick += OnTick;
    }

    public void Start() => _timer.Start();

    /// <summary>Run as soon as the machine is idle — used after resume from sleep.</summary>
    public void RunSoon()
    {
        if (_disposed) return;
        _timer.Stop();
        _timer.Interval = SoonDelay;
        _timer.Start();
    }

    private async void OnTick(object? sender, EventArgs e)
    {
        _timer.Stop();

        // Paused by the user, or on a metered link they asked to avoid. The UI
        // already says so; rescheduling silently avoids a log line every tick.
        if (_shouldHold?.Invoke() == true)
        {
            _timer.Interval = _baseInterval();
            _timer.Start();
            return;
        }

        if (Interlocked.Exchange(ref _running, 1) == 1)
        {
            // A slow photo holds the queue; the next tick picks up where this one left off.
            _timer.Interval = _baseInterval();
            _timer.Start();
            return;
        }

        try
        {
            var outcome = await _run().ConfigureAwait(true);
            _report(outcome);

            if (!outcome.Ran)
            {
                // Not configured yet: keep the normal interval, nothing to back off from.
                _failures = 0;
            }
            else
            {
                _failures = outcome.Retryable ? _failures + 1 : 0;
            }

            if (outcome.Retryable && _failures > 0)
            {
                _log($"next check in {Backoff().TotalMinutes:F0} minutes after {outcome.Status}");
            }
        }
        catch (Exception exception)
        {
            _failures++;
            _log("scheduled sync failed: " + exception.Message);
        }
        finally
        {
            Interlocked.Exchange(ref _running, 0);
            if (!_disposed)
            {
                _timer.Interval = _failures == 0 ? _baseInterval() : Backoff();
                _timer.Start();
            }
        }
    }

    private TimeSpan Backoff() => _failures switch
    {
        <= 1 => TimeSpan.FromMinutes(5),
        2 => TimeSpan.FromMinutes(15),
        _ => TimeSpan.FromMinutes(60),
    };

    public void Dispose()
    {
        _disposed = true;
        _timer.Stop();
        _timer.Tick -= OnTick;
    }
}
