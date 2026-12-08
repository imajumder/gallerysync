using System.IO;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using GallerySync.Core;

namespace GallerySync.Tray;

public partial class MainWindow : System.Windows.Window
{
    private readonly SettingsStore _settingsStore = new();
    private AppSettings? _settings;
    private CancellationTokenSource? _running;

    public MainWindow()
    {
        InitializeComponent();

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
        Log($"Autostart: {(Autostart.IsEnabled() ? "on" : "off")} - {Autostart.ExecutablePath}");

        UpdateHeader();
    }

    /// <summary>Current interval for the scheduler: whatever the pills show, saved or not.</summary>
    public TimeSpan PollInterval => TimeSpan.FromSeconds(SelectedIntervalSeconds());

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        var handle = new WindowInteropHelper(this).Handle;

        // Windows 11: a dark title bar and rounded corners to match the app.
        // Windows 10 returns an error for both, which is harmless.
        var dark = 1;
        DwmSetWindowAttribute(handle, 20, ref dark, sizeof(int));
        var round = 2;
        DwmSetWindowAttribute(handle, 33, ref round, sizeof(int));
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    public void LogLine(string message) => Log(message);

    private int SelectedIntervalSeconds() =>
        new[] { Poll1, Poll5, Poll15, Poll60 }
            .Where(radio => radio.IsChecked == true)
            .Select(radio => int.Parse((string)radio.Tag))
            .DefaultIfEmpty(300)
            .First();

    private void Fill(AppSettings settings)
    {
        UrlBox.Text = settings.ProjectUrl;
        KeyBox.Text = settings.PublishableKey;
        EmailBox.Text = settings.Email;
        DestinationBox.Text = settings.DestinationRoot;

        var interval = Math.Clamp(settings.PollIntervalSeconds, 60, 3600);
        foreach (var radio in new[] { Poll1, Poll5, Poll15, Poll60 })
        {
            radio.IsChecked = int.Parse((string)radio.Tag) == interval;
        }

        AutostartBox.IsChecked = settings.Autostart;

        try
        {
            PasswordBox.Password = SettingsStore.UnprotectPassword(settings.ProtectedPassword);
        }
        catch (Exception exception)
        {
            // A blob from another Windows profile cannot be read here: ask
            // again, do not crash.
            Log("The stored password could not be read on this account: " + exception.Message);
        }
    }

    private bool TryRead(out AppSettings settings)
    {
        var password = PasswordBox.Password;

        settings = new AppSettings
        {
            ProjectUrl = UrlBox.Text.Trim(),
            PublishableKey = KeyBox.Text.Trim(),
            Email = EmailBox.Text.Trim(),
            DestinationRoot = DestinationBox.Text.Trim(),
            ProtectedPassword = password.Length > 0 ? SettingsStore.ProtectPassword(password) : string.Empty,
            PollIntervalSeconds = SelectedIntervalSeconds(),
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

            UpdateHeader();
            RefreshPairing();
        }
        catch (Exception exception)
        {
            Log("Could not sign in - " + ErrorClassifier.Describe(exception));
        }
        finally
        {
            SaveButton.IsEnabled = true;
        }
    }

    private void Sync_Click(object sender, RoutedEventArgs e) => _ = SyncNowAsync();

    internal async Task<SyncOutcome> SyncNowAsync()
    {
        if (_running is not null) return SyncOutcome.Skipped("syncing");
        if (!TryRead(out var candidate)) return SyncOutcome.Skipped("not configured");

        _running = new CancellationTokenSource();
        SyncButton.IsEnabled = false;
        SyncButton.Content = "Syncing…";
        StatusLine.Text = "Syncing…";

        try
        {
            using var client = new SupabaseClient(candidate.ProjectUrl, candidate.PublishableKey);
            await client.SignInAsync(candidate.Email, PasswordBox.Password, _running.Token);

            var engine = new SyncEngine(client, candidate.DestinationRoot, Log);
            var report = await engine.RunOnceAsync(_running.Token);

            Log($"Finished - {report.Summary}");
            foreach (var problem in report.Problems)
            {
                Log("Problem: " + problem);
            }

            StatusLine.Text = report.Ok
                ? $"Synced at {DateTime.Now:HH:mm} - {report.Summary}"
                : $"Synced with problems at {DateTime.Now:HH:mm} - {report.Summary}";

            // The snapshot is the status page's whole point: after this run,
            // how much is where. A failed read must not fail the sync.
            try
            {
                UpdateStats(await client.SnapshotAsync(_running.Token));
            }
            catch (Exception exception) when (exception is StoreException or HttpRequestException or OperationCanceledException)
            {
                Log("Could not read the queue counts: " + ErrorClassifier.Describe(exception));
            }

            // The password was proven to work, so remember it for the tray and the next start.
            _settingsStore.Save(candidate);
            _settings = candidate;
            Autostart.SetEnabled(candidate.Autostart);

            return new SyncOutcome(true, report.Ok, $"synced {DateTime.Now:HH:mm}", !report.Ok, false);
        }
        catch (StoreException exception) when (exception.Code == ErrorCodes.ProjectPaused)
        {
            Log("The project looks paused - Dashboard → Settings → Resume project, then it will retry.");
            StatusLine.Text = "The project looks paused. Resume it in the Supabase dashboard.";
            return new SyncOutcome(true, false, "project paused", true, true);
        }
        catch (StoreException exception) when (exception.Code == ErrorCodes.Unreachable)
        {
            Log("Cannot reach the project - offline, or the project is down. Will retry.");
            StatusLine.Text = "Cannot reach the project - offline, or the project is down.";
            return new SyncOutcome(true, false, "offline", true, false);
        }
        catch (StoreException exception) when (exception.Code is ErrorCodes.AuthInvalid or ErrorCodes.AuthExpired)
        {
            Log("Sign-in failed - open GallerySync and check the email and password.");
            StatusLine.Text = "Sign-in failed. Check the email and password on the Project page.";
            return new SyncOutcome(true, false, "sign in needed", false, false);
        }
        catch (Exception exception)
        {
            Log("Sync failed - " + ErrorClassifier.Describe(exception));
            StatusLine.Text = "Sync failed: " + ErrorClassifier.Describe(exception);
            return new SyncOutcome(true, false, "error", true, false);
        }
        finally
        {
            _running.Dispose();
            _running = null;
            SyncButton.IsEnabled = true;
            SyncButton.Content = "Sync now";
        }
    }

    // ---------------------------------------------------------------- navigation

    private void Nav_Checked(object sender, RoutedEventArgs e)
    {
        // Fires once during InitializeComponent, before the pages exist.
        if (StatusPage is null || sender is not System.Windows.Controls.RadioButton item) return;

        var tag = item.Tag as string ?? "Status";
        ShowPage(StatusPage, tag == "Status");
        ShowPage(SyncPage, tag == "Sync");
        ShowPage(ProjectPage, tag == "Project");
        ShowPage(PairingPage, tag == "Pairing");

        if (tag == "Pairing") RefreshPairing();
        if (tag == "Status") UpdateHeader();
    }

    /// <summary>A short fade on arrival, skipped when the user has turned animations off.</summary>
    private static void ShowPage(UIElement page, bool show)
    {
        if (!show)
        {
            page.Visibility = Visibility.Collapsed;
            return;
        }

        page.Visibility = Visibility.Visible;
        if (!SystemParameters.ClientAreaAnimation) return;

        page.BeginAnimation(UIElement.OpacityProperty, null);
        page.Opacity = 0;
        page.BeginAnimation(
            UIElement.OpacityProperty,
            new DoubleAnimation(1, TimeSpan.FromMilliseconds(180))
            {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
            });
    }

    private void GoToSync_Click(object sender, RoutedEventArgs e) => NavSync.IsChecked = true;

    private void GoToProject_Click(object sender, RoutedEventArgs e) => NavProject.IsChecked = true;

    private void PairingRefresh_Click(object sender, RoutedEventArgs e) => RefreshPairing();

    private void ActivityToggle_Click(object sender, RoutedEventArgs e)
    {
        var showing = ActivityCard.Visibility == Visibility.Visible;
        ActivityCard.Visibility = showing ? Visibility.Collapsed : Visibility.Visible;
        ActivityToggle.Content = showing ? "Show activity" : "Hide activity";
    }

    /// <summary>Fills the four tiles and the buffer bar from one server snapshot.</summary>
    private void UpdateStats(QueueSnapshot snapshot)
    {
        PendingTile.Text = snapshot.Pending.ToString();
        WaitingTile.Text = snapshot.Waiting.ToString();
        SyncedTile.Text = snapshot.Purged.ToString();
        BufferTile.Text = $"{snapshot.BufferFraction * 100:F0}%";

        BufferCaption.Text = $"{FormatBytes(snapshot.BufferBytes)} of 1 GB";
        BufferFillColumn.Width = new GridLength(snapshot.BufferFraction, GridUnitType.Star);
        BufferRestColumn.Width = new GridLength(1 - snapshot.BufferFraction, GridUnitType.Star);

        SidebarCountText.Text = snapshot.Purged == 1
            ? "1 photo synced"
            : $"{snapshot.Purged} photos synced";
    }

    private static string FormatBytes(long bytes) => bytes switch
    {
        < 1024 * 1024 => $"{bytes / 1024} KiB",
        < 1024L * 1024 * 1024 => $"{bytes / (1024.0 * 1024.0):F1} MiB",
        _ => $"{bytes / (1024.0 * 1024 * 1024):F2} GB",
    };

    /// <summary>The header line and pill, from what is actually saved - not from the form.</summary>
    private void UpdateHeader()
    {
        var connected = _settings is not null;

        StatusSubtitle.Text = connected
            ? $"{_settings!.ProjectUrl}\n{_settings.Email}"
            : "Not connected - open Project to set up your Supabase project.";

        ConnectionPill.Style = (Style)FindResource(connected ? "PillSuccess" : "PillNeutral");
        ConnectionPillText.Text = connected ? "Connected" : "Not connected";
        ConnectionPillText.Foreground =
            (System.Windows.Media.Brush)FindResource(connected ? "SuccessBrush" : "MutedBrush");

        SidebarStatusText.Text = connected ? "Connected" : "Not connected";
        SidebarDot.Fill =
            (System.Windows.Media.Brush)FindResource(connected ? "SuccessBrush" : "MutedBrush");
    }

    /// <summary>The QR carries URL, key and email - never the password.</summary>
    private void RefreshPairing()
    {
        var url = UrlBox.Text.Trim();
        var key = KeyBox.Text.Trim();
        var email = EmailBox.Text.Trim();

        if (url.Length == 0 || key.Length == 0 || email.Length == 0)
        {
            QrImage.Source = null;
            PairingDetail.Text = "Fill in the project URL, key and email on the Project page first.";
            return;
        }

        var payload = PairingPayload.FromSettings(new AppSettings
        {
            ProjectUrl = url,
            PublishableKey = key,
            Email = email,
        });

        var png = PairingQr.Png(payload);
        var image = new BitmapImage();
        using (var stream = new MemoryStream(png))
        {
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = stream;
            image.EndInit();
        }
        image.Freeze();

        QrImage.Source = image;
        PairingDetail.Text = $"{email}\n{url}";
    }

    // --------------------------------------------------------------------- log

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
