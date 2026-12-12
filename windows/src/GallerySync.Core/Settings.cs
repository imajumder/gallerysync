using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace GallerySync.Core;

/// <summary>What the laptop needs to sync, minus the password, which lives in a DPAPI blob.</summary>
public sealed record AppSettings
{
    [JsonPropertyName("projectUrl")] public string ProjectUrl { get; init; } = string.Empty;
    [JsonPropertyName("publishableKey")] public string PublishableKey { get; init; } = string.Empty;
    [JsonPropertyName("email")] public string Email { get; init; } = string.Empty;
    [JsonPropertyName("destinationRoot")] public string DestinationRoot { get; init; } = string.Empty;
    [JsonPropertyName("deviceId")] public string DeviceId { get; init; } = "laptop";
    [JsonPropertyName("protectedPassword")] public string ProtectedPassword { get; init; } = string.Empty;

    /// <summary>How often the daemon looks for work. 60 s floor, one hour ceiling.</summary>
    [JsonPropertyName("pollIntervalSeconds")]
    public int PollIntervalSeconds { get; init; } = DefaultPollSeconds;

    /// <summary>Per-user HKCU Run entry; the installer writes the same value.</summary>
    [JsonPropertyName("autostart")] public bool Autostart { get; init; } = true;

    /// <summary>"year-month" (default) or "flat", the two layouts from the brief.</summary>
    [JsonPropertyName("layout")] public string Layout { get; init; } = Protocol.LayoutYearMonth;

    /// <summary>Automatic syncing paused; a manual "Sync now" still runs.</summary>
    [JsonPropertyName("paused")] public bool Paused { get; init; }

    /// <summary>Hold automatic syncs while Windows says the connection is metered.</summary>
    [JsonPropertyName("pauseOnMetered")] public bool PauseOnMetered { get; init; } = true;

    /// <summary>Automatic syncs only run inside this hour window; -1/-1 means always.</summary>
    [JsonPropertyName("scheduleStartHour")] public int ScheduleStartHour { get; init; } = -1;

    [JsonPropertyName("scheduleEndHour")] public int ScheduleEndHour { get; init; } = -1;

    /// <summary>Download cap in bytes per second; 0 means no limit.</summary>
    [JsonPropertyName("maxBytesPerSecond")] public long MaxBytesPerSecond { get; init; }

    public const int DefaultPollSeconds = 300;
    public const int MinPollSeconds = 60;
    public const int MaxPollSeconds = 3600;

    [JsonIgnore]
    public TimeSpan PollInterval =>
        TimeSpan.FromSeconds(Math.Clamp(PollIntervalSeconds, MinPollSeconds, MaxPollSeconds));

    [JsonIgnore]
    public bool IsComplete =>
        !string.IsNullOrWhiteSpace(ProjectUrl)
        && !string.IsNullOrWhiteSpace(PublishableKey)
        && !string.IsNullOrWhiteSpace(Email)
        && !string.IsNullOrWhiteSpace(DestinationRoot)
        && !string.IsNullOrEmpty(ProtectedPassword);
}

/// <summary>
/// settings.json next to the user's roaming profile, with only the password encrypted — the
/// project URL and publishable key are not secrets (they ship inside every client).
/// </summary>
public sealed class SettingsStore(string? directory = null)
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web) { WriteIndented = true };

    public string Directory { get; } = directory ?? Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "GallerySync");

    public string FilePath => Path.Combine(Directory, "settings.json");

    /// <summary>Null when there is nothing usable: a missing file, unreadable JSON, or a blob
    /// from another Windows profile. The caller re-runs the wizard instead of crashing.</summary>
    public AppSettings? Load()
    {
        try
        {
            if (!File.Exists(FilePath)) return null;
            var settings = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(FilePath), Json);
            return settings is { IsComplete: true } ? settings : null;
        }
        catch (Exception exception) when (exception is IOException or JsonException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    /// <summary>Round-trips the encrypted password to prove it belongs to this user before saving.</summary>
    public void Save(AppSettings settings)
    {
        System.IO.Directory.CreateDirectory(Directory);

        if (!string.IsNullOrEmpty(settings.ProtectedPassword))
        {
            _ = Dpapi.Unprotect(settings.ProtectedPassword);
        }

        var temp = FilePath + ".tmp";
        File.WriteAllText(temp, JsonSerializer.Serialize(settings, Json));
        File.Move(temp, FilePath, overwrite: true);
    }

    public static string ProtectPassword(string password) => Dpapi.Protect(password);

    public static string UnprotectPassword(string protectedPassword) => Dpapi.Unprotect(protectedPassword);
}

/// <summary>
/// Current-user DPAPI straight from crypt32 — the same protection the Credential Manager uses,
/// with no package reference. A blob cannot be read by another user or on another machine.
/// </summary>
public static class Dpapi
{
    private const int CryptProtectUiForbidden = 0x1;

    public static string Protect(string plaintext)
    {
        var bytes = Encoding.UTF8.GetBytes(plaintext);
        return Convert.ToBase64String(Transform(bytes, protect: true));
    }

    public static string Unprotect(string base64)
    {
        var bytes = Convert.FromBase64String(base64);
        return Encoding.UTF8.GetString(Transform(bytes, protect: false));
    }

    private static byte[] Transform(byte[] input, bool protect)
    {
        var inBlob = new DataBlob();
        var outBlob = new DataBlob();
        var pinned = GCHandle.Alloc(input, GCHandleType.Pinned);

        try
        {
            inBlob.Size = input.Length;
            inBlob.Data = pinned.AddrOfPinnedObject();

            var ok = protect
                ? NativeMethods.CryptProtectData(ref inBlob, "GallerySync", IntPtr.Zero, IntPtr.Zero, IntPtr.Zero,
                    CryptProtectUiForbidden, out outBlob)
                : NativeMethods.CryptUnprotectData(ref inBlob, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero,
                    CryptProtectUiForbidden, out outBlob);

            if (!ok)
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(),
                    protect ? "DPAPI could not encrypt the password" : "DPAPI could not decrypt the password");
            }

            var result = new byte[outBlob.Size];
            Marshal.Copy(outBlob.Data, result, 0, outBlob.Size);
            return result;
        }
        finally
        {
            if (outBlob.Data != IntPtr.Zero) NativeMethods.LocalFree(outBlob.Data);
            pinned.Free();
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DataBlob
    {
        public int Size;
        public IntPtr Data;
    }

    private static class NativeMethods
    {
        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool CryptProtectData(
            ref DataBlob dataIn,
            string? description,
            IntPtr entropy,
            IntPtr reserved,
            IntPtr prompt,
            int flags,
            out DataBlob dataOut);

        [DllImport("crypt32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool CryptUnprotectData(
            ref DataBlob dataIn,
            IntPtr description,
            IntPtr entropy,
            IntPtr reserved,
            IntPtr prompt,
            int flags,
            out DataBlob dataOut);

        [DllImport("kernel32.dll")]
        public static extern IntPtr LocalFree(IntPtr memory);
    }
}
