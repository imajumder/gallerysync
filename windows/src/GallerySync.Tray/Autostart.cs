using System.IO;
using Microsoft.Win32;

namespace GallerySync.Tray;

/// <summary>
/// The per-user autostart entry. The installer writes the same value and removes it on uninstall;
/// this class keeps the app's checkbox and the registry in step afterwards.
/// </summary>
internal static class Autostart
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "GallerySync";

    public static string ExecutablePath =>
        Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "GallerySync.Tray.exe");

    public static string? CurrentValue()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey);
            return key?.GetValue(ValueName) as string;
        }
        catch (Exception exception) when (exception is UnauthorizedAccessException or IOException)
        {
            return null;
        }
    }

    public static bool IsEnabled() => !string.IsNullOrEmpty(CurrentValue());

    public static void SetEnabled(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKey, writable: true);
            if (key is null) return;

            if (enabled)
            {
                // Quoted: the install path contains spaces for most users.
                // --autostart tells the app to wait 30 s before its first sync,
                // so it does not compete with the rest of the sign-in storm.
                key.SetValue(ValueName, $"\"{ExecutablePath}\" --autostart");
            }
            else if (key.GetValue(ValueName) is not null)
            {
                key.DeleteValue(ValueName, throwOnMissingValue: false);
            }
        }
        catch (Exception exception) when (exception is UnauthorizedAccessException or IOException)
        {
            // A locked-down profile simply does not get autostart; the app still syncs.
        }
    }
}
