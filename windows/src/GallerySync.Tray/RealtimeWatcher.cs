using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace GallerySync.Tray;

/// <summary>
/// A minimal Supabase Realtime (Phoenix) subscriber: join the photos channel,
/// watch for postgres_changes on inserts and ask for a sync. Polling stays the
/// safety net, so every failure here is logged once and retried, never fatal.
/// </summary>
internal sealed class RealtimeWatcher : IDisposable
{
    private readonly Uri _url;
    private readonly Func<Task<string?>> _token;
    private readonly Action _onChange;
    private readonly Action<string> _log;
    private CancellationTokenSource? _cts;

    public RealtimeWatcher(Uri url, Func<Task<string?>> token, Action onChange, Action<string> log)
    {
        _url = url;
        _token = token;
        _onChange = onChange;
        _log = log;
    }

    public void Start()
    {
        _cts = new CancellationTokenSource();
        _ = Task.Run(() => RunAsync(_cts.Token));
    }

    private async Task RunAsync(CancellationToken cancellationToken)
    {
        var reported = false;

        while (!cancellationToken.IsCancellationRequested)
        {
            try
            {
                await ListenOnceAsync(cancellationToken).ConfigureAwait(false);
                reported = false;
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                return;
            }
            catch (Exception exception)
            {
                if (!reported)
                {
                    _log($"realtime: {exception.Message} - polling continues");
                    reported = true;
                }
            }

            try
            {
                await Task.Delay(TimeSpan.FromMinutes(1), cancellationToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
        }
    }

    private async Task ListenOnceAsync(CancellationToken cancellationToken)
    {
        var token = await _token().ConfigureAwait(false);
        if (string.IsNullOrEmpty(token)) throw new InvalidOperationException("no session");

        using var socket = new ClientWebSocket();
        await socket.ConnectAsync(_url, cancellationToken).ConfigureAwait(false);
        await SendAsync(socket, JoinMessage(token), cancellationToken).ConfigureAwait(false);

        using var heartbeats = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var heartbeat = HeartbeatAsync(socket, heartbeats.Token);

        try
        {
            var buffer = new byte[16 * 1024];
            while (socket.State == WebSocketState.Open && !cancellationToken.IsCancellationRequested)
            {
                var message = await ReceiveAsync(socket, buffer, cancellationToken).ConfigureAwait(false);
                if (message is null) break;
                Handle(message);
            }
        }
        finally
        {
            heartbeats.Cancel();
            try
            {
                await heartbeat.ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // Expected: the receive loop ended first.
            }
        }
    }

    private void Handle(string message)
    {
        using var document = JsonDocument.Parse(message);
        var root = document.RootElement;
        var name = root.TryGetProperty("event", out var value) ? value.GetString() : null;

        switch (name)
        {
            case "postgres_changes":
                _onChange();
                break;

            // Only the channel's own join reply - heartbeat replies are phx_reply too.
            case "phx_reply" when root.TryGetProperty("topic", out var topic)
                && topic.GetString() == "realtime:photos"
                && root.TryGetProperty("payload", out var payload)
                && payload.TryGetProperty("status", out var status)
                && status.GetString() == "ok":
                _log("realtime: subscribed to photos");
                break;
        }
    }

    /// <summary>Phoenix closes a silent socket; a heartbeat every 25 s keeps it.</summary>
    private static async Task HeartbeatAsync(ClientWebSocket socket, CancellationToken cancellationToken)
    {
        var reference = 1000;
        while (!cancellationToken.IsCancellationRequested)
        {
            await Task.Delay(TimeSpan.FromSeconds(25), cancellationToken).ConfigureAwait(false);
            await SendAsync(
                socket,
                JsonSerializer.Serialize(new Dictionary<string, object?>
                {
                    ["topic"] = "phoenix",
                    ["event"] = "heartbeat",
                    ["payload"] = new Dictionary<string, object?>(),
                    ["ref"] = (++reference).ToString(),
                }),
                cancellationToken).ConfigureAwait(false);
        }
    }

    private static async Task SendAsync(ClientWebSocket socket, string message, CancellationToken cancellationToken) =>
        await socket
            .SendAsync(Encoding.UTF8.GetBytes(message), WebSocketMessageType.Text, true, cancellationToken)
            .ConfigureAwait(false);

    private static async Task<string?> ReceiveAsync(
        ClientWebSocket socket, byte[] buffer, CancellationToken cancellationToken)
    {
        using var stream = new MemoryStream();

        while (true)
        {
            var result = await socket.ReceiveAsync(buffer, cancellationToken).ConfigureAwait(false);
            if (result.MessageType == WebSocketMessageType.Close) return null;

            stream.Write(buffer, 0, result.Count);
            if (result.EndOfMessage) return Encoding.UTF8.GetString(stream.ToArray());
        }
    }

    private static string JoinMessage(string token) => JsonSerializer.Serialize(
        new Dictionary<string, object?>
        {
            ["topic"] = "realtime:photos",
            ["event"] = "phx_join",
            ["payload"] = new Dictionary<string, object?>
            {
                ["config"] = new Dictionary<string, object?>
                {
                    // All events, not just INSERT: the laptop's cue is the
                    // UPDATE to `uploaded` (the row exists as pending first).
                    ["postgres_changes"] = new[]
                    {
                        new Dictionary<string, object?>
                        {
                            ["event"] = "*",
                            ["schema"] = "public",
                            ["table"] = "photos",
                        },
                    },
                },
                ["access_token"] = token,
            },
            ["ref"] = "1",
            ["join_ref"] = "1",
        });

    public void Dispose()
    {
        _cts?.Cancel();
        _cts?.Dispose();
    }
}
