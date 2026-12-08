using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using TouchLinkHost.Models;

namespace TouchLinkHost.Services;

/// <summary>
/// Owns the PC-side copy of the controller layout (game profiles + buttons) and persists it to
/// %LOCALAPPDATA%\TouchLink\layout.json. Every change bumps a revision and raises <see cref="Changed"/>
/// so the sync server and the editor stay in agreement.
/// </summary>
public sealed class LayoutProfileStore
{
    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.Never,
        WriteIndented = false
    };

    private static readonly JsonSerializerOptions DiskOptions = new(JsonOptions)
    {
        WriteIndented = true
    };

    private readonly object _lock = new();
    private readonly string _path;
    private LayoutDocument _doc;

    public event Action<LayoutDocument>? Changed;
    public event Action<string>? OnLog;

    public string FilePath => _path;

    public LayoutProfileStore(string? path = null)
    {
        _path = path ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "TouchLink",
            "layout.json");
        _doc = LoadOrCreate();
    }

    public LayoutDocument Snapshot()
    {
        lock (_lock) return _doc.Clone();
    }

    /// <summary>Editor-side change: bump revision + timestamp, save and broadcast.</summary>
    public LayoutDocument Replace(LayoutDocument doc)
    {
        var snapshot = Apply(doc, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        Changed?.Invoke(snapshot);
        return snapshot;
    }

    /// <summary>
    /// A tablet pushed its local edits. Adopt them when the tablet was up to date (rev match) or
    /// its edit is newer in wall-clock time; otherwise keep the PC version so we never regress.
    /// </summary>
    public bool TryPush(LayoutDocument incoming, out LayoutDocument current)
    {
        LayoutDocument snapshot;
        bool adopted;
        lock (_lock)
        {
            bool accept = incoming.Rev >= _doc.Rev || incoming.UpdatedAt >= _doc.UpdatedAt;
            if (accept)
            {
                long stamp = incoming.UpdatedAt > 0
                    ? incoming.UpdatedAt
                    : DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                snapshot = ApplyLocked(incoming, stamp);
                adopted = true;
            }
            else
            {
                snapshot = _doc.Clone();
                adopted = false;
            }
        }

        if (adopted)
            OnLog?.Invoke($"Layout profile '{snapshot.Active}' received from tablet (rev {snapshot.Rev}).");
        else
            OnLog?.Invoke("Tablet layout push rejected — PC has a newer revision.");

        Changed?.Invoke(snapshot);
        current = snapshot;
        return adopted;
    }

    private LayoutDocument Apply(LayoutDocument doc, long updatedAt)
    {
        lock (_lock)
        {
            return ApplyLocked(doc, updatedAt);
        }
    }

    private LayoutDocument ApplyLocked(LayoutDocument doc, long updatedAt)
    {
        var next = doc.Clone();
        next.Normalize();
        next.Version = 1;
        next.Rev = _doc.Rev + 1;
        next.UpdatedAt = updatedAt;
        _doc = next;
        SaveLocked();
        return _doc.Clone();
    }

    private LayoutDocument LoadOrCreate()
    {
        try
        {
            if (File.Exists(_path))
            {
                var json = File.ReadAllText(_path);
                var doc = JsonSerializer.Deserialize<LayoutDocument>(json, JsonOptions);
                if (doc != null)
                {
                    doc.Normalize();
                    return doc;
                }
            }
        }
        catch (Exception ex)
        {
            OnLog?.Invoke($"Could not read saved layout ({ex.Message}) — using defaults.");
        }

        var def = LayoutDocument.CreateDefault();
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            File.WriteAllText(_path, JsonSerializer.Serialize(def, DiskOptions));
        }
        catch { }
        return def;
    }

    private void SaveLocked()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            var tmp = _path + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_doc, DiskOptions));
            File.Move(tmp, _path, overwrite: true);
        }
        catch (Exception ex)
        {
            OnLog?.Invoke($"Could not save layout: {ex.Message}");
        }
    }
}
