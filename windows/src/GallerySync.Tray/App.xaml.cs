using System.ComponentModel;
using System.Threading;
using System.Windows;
using Microsoft.Win32;

namespace GallerySync.Tray;

public partial class App : System.Windows.Application
{
    private const string MutexName = @"Local\GallerySync.Tray.SingleInstance";
    private const string ShowEventName = @"Local\GallerySync.Tray.ShowWindow";

    private Mutex? _instanceMutex;
    private bool _ownsInstance;
    private EventWaitHandle? _showEvent;
    private Thread? _showThread;
    private PowerModeChangedEventHandler? _powerHandler;
    private volatile bool _exiting;

    private TrayController? _tray;
    private MainWindow? _window;
    private SyncScheduler? _scheduler;
    private RealtimeWatcher? _realtime;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        // One tray icon per session: the second launch just raises the first one's window.
        // WaitOne(0), not the create-with-owned flag: if the previous copy died without releasing
        // the mutex, a create-based check would refuse to start forever.
        _instanceMutex = new Mutex(initiallyOwned: false, MutexName, out _);
        if (!TryAcquire(_instanceMutex))
        {
            SignalRunningInstance();
            Shutdown();
            return;
        }
        _ownsInstance = true;

        StartActivationListener();

        _tray = new TrayController(this);
        _window = new MainWindow();
        _window.Closing += OnWindowClosing;

        // Pause lives in the window (it owns the setting) and is mirrored in the
        // tray menu; the scheduler asks the window whether it may run.
        _window.PauseChanged += paused => _tray?.SetPaused(paused);
        _window.Notify = text => _tray?.Notify("GallerySync", text);
        _tray.SetPaused(_window.Paused);

        _window.Show();

        _scheduler = new SyncScheduler(
            run: () => _window.SyncNowAsync(),
            baseInterval: () => _window.PollInterval,
            report: OnSyncOutcome,
            log: _window.LogLine,
            dispatcher: Dispatcher,
            shouldHold: () => _window.IsHeld,
            // Started by the Run key: give sign-in a moment to settle.
            firstRunDelay: e.Args.Contains("--autostart")
                ? TimeSpan.FromSeconds(30)
                : TimeSpan.FromSeconds(5));
        _scheduler.Start();

        _powerHandler = (_, args) =>
        {
            if (args.Mode == PowerModes.Resume) _scheduler?.RunSoon();
        };
        SystemEvents.PowerModeChanged += _powerHandler;

        // Instant delivery when it works; the five-minute poll covers it when not.
        if (new GallerySync.Core.SettingsStore().Load() is not null)
        {
            _realtime = new RealtimeWatcher(
                RealtimeUrl(),
                SignInForRealtimeAsync,
                onChange: () => _scheduler?.RunSoon(),
                log: _window.LogLine);
            _realtime.Start();
        }
    }

    /// <summary>wss://&lt;ref&gt;.supabase.co/realtime/v1/websocket, from the saved project URL.</summary>
    private static Uri RealtimeUrl()
    {
        var settings = new GallerySync.Core.SettingsStore().Load()
            ?? throw new InvalidOperationException("not configured");

        var host = settings.ProjectUrl.Trim().TrimEnd('/')
            .Replace("https://", "wss://", StringComparison.OrdinalIgnoreCase)
            .Replace("http://", "ws://", StringComparison.OrdinalIgnoreCase);

        return new Uri(
            $"{host}/realtime/v1/websocket?apikey={Uri.EscapeDataString(settings.PublishableKey)}&vsn=1.0.0");
    }

    /// <summary>A fresh JWT for the channel; the password is unsealed only for this sign-in.</summary>
    private static async Task<string?> SignInForRealtimeAsync()
    {
        var settings = new GallerySync.Core.SettingsStore().Load();
        if (settings is null) return null;

        using var client = new GallerySync.Core.SupabaseClient(settings.ProjectUrl, settings.PublishableKey);
        await client.SignInAsync(
            settings.Email,
            GallerySync.Core.SettingsStore.UnprotectPassword(settings.ProtectedPassword));
        return client.AccessToken;
    }

    private static bool TryAcquire(Mutex mutex)
    {
        try
        {
            return mutex.WaitOne(0);
        }
        catch (AbandonedMutexException)
        {
            // The previous copy crashed; the handle now belongs to this process.
            return true;
        }
    }

    private static void SignalRunningInstance()
    {
        try
        {
            using var handle = EventWaitHandle.OpenExisting(ShowEventName);
            handle.Set();
        }
        catch (WaitHandleCannotBeOpenedException)
        {
            // The other copy is shutting down; nothing to raise.
        }
    }

    private void StartActivationListener()
    {
        _showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        _showThread = new Thread(() =>
        {
            while (!_exiting)
            {
                if (!_showEvent.WaitOne() || _exiting) break;

                try
                {
                    Dispatcher.BeginInvoke(new Action(ShowWindow));
                }
                catch (Exception exception) when (exception is InvalidOperationException or TaskCanceledException)
                {
                    // The dispatcher is shutting down: nobody is left to show the window to.
                    break;
                }
            }
        })
        {
            IsBackground = true,
            Name = "GallerySync activation",
        };
        _showThread.Start();
    }

    private void OnSyncOutcome(SyncOutcome outcome)
    {
        _tray?.SetStatus(string.IsNullOrEmpty(outcome.Status) ? "GallerySync" : $"GallerySync — {outcome.Status}");
    }

    private void OnWindowClosing(object? sender, CancelEventArgs e)
    {
        // Closing the window leaves the app running in the tray, as a sync daemon should.
        if (_tray?.Exiting != true)
        {
            e.Cancel = true;
            _window?.Hide();
        }
    }

    public void ShowWindow()
    {
        if (_window is null) return;
        _window.Show();
        if (_window.WindowState == WindowState.Minimized) _window.WindowState = WindowState.Normal;
        _window.Activate();
    }

    public void SyncNow()
    {
        if (_window is null) return;
        _ = RunSyncAsync();
    }

    /// <summary>From the tray menu; the window is the source of truth.</summary>
    public void SetPaused(bool paused) => _window?.SetPaused(paused);

    private async Task RunSyncAsync()
    {
        if (_window is null) return;
        OnSyncOutcome(await _window.SyncNowAsync().ConfigureAwait(true));
    }

    public void ExitApplication()
    {
        if (_tray is not null) _tray.Exiting = true;
        _window?.Close();
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _exiting = true;
        if (_powerHandler is not null) SystemEvents.PowerModeChanged -= _powerHandler;

        _scheduler?.Dispose();
        _realtime?.Dispose();
        _showEvent?.Set();
        _tray?.Dispose();

        // Only the process that won the mutex owns it; releasing it from the second launch would
        // throw and take the exit path down with it.
        if (_ownsInstance) _instanceMutex?.ReleaseMutex();
        _instanceMutex?.Dispose();
        _showEvent?.Dispose();

        base.OnExit(e);
    }
}
