using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using GallerySync.Core;

namespace GallerySync.Tray;

public partial class MainWindow : System.Windows.Window
{
    private static readonly (string Label, int Seconds)[] Intervals =
    [
        ("every minute", 60),
        ("every 5 minutes", 300),
        ("every 15 minutes", 900),
        ("every hour", 3600),
    ];

    private readonly SettingsStore _settingsStore = new();
    private AppSettings? _settings;
    private CancellationTokenSource? _running;

    public MainWindow()
    {
        InitializeComponent();

        PollBox.ItemsSource = Intervals.Select(interval => interval.Label).ToArray();
        PollBox.SelectedIndex = 1;

        _settings = _settingsStore.Load();
        if (_settings is not null)
        {
            Fill(_settings);
            // The saved preference wins over whatever the registry says today.
            Autostart.SetEnabled(_settings.Autostart);
        }
        else
        {
            AutostartBox.IsChecked = Autostart.IsEnabled();
        }

        if (string.IsNullOrWhiteSpace(DestinationBox.Text))
        {
            DestinationBox.Text = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "GallerySync");
        }

        Log($"Settings file: {_settingsStore.FilePath}");
        Log("Checking for photos on a timer; the tray menu can start one at any time.");
        Log($"Autostart: {(Autostart.IsEnabled() ? "on" : "off")} — {Autostart.ExecutablePath}");
    }

    /// <summary>Current interval for the scheduler: whatever the box shows, saved or not.</summary>
    public TimeSpan PollInterval =>
        TimeSpan.FromSeconds(Intervals[Math.Clamp(PollBox.SelectedIndex, 0, Intervals.Length - 1)].Seconds);

    public void LogLine(string message) => Log(message);

    private void Fill(AppSettings settings)
    {
        UrlBox.Text = settings.ProjectUrl;
        KeyBox.Text = settings.PublishableKey;
        EmailBox.Text = settings.Email;
        DestinationBox.Text = settings.DestinationRoot;

        var index = Array.FindIndex(Intervals, interval => interval.Seconds == settings.PollIntervalSeconds);
        PollBox.SelectedIndex = index >= 0 ? index : 1;
        AutostartBox.IsChecked = settings.Autostart;

        try
        {
            PasswordBox.Password = SettingsStore.UnprotectPassword(settings.ProtectedPassword);
        }
        catch (Exception exception)
        {
            // A blob from another Windows profile cannot be read here: ask again, do not crash.
            Log("The stored password could not be read on this account: " + exception.Message);
        }
    }

    private bool TryRead(out AppSettings settings)
    {
        var password = PasswordBox.Password;
        var interval = Intervals[Math.Clamp(PollBox.SelectedIndex, 0, Intervals.Length - 1)].Seconds;

        settings = new AppSettings
        {
            ProjectUrl = UrlBox.Text.Trim(),
            PublishableKey = KeyBox.Text.Trim(),
            Email = EmailBox.Text.Trim(),
            DestinationRoot = DestinationBox.Text.Trim(),
            ProtectedPassword = password.Length > 0 ? SettingsStore.ProtectPassword(password) : string.Empty,
            PollIntervalSeconds = interval,
            Autostart = AutostartBox.IsChecked == true,
        };

        if (string.IsNullOrWhiteSpace(settings.ProjectUrl)
            || string.IsNullOrWhiteSpace(settings.PublishableKey)
            || string.IsNullOrWhiteSpace(settings.Email)
            || string.IsNullOrWhiteSpace(settings.DestinationRoot)
            || string.IsNullOrEmpty(settings.ProtectedPassword))
        {
            Log("Fill in the URL, publishable key, email, password and destination first.");
            return false;
        }

        return true;
    }

    private void Browse_Click(object sender, RoutedEventArgs e)
    {
        using var dialog = new System.Windows.Forms.FolderBrowserDialog
        {
            Description = "Where should synced photos go?",
            UseDescriptionForTitle = true,
            SelectedPath = DestinationBox.Text,
        };

        if (dialog.ShowDialog() == System.Windows.Forms.DialogResult.OK)
        {
            DestinationBox.Text = dialog.SelectedPath;
        }
    }

    private async void Save_Click(object sender, RoutedEventArgs e)
    {
        if (!TryRead(out var candidate)) return;

        SaveButton.IsEnabled = false;
        try
        {
            using var client = new SupabaseClient(candidate.ProjectUrl, candidate.PublishableKey);
            await client.SignInAsync(candidate.Email, PasswordBox.Password);

            _settingsStore.Save(candidate);
            _settings = candidate;
            Autostart.SetEnabled(candidate.Autostart);

            Log($"Signed in as {candidate.Email}; owner {client.UserId}");
            Log($"Saved to {_settingsStore.FilePath} (password sealed with DPAPI)");
            Log($"Autostart: {(candidate.Autostart ? "on" : "off")}, checking {candidate.PollInterval.TotalMinutes:F0} minute(s)");
        }
        catch (Exception exception)
        {
            Log("Could not sign in — " + ErrorClassifier.Describe(exception));
        }
        finally
        {
            SaveButton.IsEnabled = true;
        }
    }

    private void Sync_Click(object sender, RoutedEventArgs e) => _ = SyncNowAsync();

    private void Pairing_Click(object sender, RoutedEventArgs e)
    {
        if (!TryRead(out var candidate)) return;
        new PairingWindow(candidate) { Owner = this }.ShowDialog();
    }

    internal async Task<SyncOutcome> SyncNowAsync()
    {
        if (_running is not null) return SyncOutcome.Skipped("syncing");
        if (!TryRead(out var candidate)) return SyncOutcome.Skipped("not configured");

        _running = new CancellationTokenSource();
        SyncButton.IsEnabled = false;

        try
        {
            using var client = new SupabaseClient(candidate.ProjectUrl, candidate.PublishableKey);
            await client.SignInAsync(candidate.Email, PasswordBox.Password, _running.Token);

            var engine = new SyncEngine(client, candidate.DestinationRoot, Log);
            var report = await engine.RunOnceAsync(_running.Token);

            Log($"Finished — {report.Summary}");
            foreach (var problem in report.Problems)
            {
                Log("Problem: " + problem);
            }

            // The password was proven to work, so remember it for the tray and the next start.
            _settingsStore.Save(candidate);
            _settings = candidate;
            Autostart.SetEnabled(candidate.Autostart);

            return new SyncOutcome(true, report.Ok, $"synced {DateTime.Now:HH:mm}", !report.Ok, false);
        }
        catch (StoreException exception) when (exception.Code == ErrorCodes.ProjectPaused)
        {
            Log("The project looks paused — Dashboard → Settings → Resume project, then it will retry.");
            return new SyncOutcome(true, false, "project paused", true, true);
        }
        catch (StoreException exception) when (exception.Code == ErrorCodes.Unreachable)
        {
            Log("Cannot reach the project — offline, or the project is down. Will retry.");
            return new SyncOutcome(true, false, "offline", true, false);
        }
        catch (StoreException exception) when (exception.Code is ErrorCodes.AuthInvalid or ErrorCodes.AuthExpired)
        {
            Log("Sign-in failed — open GallerySync and check the email and password.");
            return new SyncOutcome(true, false, "sign in needed", false, false);
        }
        catch (Exception exception)
        {
            Log("Sync failed — " + ErrorClassifier.Describe(exception));
            return new SyncOutcome(true, false, "error", true, false);
        }
        finally
        {
            _running.Dispose();
            _running = null;
            SyncButton.IsEnabled = true;
        }
    }

    private void Log(string message)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.Invoke(() => Log(message));
            return;
        }

        LogBox.AppendText($"{DateTime.Now:HH:mm:ss}  {message}{Environment.NewLine}");
        LogBox.ScrollToEnd();
    }
}
