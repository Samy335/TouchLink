namespace TouchLinkHost.Models;

/// <summary>
/// A single on-screen button/zone of a controller profile.
///
/// There are two independent coordinate spaces:
///   * <see cref="Nx"/>/<see cref="Ny"/>/<see cref="R"/> — the <b>emulator target</b>: where this
///     button presses on the PC game window. Edited on the PC editor and shown by the overlay.
///   * <see cref="PhoneNx"/>/<see cref="PhoneNy"/>/<see cref="PhoneR"/> — the <b>phone placement</b>:
///     where the button is drawn on the Android screen. Edited on the phone.
///
/// Both use normalized 0..1 coordinates (radius is a fraction of view height). Phone fields of
/// -1 mean "follow the target", which keeps older saved layouts behaving exactly as before.
/// </summary>
public sealed class OverlayControlModel
{
    public string Id { get; set; } = "";
    public string Label { get; set; } = "";
    public string Sub { get; set; } = "";
    public double Nx { get; set; } = 0.5;
    public double Ny { get; set; } = 0.5;
    public double R { get; set; } = 0.07;

    /// <summary>Phone-screen placement. -1 = inherit from Nx/Ny/R (legacy layouts).</summary>
    public double PhoneNx { get; set; } = -1;
    public double PhoneNy { get; set; } = -1;
    public double PhoneR { get; set; } = -1;

    public string Color { get; set; } = "#3B82F6";

    /// <summary>CIRCLE, JOYSTICK or RECT_ZONE (kept as a string so PC/Android JSON match exactly).</summary>
    public string Shape { get; set; } = ControlShapes.Circle;

    public bool Visible { get; set; } = true;

    public OverlayControlModel Clone() => new()
    {
        Id = Id,
        Label = Label,
        Sub = Sub,
        Nx = Nx,
        Ny = Ny,
        R = R,
        PhoneNx = PhoneNx,
        PhoneNy = PhoneNy,
        PhoneR = PhoneR,
        Color = Color,
        Shape = Shape,
        Visible = Visible
    };

    public void Normalize()
    {
        Id = string.IsNullOrWhiteSpace(Id) ? "btn" : Id.Trim();
        Label = Label ?? "";
        Sub = Sub ?? "";
        Nx = Math.Clamp(Nx, 0.0, 1.0);
        Ny = Math.Clamp(Ny, 0.0, 1.0);
        R = Math.Clamp(R, 0.02, 0.25);

        // Missing phone placement inherits the target (older layouts / newly added controls).
        PhoneNx = IsUnset(PhoneNx) ? Nx : Math.Clamp(PhoneNx, 0.0, 1.0);
        PhoneNy = IsUnset(PhoneNy) ? Ny : Math.Clamp(PhoneNy, 0.0, 1.0);
        PhoneR = IsUnset(PhoneR) ? R : Math.Clamp(PhoneR, 0.02, 0.25);

        if (!ControlShapes.IsValid(Shape)) Shape = ControlShapes.Circle;
        if (!IsValidHex(Color)) Color = "#3B82F6";
    }

    private static bool IsUnset(double value) => value < 0 || double.IsNaN(value);

    private static bool IsValidHex(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return false;
        var s = value.Trim();
        if (!s.StartsWith('#')) s = "#" + s;
        if (s.Length != 7) return false;
        for (int i = 1; i < s.Length; i++)
            if (!Uri.IsHexDigit(s[i])) return false;
        return true;
    }
}

public static class ControlShapes
{
    public const string Circle = "CIRCLE";
    public const string Joystick = "JOYSTICK";
    public const string RectZone = "RECT_ZONE";

    public static readonly string[] All = { Circle, Joystick, RectZone };

    public static bool IsValid(string? shape) =>
        shape == Circle || shape == Joystick || shape == RectZone;
}

public sealed class ControllerProfile
{
    public string Name { get; set; } = "New Profile";
    public List<OverlayControlModel> Controls { get; set; } = new();

    public ControllerProfile Clone() => new()
    {
        Name = Name,
        Controls = Controls.Select(c => c.Clone()).ToList()
    };

    public void Normalize()
    {
        Name = string.IsNullOrWhiteSpace(Name) ? "New Profile" : Name.Trim();
        Controls ??= new List<OverlayControlModel>();
        foreach (var c in Controls) c.Normalize();
    }
}

public sealed class LayoutDocument
{
    public int Version { get; set; } = 1;
    public int Rev { get; set; }
    public long UpdatedAt { get; set; }
    public string Active { get; set; } = "Wild Rift";
    public List<ControllerProfile> Profiles { get; set; } = new();

    public ControllerProfile? ActiveProfile =>
        Profiles.FirstOrDefault(p => p.Name == Active) ?? Profiles.FirstOrDefault();

    public LayoutDocument Clone() => new()
    {
        Version = Version,
        Rev = Rev,
        UpdatedAt = UpdatedAt,
        Active = Active,
        Profiles = Profiles.Select(p => p.Clone()).ToList()
    };

    /// <summary>Ensures the document always has at least one usable profile/control set.</summary>
    public void Normalize()
    {
        Version = Math.Max(1, Version);
        Rev = Math.Max(0, Rev);
        Profiles ??= new List<ControllerProfile>();
        if (Profiles.Count == 0)
        {
            Profiles.Add(new ControllerProfile { Name = "Wild Rift", Controls = DefaultLayouts.WildRiftControls() });
        }
        foreach (var p in Profiles) p.Normalize();
        if (string.IsNullOrWhiteSpace(Active) || Profiles.All(p => p.Name != Active))
            Active = Profiles[0].Name;
    }

    public static LayoutDocument CreateDefault()
    {
        var doc = new LayoutDocument
        {
            Active = "Wild Rift",
            Profiles =
            {
                new ControllerProfile
                {
                    Name = "Wild Rift",
                    Controls = DefaultLayouts.WildRiftControls()
                }
            }
        };
        doc.Normalize();
        return doc;
    }
}

public static class DefaultLayouts
{
    private static OverlayControlModel C(
        string id, string label, string sub, double nx, double ny, double r, string color,
        string shape = ControlShapes.Circle) => new()
    {
        Id = id,
        Label = label,
        Sub = sub,
        Nx = nx,
        Ny = ny,
        R = r,
        Color = color,
        Shape = shape,
        Visible = true
    };

    public static List<OverlayControlModel> WildRiftControls() => new()
    {
        // Left side: movement + minimap + shop
        C("move", "MOVE", "JOYSTICK", 0.145, 0.740, 0.165, "#06B6D4", ControlShapes.Joystick),
        C("minimap", "MINIMAP", "TAP / PAN", 0.105, 0.175, 0.135, "#334155", ControlShapes.RectZone),
        C("shop", "SHOP", "", 0.055, 0.430, 0.052, "#F59E0B"),

        // Bottom-center utilities
        C("recall", "B", "RECALL", 0.565, 0.895, 0.054, "#38BDF8"),
        C("boots", "BOOTS", "ACTIVE", 0.635, 0.895, 0.054, "#14B8A6"),

        // Summoner spells
        C("flash", "F", "FLASH", 0.710, 0.890, 0.056, "#FACC15"),
        C("spell2", "D", "SPELL", 0.738, 0.750, 0.056, "#FB923C"),

        // Ability arc
        C("q", "1", "Q", 0.788, 0.870, 0.068, "#3B82F6"),
        C("w", "2", "W", 0.808, 0.688, 0.068, "#3B82F6"),
        C("e", "3", "E", 0.875, 0.560, 0.068, "#3B82F6"),
        C("r", "ULT", "R", 0.942, 0.470, 0.070, "#A855F7"),

        // Attack + minion + turret + ward
        C("atk", "ATK", "", 0.908, 0.810, 0.095, "#F59E0B"),
        C("minion", "MIN", "", 0.832, 0.912, 0.048, "#10B981"),
        C("turret", "TUR", "", 0.952, 0.655, 0.048, "#F97316"),
        C("ward", "WARD", "", 0.952, 0.345, 0.048, "#EAB308")
    };
}
