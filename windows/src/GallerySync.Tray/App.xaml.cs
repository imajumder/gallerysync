using System.ComponentModel;
using System.Windows;

namespace GallerySync.Tray;

public partial class App : System.Windows.Application
{
    private TrayController? _tray;
    private MainWindow? _window;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _tray = new TrayController(this);
        _window = new MainWindow();
        _window.Closing += OnWindowClosing;
        _window.Show();
    }

    private void OnWindowClosing(object? sender, CancelEventArgs e)
    {
        // Closing the window leaves the app in the tray, as a sync daemon should.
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

    public void SyncNow() => _ = _window?.SyncNowAsync();

    public void ExitApplication()
    {
        if (_tray is not null) _tray.Exiting = true;
        _window?.Close();
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _tray?.Dispose();
        base.OnExit(e);
    }
}
