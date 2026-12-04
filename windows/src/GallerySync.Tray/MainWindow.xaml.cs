using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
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
        }

        if (string.IsNullOrWhiteSpace(DestinationBox.Text))
        {
            DestinationBox.Text = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "GallerySync");
        }

        Log($"Settings file: {_settingsStore.FilePath}");
        Log("Waiting for a sync. The tray menu can start one while this window is closed.");
    }

    private void Fill(AppSettings settings)
    {
        UrlBox.Text = settings.ProjectUrl;
        KeyBox.Text = settings.PublishableKey;
        EmailBox.Text = settings.Email;
        DestinationBox.Text = settings.DestinationRoot;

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

        settings = new AppSettings
        {
            ProjectUrl = UrlBox.Text.Trim(),
            PublishableKey = KeyBox.Text.Trim(),
            Email = EmailBox.Text.Trim(),
            DestinationRoot = DestinationBox.Text.Trim(),
            ProtectedPassword = password.Length > 0 ? SettingsStore.ProtectPassword(password) : string.Empty,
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

            Log($"Signed in as {candidate.Email}; owner {client.UserId}");
            Log($"Saved to {_settingsStore.FilePath} (password sealed with DPAPI)");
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

    public async Task SyncNowAsync()
    {
        if (_running is not null)
        {
            Log("A sync is already running.");
            return;
        }
        if (!TryRead(out var candidate)) return;

        _running = new CancellationTokenSource();
        SyncButton.IsEnabled = false;

        try
        {
            using var client = new SupabaseClient(candidate.ProjectUrl, candidate.PublishableKey);
            await client.SignInAsync(candidate.Email, PasswordBox.Password, _running.Token);
            Log($"Signed in; owner {client.UserId}. Looking for work.");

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
        }
        catch (Exception exception)
        {
            Log("Sync failed — " + ErrorClassifier.Describe(exception));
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
