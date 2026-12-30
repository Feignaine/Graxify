// Community lyrics sources, described by a JSON file (docs/extensions/API.md). An extension holds no code: only an
// address to ask and where the lyrics are in the reply. Graxify contacts nothing but the hosts listed in it.
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;
using System.Windows.Controls;

internal sealed class LyricsExtension
{
    public string Id, Name, Version, Author, Description, Url;
    public List<string> Hosts, Paths;
    public bool Enabled = true;

    public const int MaxManifest = 64 * 1024;
    private static readonly Regex Placeholder = new Regex(@"\{(title|artist|album|duration)\}");
    private static readonly Regex IdRule = new Regex(@"^[a-z0-9][a-z0-9._-]{1,63}\z");
    private static readonly Regex HostRule = new Regex(@"^(?=.{1,253}\z)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}\z");
    private static readonly Regex PrivateHost = new Regex(@"\.(local|localhost|internal|lan|home|arpa)\z");
    private static readonly Regex Address = new Regex(@"^https://([a-z0-9.-]+)/[^\s\\]*\z");

    // Throws when anything is missing or not allowed; the message names the field.
    public static LyricsExtension Parse(string raw)
    {
        if (raw.Length > MaxManifest) throw new FormatException("The file is too large");
        object data = Web.ParseJson(raw.TrimStart('\uFEFF'));
        LyricsExtension result = new LyricsExtension
        {
            Id = Field(data, "id", 100).ToLowerInvariant(),
            Name = Field(data, "name", 80),
            Version = Field(data, "version", 40),
            Author = Field(data, "author", 80),
            Description = Field(data, "description", 300),
            Hosts = Strings(Web.Child(data, "hosts")).Select(host => host.Trim().ToLowerInvariant()).Distinct().ToList()
        };
        Need(IdRule.IsMatch(result.Id), "id");
        Need(result.Name.Length > 0, "name");
        Need(result.Version.Length > 0, "version");
        Need(Strings(Web.Child(data, "capabilities")).SequenceEqual(new[] { "lyrics" }), "capabilities");
        Need(result.Hosts.Count > 0 && result.Hosts.Count <= 10
            && result.Hosts.All(host => HostRule.IsMatch(host) && !PrivateHost.IsMatch(host)), "hosts");
        object lyrics = Web.Child(data, "lyrics");
        result.Url = Field(lyrics, "url", MaxManifest);
        Match match = Address.Match(result.Url);
        Need(match.Success && result.Hosts.Contains(match.Groups[1].Value), "lyrics.url");
        Need(Placeholder.Replace(result.Url, "").IndexOfAny(new[] { '{', '}' }) < 0, "lyrics.url");
        result.Paths = Strings(Web.Child(lyrics, "paths"));
        Need(result.Paths.Count <= 10 && result.Paths.All(path => path.Trim().Length > 0), "lyrics.paths");
        return result;
    }

    private static void Need(bool ok, string what)
    {
        if (!ok) throw new FormatException(what);
    }

    private static string Field(object node, string name, int max)
    {
        string text = ((Web.Child(node, name) as string) ?? "").Trim();
        return text.Length > max ? text.Substring(0, max) : text;
    }

    private static List<string> Strings(object node)
    {
        object[] list = node as object[];
        return list == null ? new List<string>() : list.Select(item => Convert.ToString(item, CultureInfo.InvariantCulture) ?? "").ToList();
    }

    public string AddressFor(string title, string artist, string album, double duration)
    {
        return Placeholder.Replace(Url, delegate(Match match)
        {
            string name = match.Groups[1].Value;
            return Uri.EscapeDataString(name == "title" ? title : name == "artist" ? artist : name == "album" ? album
                : ((int)duration).ToString(CultureInfo.InvariantCulture));
        });
    }

    // All texts the reply has at Paths, in order. Without paths the reply itself is the lyrics.
    public List<string> Texts(string reply)
    {
        List<string> found = new List<string>();
        if (String.IsNullOrWhiteSpace(reply)) return found;
        if (Paths.Count == 0) found.Add(reply);
        object root = Paths.Count == 0 ? null : Web.ParseJson(reply);
        foreach (string path in Paths)
        {
            object node = root;
            foreach (string part in path.Split('.'))
            {
                object[] list = node as object[];
                int index;
                if (list == null) node = Web.Child(node, part);
                else node = Int32.TryParse(part, NumberStyles.None, CultureInfo.InvariantCulture, out index) && index < list.Length ? list[index] : null;
            }
            string text = node as string;
            if (!String.IsNullOrWhiteSpace(text)) found.Add(text);
        }
        return found;
    }

    public Dictionary<string, object> ToJson()
    {
        return new Dictionary<string, object>
        {
            { "id", Id }, { "name", Name }, { "version", Version }, { "author", Author }, { "description", Description },
            { "capabilities", new[] { "lyrics" } }, { "hosts", Hosts },
            { "lyrics", new Dictionary<string, object> { { "url", Url }, { "paths", Paths } } }
        };
    }
}

internal static class ExtensionRegistry
{
    private static readonly object gate = new object();
    private static string FilePath { get { return System.IO.Path.Combine(AppInfo.DataDirectory, "extensions.json"); } }

    public static List<LyricsExtension> List()
    {
        List<LyricsExtension> result = new List<LyricsExtension>();
        lock (gate)
        {
            try
            {
                if (!File.Exists(FilePath)) return result;
                foreach (object item in Web.Items(Web.ParseJson(File.ReadAllText(FilePath, Encoding.UTF8))))
                {
                    try
                    {
                        LyricsExtension extension = LyricsExtension.Parse(new JavaScriptSerializer().Serialize(Web.Child(item, "manifest")));
                        extension.Enabled = Object.Equals(Web.Child(item, "enabled"), true);
                        result.Add(extension);
                    }
                    catch (Exception) { }  // an entry that no longer passes the check is left out
                }
            }
            catch (Exception) { }
        }
        return result;
    }

    public static void Install(LyricsExtension extension)
    {
        Save(List().Where(item => item.Id != extension.Id).Concat(new[] { extension }));
    }

    public static void Enable(string id, bool enabled)
    {
        List<LyricsExtension> items = List();
        foreach (LyricsExtension item in items) if (item.Id == id) item.Enabled = enabled;
        Save(items);
    }

    public static void Remove(string id)
    {
        Save(List().Where(item => item.Id != id));
    }

    private static void Save(IEnumerable<LyricsExtension> items)
    {
        string text = new JavaScriptSerializer().Serialize(items.Select(item =>
            new Dictionary<string, object> { { "enabled", item.Enabled }, { "manifest", item.ToJson() } }).ToList());
        lock (gate)
        {
            Directory.CreateDirectory(AppInfo.DataDirectory);
            string temporary = FilePath + ".tmp";
            File.WriteAllText(temporary, text, new UTF8Encoding(false));
            if (File.Exists(FilePath)) File.Replace(temporary, FilePath, null);
            else File.Move(temporary, FilePath);
        }
        LyricsFinder.ForgetMissing();
    }

    // Asks every enabled extension; timed lyrics win, else the first plain ones. A broken extension is passed over.
    public static string FindLyrics(string title, string artist, string album, double duration)
    {
        if (String.IsNullOrWhiteSpace(title)) return null;
        string plain = null;
        foreach (LyricsExtension extension in List().Where(item => item.Enabled))
        {
            try
            {
                foreach (string text in extension.Texts(Fetch(extension.AddressFor(title, artist, album, duration))))
                {
                    Lyrics lyrics = Lyrics.Parse(text);
                    if (lyrics == null) continue;
                    if (lyrics.Synced) return text;
                    if (plain == null) plain = text;
                }
            }
            catch (Exception) { }
        }
        return plain;
    }

    // Redirects are not followed: they could lead to a host the user never agreed to.
    private static string Fetch(string url)
    {
        HttpWebRequest request = Web.Create(url, 12000);
        request.AllowAutoRedirect = false;
        request.AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate;
        using (HttpWebResponse response = (HttpWebResponse)request.GetResponse())
        {
            if (response.StatusCode != HttpStatusCode.OK) return "";
            using (Stream stream = response.GetResponseStream())
            using (MemoryStream result = new MemoryStream())
            {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = stream.Read(buffer, 0, buffer.Length)) > 0)
                {
                    result.Write(buffer, 0, read);
                    if (result.Length > 1024 * 1024)
                    {
                        request.Abort();
                        throw new IOException("The reply is too large.");
                    }
                }
                return Encoding.UTF8.GetString(result.ToArray());
            }
        }
    }
}

internal sealed partial class PlayerWindow
{
    private void AddExtensionSettings()
    {
        Button add = MakeSettingsAction(TL("extAdd"), false);
        add.Click += delegate { ChooseExtension(); };
        AddSettingsRow(TL("extTitle"), TL("extHint"), add);
        foreach (LyricsExtension item in ExtensionRegistry.List())
        {
            LyricsExtension extension = item;
            Button toggle = MakeSettingsAction(TL(extension.Enabled ? "extTurnOff" : "extTurnOn"), false);
            toggle.Click += delegate { ChangeExtensions(delegate { ExtensionRegistry.Enable(extension.Id, !extension.Enabled); }); };
            Button remove = MakeSettingsAction(TL("extRemove"), true);
            remove.Click += delegate { ChangeExtensions(delegate { ExtensionRegistry.Remove(extension.Id); }); };
            AddSettingsRow(extension.Name + "  " + extension.Version, String.Join(", ", extension.Hosts), MakeActionGroup(toggle, remove));
        }
    }

    private void ChangeExtensions(Action change)
    {
        try { change(); }
        catch (Exception ex) { ShowMessage(ex.Message); }
        RefreshSettings();
    }

    private void ChooseExtension()
    {
        Microsoft.Win32.OpenFileDialog dialog = new Microsoft.Win32.OpenFileDialog { Filter = "Graxify extension (*.json)|*.json" };
        if (dialog.ShowDialog(this) != true) return;
        LyricsExtension extension;
        try
        {
            if (new FileInfo(dialog.FileName).Length > LyricsExtension.MaxManifest) throw new FormatException("The file is too large");
            extension = LyricsExtension.Parse(File.ReadAllText(dialog.FileName, Encoding.UTF8));
        }
        catch (Exception ex)
        {
            ShowMessage(String.Format(TL("extInvalid"), ex.Message));
            return;
        }
        string[] about = { extension.Description, extension.Author, String.Format(TL("extAskText"), String.Join("\n", extension.Hosts)) };
        ShowDialog(String.Format(TL("extAsk"), extension.Name), String.Join("\n\n", about.Where(text => text.Length > 0)), null, TL("extAdd"), false,
            delegate { ChangeExtensions(delegate { ExtensionRegistry.Install(extension); }); });
    }
}
