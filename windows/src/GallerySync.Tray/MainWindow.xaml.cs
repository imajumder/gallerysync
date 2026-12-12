using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using GallerySync.Core;

namespace GallerySync.Tray;

public partial class MainWindow : System.Windows.Window
{
    private readonly SettingsStore _settingsStore = new();
    private readonly UsageStore _usageStore = new();
    private readonly KeptStore _keptStore = new();
    private readonly HistoryStore _historyStore = new();
    private readonly ActivityLog _activityLog = new();
    private int _scheduleStart = -1;
    private int _scheduleEnd = -1;
    private readonly ObservableCollection<PhotoEntry> _photos = [];
    private bool _paused;
    private ICollectionView? _photoView;
    private string _search = "";
    private string _filter = "all";
    private List<PhotoEntry> _overlayList = [];
    private int _overlayIndex = -1;
    private AppSettings? _settings;
    private CancellationTokenSource? _running;
    private bool _syncingSelectAll;

    private double _fitScale = 1;
    private double _zoom = 1;
    private string? _overlayPath;
    private System.Windows.Point _overlayDragStart;
    private bool _overlayDragging;

    public MainWindow()
    {
        InitializeComponent();

        _photoView = CollectionViewSource.GetDefaultView(_photos);
        _photoView.Filter = FilterPhoto;
        PhotoList.ItemsSource = _photoView;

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
            // Nothing configured: the guide is the useful first page.
            NavGuide.IsChecked = true;
        }

        if (string.IsNullOrWhiteSpace(DestinationBox.Text))
        {
            DestinationBox.Text = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "GallerySync");
        }

        // From the assembly, never typed by hand: the header cannot drift from the build.
        VersionText.Text = "v" + (System.Reflection.Assembly.GetExecutingAssembly()
            .GetName().Version?.ToString(3) ?? "0.1.1");

        Log($"Settings file: {_settingsStore.FilePath}");
        Log("Checking for photos on a timer; the tray menu can start one at any time.");
        Log($"Autostart: {(Autostart.IsEnabled() ? "on" : "off")} - {Autostart.ExecutablePath}");

        _paused = _settings?.Paused ?? false;
        UpdatePauseButton();
        UpdateHeader();
        UpdateEgress(_usageStore.Snapshot());
        _ = CheckForUpdatesAsync();
    }

    public bool Paused => _paused;

    public event Action<bool>? PauseChanged;

    /// <summary>Set by the app to raise a tray balloon.</summary>
    public Action<string>? Notify;

    /// <summary>
    /// True while automatic syncs must not run: paused, metered and asked to
    /// avoid, or outside the scheduled window.
    /// </summary>
    public bool IsHeld =>
        _paused
        || (PauseOnMeteredBox.IsChecked == true && NetworkCost.IsMetered())
        || IsOutsideSchedule();

    private bool IsOutsideSchedule()
    {
        if (_scheduleStart < 0 || _scheduleEnd < 0 || _scheduleStart == _scheduleEnd) return false;

        var hour = DateTime.Now.Hour;
        return _scheduleStart < _scheduleEnd
            ? hour < _scheduleStart || hour >= _scheduleEnd
            : hour < _scheduleStart && hour >= _scheduleEnd;
    }

    private void Schedule_Changed(object sender, RoutedEventArgs e)
    {
        // Fires during InitializeComponent, before every pill exists.
        if (ScheduleNight is null || ScheduleEvening is null) return;

        (_scheduleStart, _scheduleEnd) = ScheduleNight.IsChecked == true ? (23, 7)
            : ScheduleEvening.IsChecked == true ? (18, 23)
            : (-1, -1);
    }

    public void SetPaused(bool paused)
    {
        if (_paused == paused) return;

        _paused = paused;
        UpdatePauseButton();

        if (_settings is not null)
        {
            _settings = _settings with { Paused = paused };
            _settingsStore.Save(_settings);
        }

        PauseChanged?.Invoke(paused);
    }

    private void PauseButton_Click(object sender, RoutedEventArgs e) => SetPaused(!_paused);

    private void UpdatePauseButton()
    {
        PauseButton.Content = _paused ? "Resume sync" : "Pause";
    }

    protected override void OnClosed(EventArgs e)
    {
        _activityLog.Dispose();
        base.OnClosed(e);
    }

    /// <summary>Current interval for the scheduler: whatever the pills show, saved or not.</summary>
    public TimeSpan PollInterval => TimeSpan.FromSeconds(SelectedIntervalSeconds());

    private void Minimize_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void Maximize_Click(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    // Close keeps the daemon's contract: the window hides and syncing continues
    // in the tray; only the tray menu's Exit quits.
    private void CloseWindow_Click(object sender, RoutedEventArgs e) => Close();

    private void Window_StateChanged(object sender, EventArgs e)
    {
        var maximized = WindowState == WindowState.Maximized;
        MaximizeGlyph.Visibility = maximized ? Visibility.Collapsed : Visibility.Visible;
        RestoreGlyph.Visibility = maximized ? Visibility.Visible : Visibility.Collapsed;
    }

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

        HwndSource.FromHwnd(handle)?.AddHook(WindowProc);
    }

    /// <summary>
    /// WindowChrome removes the system frame, so a maximized window would cover
    /// the taskbar: WM_GETMINMAXINFO is where the maximise bounds are set, and
    /// the work area of this window's own monitor is the right answer.
    /// </summary>
    private IntPtr WindowProc(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        const int WM_GETMINMAXINFO = 0x0024;
        const int MONITOR_DEFAULTTONEAREST = 2;

        if (message != WM_GETMINMAXINFO) return IntPtr.Zero;

        var monitor = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
        var monitorInfo = new MONITORINFO { cbSize = Marshal.SizeOf<MONITORINFO>() };
        if (!GetMonitorInfo(monitor, ref monitorInfo)) return IntPtr.Zero;

        var info = Marshal.PtrToStructure<MINMAXINFO>(lParam);
        info.ptMaxPosition.X = monitorInfo.rcWork.Left - monitorInfo.rcMonitor.Left;
        info.ptMaxPosition.Y = monitorInfo.rcWork.Top - monitorInfo.rcMonitor.Top;
        info.ptMaxSize.X = monitorInfo.rcWork.Right - monitorInfo.rcWork.Left;
        info.ptMaxSize.Y = monitorInfo.rcWork.Bottom - monitorInfo.rcWork.Top;
        Marshal.StructureToPtr(info, lParam, true);

        handled = true;
        return IntPtr.Zero;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT
    {
        public int X;
        public int Y;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MINMAXINFO
    {
        public POINT ptReserved;
        public POINT ptMaxSize;
        public POINT ptMaxPosition;
        public POINT ptMinTrackSize;
        public POINT ptMaxTrackSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MONITORINFO
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public int dwFlags;
    }

    [DllImport("user32.dll")]
    private static extern IntPtr MonitorFromWindow(IntPtr hwnd, int flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool GetMonitorInfo(IntPtr monitor, ref MONITORINFO info);

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    public void LogLine(string message) => Log(message);

    private long SelectedLimit() =>
        new[] { LimitNone, Limit1, Limit5 }
            .Where(radio => radio.IsChecked == true)
            .Select(radio => long.Parse((string)radio.Tag))
            .DefaultIfEmpty(0)
            .First();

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
        LayoutYearMonth.IsChecked = settings.Layout != Protocol.LayoutFlat;
        LayoutFlat.IsChecked = settings.Layout == Protocol.LayoutFlat;
        PauseOnMeteredBox.IsChecked = settings.PauseOnMetered;

        LimitNone.IsChecked = settings.MaxBytesPerSecond == 0;
        Limit1.IsChecked = settings.MaxBytesPerSecond == 1_048_576;
        Limit5.IsChecked = settings.MaxBytesPerSecond == 5_242_880;

        _scheduleStart = settings.ScheduleStartHour;
        _scheduleEnd = settings.ScheduleEndHour;
        if (_scheduleStart == 23 && _scheduleEnd == 7) ScheduleNight.IsChecked = true;
        else if (_scheduleStart == 18 && _scheduleEnd == 23) ScheduleEvening.IsChecked = true;
        else ScheduleAlways.IsChecked = true;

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
            Layout = LayoutFlat.IsChecked == true ? Protocol.LayoutFlat : Protocol.LayoutYearMonth,
            PauseOnMetered = PauseOnMeteredBox.IsChecked == true,
            Paused = _paused,
            ScheduleStartHour = _scheduleStart,
            ScheduleEndHour = _scheduleEnd,
            MaxBytesPerSecond = SelectedLimit(),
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

            var engine = new SyncEngine(
                client, candidate.DestinationRoot, Log, candidate.Layout, candidate.MaxBytesPerSecond);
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

            // App-side egress accounting: the true org figure needs a Management
            // API token, which a client must never hold (docs/PROVIDER_DECISION.md).
            UpdateEgress(_usageStore.Add(report.BytesDownloaded));

            _historyStore.Add(new HistoryStore.Run(
                DateTime.Now,
                report.Downloaded,
                report.Verified,
                report.Purged,
                report.BytesDownloaded,
                report.Ok,
                report.Summary));
            if (HistoryPage.Visibility == Visibility.Visible) RefreshHistory();

            // One balloon per run that actually moved something - not per poll.
            if (report.Downloaded + report.Purged > 0)
            {
                Notify?.Invoke($"{report.Downloaded} file(s) synced - {report.Summary}");
            }

            if (PhotosPage.Visibility == Visibility.Visible) RefreshPhotos();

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
        ShowPage(PhotosPage, tag == "Photos");
        ShowPage(HistoryPage, tag == "History");
        ShowPage(GuidePage, tag == "Guide");

        if (tag == "History") RefreshHistory();
        if (tag == "Pairing") RefreshPairing();
        if (tag == "Status") UpdateHeader();
        if (tag == "Photos") RefreshPhotos();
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

    // ---------------------------------------------------------------- setup guide

    private static void OpenUrl(string url) =>
        Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });

    private void OpenSupabase_Click(object sender, RoutedEventArgs e) =>
        OpenUrl("https://supabase.com/dashboard");

    private void OpenSqlEditor_Click(object sender, RoutedEventArgs e) =>
        OpenUrl("https://supabase.com/dashboard/project/_/sql/new");

    private void OpenAuth_Click(object sender, RoutedEventArgs e) =>
        OpenUrl("https://supabase.com/dashboard/project/_/auth/users");

    private void OpenApiKeys_Click(object sender, RoutedEventArgs e) =>
        OpenUrl("https://supabase.com/dashboard/project/_/settings/api");

    private void GoToPairingFromGuide_Click(object sender, RoutedEventArgs e) => NavPairing.IsChecked = true;

    /// <summary>The real setup.sql, embedded from the repository at build time.</summary>
    private void CopySetupSql_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var resource = System.Windows.Application.GetResourceStream(
                new Uri("pack://application:,,,/assets/setup.sql"));
            if (resource is null) return;

            using var reader = new StreamReader(resource.Stream);
            System.Windows.Clipboard.SetText(reader.ReadToEnd());
            CopySqlButton.Content = "Copied";
            Log("setup.sql copied to the clipboard.");
        }
        catch (Exception exception)
        {
            Log("Could not copy the SQL: " + exception.Message);
        }
    }

    private void GoToProject_Click(object sender, RoutedEventArgs e) => NavProject.IsChecked = true;

    private void PairingRefresh_Click(object sender, RoutedEventArgs e) => RefreshPairing();

    // ----------------------------------------------------------------- photos

    /// <summary>Reads the destination folder; thumbnails are decoded at card size only.</summary>
    private void RefreshPhotos()
    {
        _photos.Clear();

        var root = DestinationBox.Text.Trim();
        if (Directory.Exists(root))
        {
            var kept = _keptStore.Load();
            var files = new DirectoryInfo(root)
                .EnumerateFiles("*", SearchOption.AllDirectories)
                .Where(file => file.Extension.ToLowerInvariant()
                    is ".jpg" or ".jpeg" or ".png" or ".webp" or ".heic" or ".heif"
                    or ".mp4" or ".3gp" or ".webm" or ".mov")
                .OrderByDescending(file => file.LastWriteTimeUtc)
                .Take(500);

            foreach (var file in files) _photos.Add(new PhotoEntry(file, kept.Contains(file.FullName)));
        }

        PhotoCountText.Text = _photos.Count switch
        {
            0 => "0 photos on this laptop",
            1 => "1 photo on this laptop · click it to enlarge",
            _ => $"{_photos.Count} photos on this laptop · click one to enlarge",
        };
        PhotosEmpty.Visibility = _photos.Count == 0 ? Visibility.Visible : Visibility.Collapsed;

        _syncingSelectAll = true;
        SelectAllBox.IsChecked = false;
        _syncingSelectAll = false;
    }

    private void RefreshPhotos_Click(object sender, RoutedEventArgs e) => RefreshPhotos();

    private void RefreshHistory() => HistoryList.ItemsSource = _historyStore.Load();

    private void PhotoThumbnail_Click(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: PhotoEntry photo }) return;

        if (photo.IsVideo)
        {
            // WPF cannot render a video frame: hand it to the system player.
            Process.Start(new ProcessStartInfo(photo.Path) { UseShellExecute = true });
            e.Handled = true;
            return;
        }

        if (photo.Thumbnail is not null)
        {
            ShowPhoto(photo);
            e.Handled = true;
        }
    }

    // ------------------------------------------------------------ photo overlay

    /// <summary>
    /// Opens the photo over the window, fitted to it: the card is a 320 px
    /// decode, this is the real file, and it is only kept while the overlay is
    /// open. The first view is the fitted size - zooming is what comes after.
    /// </summary>
    private void ShowPhoto(PhotoEntry photo)
    {
        // The visible library, so the viewer can walk it with the arrow keys.
        _overlayList = _photoView?.Cast<PhotoEntry>()
            .Where(entry => !entry.IsVideo && entry.Thumbnail is not null)
            .ToList() ?? [];
        _overlayIndex = _overlayList.FindIndex(entry => entry.Path == photo.Path);
        if (_overlayIndex < 0)
        {
            _overlayList = [photo];
            _overlayIndex = 0;
        }

        ShowOverlayAt(_overlayIndex);
    }

    private void ShowOverlayAt(int index)
    {
        if (index < 0 || index >= _overlayList.Count) return;
        _overlayIndex = index;

        var photo = _overlayList[index];
        _overlayPath = photo.Path;
        OverlayName.Text = photo.Name;
        OverlayPosition.Text = $"{index + 1} of {_overlayList.Count}";

        var image = new BitmapImage();
        image.BeginInit();
        image.UriSource = new Uri(photo.Path);
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.EndInit();
        image.Freeze();
        OverlayImage.Source = image;

        // Fit before showing, so the huge 1:1 image is never painted even for
        // one frame; moving to another photo starts fitted again.
        FitToWindow();

        if (PhotoOverlay.Visibility == Visibility.Visible) return;

        PhotoOverlay.BeginAnimation(OpacityProperty, null);
        PhotoOverlay.Opacity = 0;
        PhotoOverlay.Visibility = Visibility.Visible;
        if (SystemParameters.ClientAreaAnimation)
        {
            PhotoOverlay.BeginAnimation(
                OpacityProperty,
                new DoubleAnimation(1, TimeSpan.FromMilliseconds(150))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
                });
        }
        else
        {
            PhotoOverlay.Opacity = 1;
        }
    }

    /// <summary>Contain the image in the window (the overlay's own size, minus chrome).</summary>
    private void FitToWindow()
    {
        if (OverlayImage.Source is not BitmapSource image) return;

        var availableWidth = Math.Max(200, ActualWidth - 110);
        var availableHeight = Math.Max(200, ActualHeight - 200);

        _fitScale = Math.Min(availableWidth / image.Width, availableHeight / image.Height);
        _zoom = 1;
        ApplyZoom(animate: false);
    }

    /// <summary>Scale = fitted scale × the user's zoom; the wheel only moves the second factor.</summary>
    private void ApplyZoom(bool animate)
    {
        var target = _fitScale * _zoom;

        if (animate && SystemParameters.ClientAreaAnimation)
        {
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            var duration = TimeSpan.FromMilliseconds(120);
            OverlayScale.BeginAnimation(
                ScaleTransform.ScaleXProperty, new DoubleAnimation(target, duration) { EasingFunction = ease });
            OverlayScale.BeginAnimation(
                ScaleTransform.ScaleYProperty, new DoubleAnimation(target, duration) { EasingFunction = ease });
        }
        else
        {
            // Remove any running animation first: its value would win over a plain set.
            OverlayScale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
            OverlayScale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
            OverlayScale.ScaleX = target;
            OverlayScale.ScaleY = target;
        }

        ZoomText.Text = $"{_zoom * 100:F0}%";
    }

    private void CloseOverlay()
    {
        PhotoOverlay.Visibility = Visibility.Collapsed;
        // Drop the full-resolution bitmap; the card thumbnail stays.
        OverlayImage.Source = null;
        _overlayPath = null;
        _overlayList = [];
        _overlayIndex = -1;
    }

    private void ResetZoom()
    {
        _zoom = 1;
        ApplyZoom(animate: true);
        OverlayScroll.ScrollToHorizontalOffset(0);
        OverlayScroll.ScrollToVerticalOffset(0);
    }

    private void ResetZoom_Click(object sender, RoutedEventArgs e) => ResetZoom();

    private void CloseOverlay_Click(object sender, RoutedEventArgs e) => CloseOverlay();

    private void Window_PreviewKeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (PhotoOverlay.Visibility != Visibility.Visible) return;

        switch (e.Key)
        {
            case Key.Escape:
                CloseOverlay();
                break;
            case Key.Left:
                ShowOverlayAt(_overlayIndex - 1);
                break;
            case Key.Right:
                ShowOverlayAt(_overlayIndex + 1);
                break;
            case Key.OemPlus or Key.Add:
                Zoom(1.15);
                break;
            case Key.OemMinus or Key.Subtract:
                Zoom(1 / 1.15);
                break;
            default:
                return;
        }

        e.Handled = true;
    }

    private void Overlay_PreviewMouseWheel(object sender, MouseWheelEventArgs e)
    {
        Zoom(e.Delta > 0 ? 1.15 : 1 / 1.15);
        e.Handled = true;
    }

    /// <summary>Relative to the fitted view, in both directions, 25 % to 800 % of it.</summary>
    private void Zoom(double factor)
    {
        _zoom = Math.Clamp(_zoom * factor, 0.25, 8);
        ApplyZoom(animate: true);
    }

    // ---------------------------------------------------------- file explorer

    private void RevealPhoto_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: PhotoEntry photo }) Reveal(photo.Path);
    }

    private void RevealOverlay_Click(object sender, RoutedEventArgs e)
    {
        if (_overlayPath is not null) Reveal(_overlayPath);
    }

    /// <summary>Opens Explorer in the photo's folder with that file selected.</summary>
    private static void Reveal(string path) =>
        Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{path}\"") { UseShellExecute = true });

    private void Overlay_MouseDown(object sender, MouseButtonEventArgs e)
    {
        _overlayDragging = true;
        _overlayDragStart = e.GetPosition(OverlayScroll);
        OverlayImage.CaptureMouse();
    }

    private void Overlay_MouseUp(object sender, MouseButtonEventArgs e)
    {
        _overlayDragging = false;
        OverlayImage.ReleaseMouseCapture();
    }

    private void Overlay_MouseMove(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (!_overlayDragging) return;

        var position = e.GetPosition(OverlayScroll);
        OverlayScroll.ScrollToHorizontalOffset(OverlayScroll.HorizontalOffset - (position.X - _overlayDragStart.X));
        OverlayScroll.ScrollToVerticalOffset(OverlayScroll.VerticalOffset - (position.Y - _overlayDragStart.Y));
        _overlayDragStart = position;
    }

    private void SelectAll_Changed(object sender, RoutedEventArgs e)
    {
        if (_syncingSelectAll) return;

        var select = SelectAllBox.IsChecked == true;
        foreach (var photo in _photos) photo.IsSelected = select;
    }

    private void DeleteSelected_Click(object sender, RoutedEventArgs e)
    {
        var selected = _photos.Where(photo => photo.IsSelected && !photo.IsKept).ToList();
        if (selected.Count == 0)
        {
            Log("Select the photos to delete first (kept ones are never deleted).");
            return;
        }

        var answer = System.Windows.MessageBox.Show(
            this,
            $"Delete {selected.Count} photo(s) from this laptop?\n\n"
            + "The cloud copy is already gone, so this cannot be undone.",
            "Delete photos",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (answer != MessageBoxResult.Yes) return;

        var deleted = 0;
        foreach (var photo in selected)
        {
            try
            {
                File.Delete(photo.Path);
                deleted++;
            }
            catch (Exception exception)
            {
                Log($"Could not delete {photo.Name}: {exception.Message}");
            }
        }

        Log($"Deleted {deleted} of {selected.Count} photo(s).");
        RefreshPhotos();
    }

    private bool FilterPhoto(object item)
    {
        if (item is not PhotoEntry photo) return false;
        if (_filter == "photos" && photo.IsVideo) return false;
        if (_filter == "videos" && !photo.IsVideo) return false;
        if (_search.Length == 0) return true;

        // A name fragment, or a date like 2026-12 or 8 Dec.
        return photo.Name.Contains(_search, StringComparison.OrdinalIgnoreCase)
            || photo.Modified.ToString("yyyy-MM-dd").Contains(_search, StringComparison.OrdinalIgnoreCase)
            || photo.Modified.ToString("d MMM yyyy").Contains(_search, StringComparison.OrdinalIgnoreCase);
    }

    private void Sort_Changed(object sender, RoutedEventArgs e)
    {
        if (_photoView is null) return;

        _photoView.SortDescriptions.Clear();
        if (SortName.IsChecked == true)
        {
            _photoView.SortDescriptions.Add(new SortDescription(nameof(PhotoEntry.Name), ListSortDirection.Ascending));
        }
        else if (SortSize.IsChecked == true)
        {
            _photoView.SortDescriptions.Add(new SortDescription(nameof(PhotoEntry.Size), ListSortDirection.Descending));
        }
        else
        {
            _photoView.SortDescriptions.Add(new SortDescription(nameof(PhotoEntry.Modified), ListSortDirection.Descending));
        }
    }

    private void KeepPhoto_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: PhotoEntry photo }) return;

        photo.IsKept = !photo.IsKept;

        var kept = _keptStore.Load();
        if (photo.IsKept) kept.Add(photo.Path);
        else kept.Remove(photo.Path);
        _keptStore.Save(kept);
    }

    private void OpenOverlayFile_Click(object sender, RoutedEventArgs e)
    {
        if (_overlayPath is not null)
        {
            Process.Start(new ProcessStartInfo(_overlayPath) { UseShellExecute = true });
        }
    }

    private void SearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        _search = SearchBox.Text.Trim();
        _photoView?.Refresh();
    }

    private void Filter_Changed(object sender, RoutedEventArgs e)
    {
        // Fires during InitializeComponent, before the view exists.
        if (_photoView is null) return;

        _filter = FilterVideos.IsChecked == true ? "videos"
            : FilterPhotos.IsChecked == true ? "photos"
            : "all";
        _photoView.Refresh();
    }

    // ------------------------------------------------------------- egress meter

    /// <summary>Downloads this month against the free plan's 5 GB, warned at 80 %.</summary>
    private void UpdateEgress(UsageStore.Usage usage)
    {
        const long limit = 5L * 1024 * 1024 * 1024;

        EgressTile.Text = $"{FormatBytes(usage.Bytes)} / 5 GB";
        EgressTile.Foreground = usage.Bytes >= limit * 80 / 100
            ? (System.Windows.Media.Brush)FindResource("WarningBrush")
            : (System.Windows.Media.Brush)FindResource("InkBrush");
    }

    // ---------------------------------------------------------------- updates

    /// <summary>Asked once at start; silent when offline or already current.</summary>
    private async Task CheckForUpdatesAsync()
    {
        var current = System.Reflection.Assembly.GetExecutingAssembly()
            .GetName().Version?.ToString(3) ?? "0.1.5";
        var latest = await new UpdateChecker().LatestVersionAsync(current);
        if (latest is null) return;

        UpdateLine.Text = $"GallerySync {latest} is available.";
        UpdateBanner.Visibility = Visibility.Visible;
    }

    private void UpdateButton_Click(object sender, RoutedEventArgs e) =>
        Process.Start(new ProcessStartInfo(UpdateChecker.ReleasesPage) { UseShellExecute = true });

    /// <summary>Everything except the password and the pause state: those belong to this machine.</summary>
    private void ExportSettings_Click(object sender, RoutedEventArgs e)
    {
        if (!TryRead(out var settings)) return;

        var dialog = new Microsoft.Win32.SaveFileDialog
        {
            FileName = "galleriesync-settings.json",
            Filter = "JSON (*.json)|*.json",
        };
        if (dialog.ShowDialog(this) != true) return;

        var exported = settings with { ProtectedPassword = string.Empty, Paused = false };
        File.WriteAllText(
            dialog.FileName,
            JsonSerializer.Serialize(exported, new JsonSerializerOptions { WriteIndented = true }));
        Log($"Settings exported to {dialog.FileName} (no password).");
    }

    private void ImportSettings_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog { Filter = "JSON (*.json)|*.json" };
        if (dialog.ShowDialog(this) != true) return;

        try
        {
            var imported = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(dialog.FileName));
            if (imported is null)
            {
                Log("That file holds no settings.");
                return;
            }

            UrlBox.Text = imported.ProjectUrl;
            KeyBox.Text = imported.PublishableKey;
            EmailBox.Text = imported.Email;
            DestinationBox.Text = imported.DestinationRoot;
            AutostartBox.IsChecked = imported.Autostart;
            PauseOnMeteredBox.IsChecked = imported.PauseOnMetered;
            LayoutYearMonth.IsChecked = imported.Layout != Protocol.LayoutFlat;
            LayoutFlat.IsChecked = imported.Layout == Protocol.LayoutFlat;
            LimitNone.IsChecked = imported.MaxBytesPerSecond == 0;
            Limit1.IsChecked = imported.MaxBytesPerSecond == 1_048_576;
            Limit5.IsChecked = imported.MaxBytesPerSecond == 5_242_880;

            _scheduleStart = imported.ScheduleStartHour;
            _scheduleEnd = imported.ScheduleEndHour;
            if (_scheduleStart == 23 && _scheduleEnd == 7) ScheduleNight.IsChecked = true;
            else if (_scheduleStart == 18 && _scheduleEnd == 23) ScheduleEvening.IsChecked = true;
            else ScheduleAlways.IsChecked = true;

            var interval = Math.Clamp(imported.PollIntervalSeconds, 60, 3600);
            foreach (var radio in new[] { Poll1, Poll5, Poll15, Poll60 })
            {
                radio.IsChecked = int.Parse((string)radio.Tag) == interval;
            }

            Log("Settings imported. Type the password for this account, then Save and sign in.");
        }
        catch (Exception exception) when (exception is IOException or JsonException)
        {
            Log("Could not read that file: " + exception.Message);
        }
    }

    private void OpenLogs_Click(object sender, RoutedEventArgs e) =>
        Process.Start(new ProcessStartInfo("explorer.exe", $"\"{_activityLog.DirectoryPath}\"") { UseShellExecute = true });

    /// <summary>
    /// Same bytes under two names is the one duplicate worth deleting: group by
    /// SHA-256, keep one, offer the rest. Runs off the UI thread; the collection
    /// is snapshotted first because it belongs to the UI thread.
    /// </summary>
    private async void FindDuplicates_Click(object sender, RoutedEventArgs e)
    {
        if (_photos.Count == 0) return;

        var snapshot = _photos.ToList();
        PhotoCountText.Text = "Hashing files…";
        try
        {
            var hashed = await Task.Run(() =>
                snapshot.Select(photo => (photo, hash: SafeHash(photo.Path))).ToList());

            var extras = hashed
                .Where(pair => pair.hash is not null)
                .GroupBy(pair => pair.hash!)
                .Where(group => group.Count() > 1)
                // Keep a pinned copy in preference to any other, and never delete one.
                .SelectMany(group => group
                    .OrderBy(pair => pair.photo.IsKept ? 1 : 0)
                    .ThenBy(pair => pair.photo.Path)
                    .Skip(1)
                    .Select(pair => pair.photo)
                    .Where(photo => !photo.IsKept))
                .ToList();

            if (extras.Count == 0)
            {
                Log("No duplicate files.");
                return;
            }

            var bytes = extras.Sum(photo => new FileInfo(photo.Path).Length);
            var answer = System.Windows.MessageBox.Show(
                this,
                $"Delete {extras.Count} duplicate file(s) ({FormatBytes(bytes)})?\n\nOne copy of each is kept.",
                "Find duplicates",
                MessageBoxButton.YesNo,
                MessageBoxImage.Question);
            if (answer != MessageBoxResult.Yes) return;

            var deleted = 0;
            foreach (var photo in extras)
            {
                try
                {
                    File.Delete(photo.Path);
                    deleted++;
                }
                catch (Exception exception)
                {
                    Log($"Could not delete {photo.Name}: {exception.Message}");
                }
            }

            Log($"Deleted {deleted} duplicate file(s), {FormatBytes(bytes)} freed.");
        }
        finally
        {
            RefreshPhotos();
        }
    }

    /// <summary>
    /// Re-hashes the library and compares it with the server's tombstones: a
    /// local file whose hash is not recorded was changed after delivery; a
    /// tombstone with no file may simply have been deleted by the user.
    /// </summary>
    private async void VerifyLibrary_Click(object sender, RoutedEventArgs e)
    {
        if (!TryRead(out var candidate) || _photos.Count == 0) return;

        PhotoCountText.Text = "Hashing files…";
        try
        {
            using var client = new SupabaseClient(candidate.ProjectUrl, candidate.PublishableKey);
            await client.SignInAsync(candidate.Email, PasswordBox.Password);

            var recorded = (await client.ListPurgedHashesAsync())
                .ToHashSet(StringComparer.OrdinalIgnoreCase);

            var snapshot = _photos.ToList();
            var local = await Task.Run(() => snapshot
                .Select(photo => (photo, hash: SafeHash(photo.Path)))
                .Where(pair => pair.hash is not null)
                .GroupBy(pair => pair.hash!, StringComparer.OrdinalIgnoreCase)
                .ToDictionary(group => group.Key, group => group.First().photo, StringComparer.OrdinalIgnoreCase));

            var unknown = local.Keys.Where(hash => !recorded.Contains(hash)).ToList();
            var missing = recorded.Count(hash => !local.ContainsKey(hash));

            Log($"Verified {local.Count} file(s): {unknown.Count} not in the cloud record, " +
                $"{missing} tombstone(s) with no local file.");
            foreach (var hash in unknown.Take(10))
            {
                Log($"  not recorded: {local[hash].Name}");
            }
        }
        catch (Exception exception)
        {
            Log("Verify failed - " + ErrorClassifier.Describe(exception));
        }
        finally
        {
            RefreshPhotos();
        }
    }

    private static string? SafeHash(string path)
    {
        try
        {
            return Protocol.Sha256HexOfFile(path);
        }
        catch (Exception)
        {
            return null;
        }
    }

    private void OpenPhotosFolder_Click(object sender, RoutedEventArgs e)
    {
        var root = DestinationBox.Text.Trim();
        if (!Directory.Exists(root))
        {
            Log("The destination folder does not exist yet.");
            return;
        }

        Process.Start(new ProcessStartInfo("explorer.exe", $"\"{root}\"") { UseShellExecute = true });
    }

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

        BufferCaption.Text =
            $"{snapshot.BufferFraction * 100:F0}% · {FormatBytes(snapshot.BufferBytes)} of 1 GB";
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

        // The status page deliberately shows no project URL or account email:
        // they live on the Project page, where they can be edited, and nowhere
        // else. The chip is the whole public statement.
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

        _activityLog.Write(message);
        LogBox.AppendText($"{DateTime.Now:HH:mm:ss}  {message}{Environment.NewLine}");
        LogBox.ScrollToEnd();
    }
}
