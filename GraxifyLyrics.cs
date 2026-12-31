// Synced lyrics: an .lrc file next to the song, lyrics inside a FLAC file, or lrclib.net (a free, open lyrics database).
// The current line is lit and kept in the middle while the song plays; clicking a line jumps there.
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

internal sealed class LyricWord
{
    public double Time;   // seconds
    public string Text;
}

internal sealed class LyricLine
{
    public double Time;   // seconds; -1 for lyrics without times
    public string Text;
    public List<LyricWord> Words = new List<LyricWord>();
}

internal sealed class Lyrics
{
    public List<LyricLine> Lines = new List<LyricLine>();
    public bool Synced;
    public string Source = "";   // "file", "tags", "lrclib", "chosen"

    private static readonly Regex TimeTag = new Regex(@"\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]");
    private static readonly Regex WordTag = new Regex(@"<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>");
    private static readonly Regex InfoTag = new Regex(@"^\[(ar|ti|al|au|by|re|ve|length|offset|la|id|#)\s*:.*\]$", RegexOptions.IgnoreCase);

    private static double ParseStamp(Match match)
    {
        double seconds = Int32.Parse(match.Groups[1].Value, CultureInfo.InvariantCulture) * 60
            + Int32.Parse(match.Groups[2].Value, CultureInfo.InvariantCulture);
        if (match.Groups[3].Success)
        {
            string fraction = match.Groups[3].Value;
            seconds += Int32.Parse(fraction, CultureInfo.InvariantCulture) / Math.Pow(10, fraction.Length);
        }
        return seconds;
    }

    private static List<LyricWord> ParseWords(string rawWithoutLineTags, double lineTime, double offset)
    {
        List<LyricWord> words = new List<LyricWord>();
        MatchCollection matches = WordTag.Matches(rawWithoutLineTags);
        if (matches.Count == 0) return words;
        if (matches[0].Index > 0)
        {
            string lead = rawWithoutLineTags.Substring(0, matches[0].Index);
            if (!String.IsNullOrWhiteSpace(lead))
                words.Add(new LyricWord { Time = Math.Max(0, lineTime), Text = lead });
        }
        for (int i = 0; i < matches.Count; i++)
        {
            int start = matches[i].Index + matches[i].Length;
            int end = i + 1 < matches.Count ? matches[i + 1].Index : rawWithoutLineTags.Length;
            string piece = rawWithoutLineTags.Substring(start, end - start);
            if (piece.Length > 0)
                words.Add(new LyricWord { Time = Math.Max(0, ParseStamp(matches[i]) - offset), Text = piece });
        }
        return words;
    }

    // Timed LRC ("[01:02.50] words" or enhanced "<01:02.50>word"), or plain lines. Null when there is nothing to show.
    public static Lyrics Parse(string text)
    {
        if (String.IsNullOrWhiteSpace(text)) return null;
        Lyrics lyrics = new Lyrics();
        double offset = 0;
        Match offsetTag = Regex.Match(text, @"\[offset\s*:\s*([+-]?\d+)\]", RegexOptions.IgnoreCase);
        if (offsetTag.Success) offset = Int32.Parse(offsetTag.Groups[1].Value, CultureInfo.InvariantCulture) / 1000.0;
        List<string> plain = new List<string>();
        foreach (string raw in text.Replace("\r\n", "\n").Replace('\r', '\n').Split('\n'))
        {
            string line = raw.Trim();
            MatchCollection times = TimeTag.Matches(line);
            if (times.Count > 0 && times[0].Index == 0)
            {
                string withoutLineTags = TimeTag.Replace(line, "").Trim();
                string words = WordTag.Replace(withoutLineTags, "").Trim();
                foreach (Match time in times)
                {
                    double lineTime = Math.Max(0, ParseStamp(time) - offset);
                    lyrics.Lines.Add(new LyricLine
                    {
                        Time = lineTime,
                        Text = words,
                        Words = ParseWords(withoutLineTags, lineTime, offset)
                    });
                }
            }
            else if (!InfoTag.IsMatch(line))
            {
                plain.Add(line);
            }
        }
        if (lyrics.Lines.Count > 0)
        {
            lyrics.Synced = true;
            lyrics.Lines = lyrics.Lines.OrderBy(l => l.Time).ToList();
            // Trailing empty lines only mark the end of the song.
            while (lyrics.Lines.Count > 0 && lyrics.Lines[lyrics.Lines.Count - 1].Text.Length == 0) lyrics.Lines.RemoveAt(lyrics.Lines.Count - 1);
            return lyrics.Lines.Any(l => l.Text.Length > 0) ? lyrics : null;
        }
        while (plain.Count > 0 && plain[0].Length == 0) plain.RemoveAt(0);
        while (plain.Count > 0 && plain[plain.Count - 1].Length == 0) plain.RemoveAt(plain.Count - 1);
        if (plain.Count == 0) return null;
        foreach (string line in plain) lyrics.Lines.Add(new LyricLine { Time = -1, Text = line });
        return lyrics;
    }

    // The line being sung at this moment, or -1 before the first one.
    public int LineAt(double seconds)
    {
        if (!Synced) return -1;
        int low = 0, high = Lines.Count - 1, found = -1;
        while (low <= high)
        {
            int middle = (low + high) / 2;
            if (Lines[middle].Time <= seconds) { found = middle; low = middle + 1; }
            else high = middle - 1;
        }
        return found;
    }
}

// Where lyrics come from, and what was found or chosen before (kept in the "lyrics" folder of the settings).
internal static class LyricsFinder
{
    private static readonly string Folder = System.IO.Path.Combine(AppInfo.DataDirectory, "lyrics");
    private static readonly HashSet<string> missing = new HashSet<string>();

    public static string KeyOf(Track track)
    {
        if (!track.IsOnline && !track.Path.StartsWith(Track.ServerPrefix, StringComparison.Ordinal)) return "file:" + track.Path.ToLowerInvariant();
        return "song:" + Simple(track.ArtistMissing ? "" : track.Artist) + "|" + Simple(track.Title) + "|" + (int)Math.Round(track.DurationSeconds);
    }

    private static string Simple(string text)
    {
        return Regex.Replace((text ?? "").ToLowerInvariant(), @"[^\p{L}\p{N}]", "");
    }

    private static string FileOf(string key)
    {
        using (SHA1 sha = SHA1.Create())
        {
            byte[] hash = sha.ComputeHash(Encoding.UTF8.GetBytes(key));
            return System.IO.Path.Combine(Folder, BitConverter.ToString(hash).Replace("-", "").Substring(0, 24).ToLowerInvariant() + ".json");
        }
    }

    private static Dictionary<string, object> Saved(string key)
    {
        try
        {
            string file = FileOf(key);
            if (!File.Exists(file)) return new Dictionary<string, object>();
            Dictionary<string, object> data = new JavaScriptSerializer().DeserializeObject(File.ReadAllText(file, Encoding.UTF8)) as Dictionary<string, object>;
            return data ?? new Dictionary<string, object>();
        }
        catch (Exception)
        {
            return new Dictionary<string, object>();
        }
    }

    private static void Save(string key, Action<Dictionary<string, object>> change)
    {
        try
        {
            Dictionary<string, object> data = Saved(key);
            change(data);
            Directory.CreateDirectory(Folder);
            File.WriteAllText(FileOf(key), new JavaScriptSerializer().Serialize(data), new UTF8Encoding(false));
        }
        catch (Exception)
        {
            // Lyrics are found again next time.
        }
    }

    public static double Offset(Track track)
    {
        object value;
        return Saved(KeyOf(track)).TryGetValue("offset", out value) ? Convert.ToDouble(value, CultureInfo.InvariantCulture) : 0;
    }

    public static void SaveOffset(Track track, double seconds)
    {
        Save(KeyOf(track), delegate(Dictionary<string, object> data)
        {
            if (Math.Abs(seconds) < 0.001) data.Remove("offset");
            else data["offset"] = Math.Round(seconds, 2);
        });
    }

    public static List<string> LoadTranslation(Track track, string lang)
    {
        object raw;
        if (!Saved(KeyOf(track)).TryGetValue("trans_" + lang, out raw)) return null;
        object[] arr = raw as object[];
        if (arr == null) return null;
        return arr.Select(x => x as string ?? "").ToList();
    }

    public static void SaveTranslation(Track track, string lang, List<string> lines)
    {
        Save(KeyOf(track), delegate(Dictionary<string, object> data)
        {
            data["trans_" + lang] = lines;
        });
    }

    public static SongMeaning LoadMeaning(Track track)
    {
        object raw;
        if (!Saved(KeyOf(track)).TryGetValue("meaning", out raw)) return null;
        Dictionary<string, object> map = raw as Dictionary<string, object>;
        if (map == null) return null;
        return new SongMeaning
        {
            Title = Web.Text(map, "title"),
            Artist = Web.Text(map, "artist"),
            Description = Web.Text(map, "description"),
            Url = Web.Text(map, "url"),
            ReleaseDate = Web.Text(map, "releaseDate")
        };
    }

    public static void SaveMeaning(Track track, SongMeaning meaning)
    {
        if (meaning == null) return;
        Save(KeyOf(track), delegate(Dictionary<string, object> data)
        {
            data["meaning"] = new Dictionary<string, object>
            {
                { "title", meaning.Title ?? "" },
                { "artist", meaning.Artist ?? "" },
                { "description", meaning.Description ?? "" },
                { "url", meaning.Url ?? "" },
                { "releaseDate", meaning.ReleaseDate ?? "" }
            };
        });
    }

    // A file the user picked for this song; it wins over everything else.
    public static Lyrics Choose(Track track, string file)
    {
        Lyrics lyrics = Lyrics.Parse(ReadText(file));
        if (lyrics == null) return null;
        string text = ReadText(file);
        Save(KeyOf(track), delegate(Dictionary<string, object> data) { data["text"] = text; data["source"] = "chosen"; });
        lyrics.Source = "chosen";
        return lyrics;
    }

    // Runs in the background. refresh forgets what was found or chosen before.
    // Throws only when the connection kept it from finding anything.
    public static Lyrics Find(Track track, bool online, bool refresh)
    {
        string key = KeyOf(track);
        if (refresh)
        {
            Save(key, delegate(Dictionary<string, object> data) { data.Remove("text"); data.Remove("source"); });
            lock (missing) missing.Remove(key);
        }
        Dictionary<string, object> saved = Saved(key);
        object text, source;
        Lyrics kept = null;
        if (saved.TryGetValue("text", out text) && saved.TryGetValue("source", out source))
        {
            kept = Lyrics.Parse(text as string);
            if (kept != null) kept.Source = source as string ?? "";
        }
        if (kept != null && kept.Source == "chosen") return kept;

        Lyrics plain = null;
        if (!track.IsOnline && !track.Path.StartsWith(Track.ServerPrefix, StringComparison.Ordinal))
        {
            string side = System.IO.Path.ChangeExtension(track.Path, ".lrc");
            if (File.Exists(side))
            {
                Lyrics fromFile = Lyrics.Parse(ReadText(side));
                if (fromFile != null)
                {
                    fromFile.Source = "file";
                    return fromFile;
                }
            }
            string inside = null;
            try { if (track.Path.EndsWith(".flac", StringComparison.OrdinalIgnoreCase)) inside = TagReader.ReadFlacLyrics(track.Path); }
            catch (Exception) { }
            Lyrics fromTags = Lyrics.Parse(inside);
            if (fromTags != null)
            {
                fromTags.Source = "tags";
                if (fromTags.Synced) return fromTags;
                plain = fromTags;
            }
        }
        if (kept != null) return kept.Synced || plain == null ? kept : plain;
        if (!online || track.IsRadio) return plain;
        lock (missing) if (missing.Contains(key)) return plain;

        string artist = track.ArtistMissing ? "" : track.Artist, album = track.AlbumMissing ? "" : track.Album;
        string found = null, origin = "lrclib";
        Exception problem = null;
        try { found = LrcLib.Find(track.Title, artist, album, track.DurationSeconds); }
        catch (Exception ex) { problem = ex; }
        Lyrics fromWeb = Lyrics.Parse(found);
        if (fromWeb == null || !fromWeb.Synced)
        {
            string extra = ExtensionRegistry.FindLyrics(track.Title, artist, album, track.DurationSeconds);
            Lyrics fromExtension = Lyrics.Parse(extra);
            if (fromExtension != null && (fromExtension.Synced || fromWeb == null))
            {
                found = extra;
                fromWeb = fromExtension;
                origin = "extension";
            }
        }
        if (fromWeb == null && problem != null) System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(problem).Throw();
        if (fromWeb != null && (fromWeb.Synced || plain == null))
        {
            Save(key, delegate(Dictionary<string, object> data) { data["text"] = found; data["source"] = origin; });
            fromWeb.Source = origin;
            return fromWeb;
        }
        if (plain == null) lock (missing) missing.Add(key);
        return plain;
    }

    // A new or changed extension may know songs nobody had lyrics for.
    public static void ForgetMissing()
    {
        lock (missing) missing.Clear();
    }

    private static string ReadText(string file)
    {
        byte[] bytes = File.ReadAllBytes(file);
        try { return new UTF8Encoding(false, true).GetString(bytes).TrimStart('\uFEFF'); }
        catch (DecoderFallbackException) { return Encoding.Default.GetString(bytes); }
    }
}

// lrclib.net: it is sent the song's title, artist, album and length, nothing else.
internal static class LrcLib
{
    private const string Base = "https://lrclib.net/api";

    public static string Find(string title, string artist, string album, double duration)
    {
        if (String.IsNullOrWhiteSpace(title) || String.IsNullOrWhiteSpace(artist)) return null;
        int seconds = (int)Math.Round(duration);
        object exact = null;
        if (seconds > 0 && !String.IsNullOrWhiteSpace(album))
        {
            exact = Get(Base + "/get?track_name=" + Uri.EscapeDataString(title) + "&artist_name=" + Uri.EscapeDataString(artist)
                + "&album_name=" + Uri.EscapeDataString(album) + "&duration=" + seconds);
            string timed = Field(exact, "syncedLyrics");
            if (timed != null) return timed;
        }
        // Without "(feat. …)", "[Remastered]" and second artists, more songs are found.
        string simpleTitle = Regex.Replace(title, @"\s*[(\[](feat|ft|with|remaster|live|official|lyric|audio|explicit|from)[^)\]]*[)\]]", "", RegexOptions.IgnoreCase);
        simpleTitle = Regex.Replace(simpleTitle, @"\s+-\s+.*(remaster|version|mono|stereo).*$", "", RegexOptions.IgnoreCase).Trim();
        string firstArtist = Regex.Split(artist, @"\s*[;/]\s*|,\s+|\s+(?:feat\.?|ft\.?|&|x)\s+", RegexOptions.IgnoreCase)[0].Trim();
        object results = Get(Base + "/search?track_name=" + Uri.EscapeDataString(simpleTitle.Length > 0 ? simpleTitle : title)
            + "&artist_name=" + Uri.EscapeDataString(firstArtist.Length > 0 ? firstArtist : artist));
        List<object> list = Web.Items(results).ToList();
        Func<object, double> distance = delegate(object item)
        {
            return seconds <= 0 ? 0 : Math.Abs(Web.Number(item, "duration", 0) - seconds);
        };
        // Timed lyrics only fit the same recording, so the length has to match.
        object best = list.Where(item => Field(item, "syncedLyrics") != null && distance(item) <= 3).OrderBy(distance).FirstOrDefault();
        if (best != null) return Field(best, "syncedLyrics");
        string plain = Field(exact, "plainLyrics");
        if (plain != null) return plain;
        best = list.Where(item => Field(item, "plainLyrics") != null && distance(item) <= 10).OrderBy(distance).FirstOrDefault();
        return best == null ? null : Field(best, "plainLyrics");
    }

    private static string Field(object item, string name)
    {
        string text = Web.Text(item, name);
        return String.IsNullOrWhiteSpace(text) ? null : text;
    }

    private static object Get(string url)
    {
        try
        {
            return Web.ParseJson(Encoding.UTF8.GetString(Web.GetBytes(url, 12000, 4 * 1024 * 1024)));
        }
        catch (WebException ex)
        {
            HttpWebResponse response = ex.Response as HttpWebResponse;
            if (response != null && response.StatusCode == HttpStatusCode.NotFound) return null;
            throw;
        }
    }
}

internal static partial class TagReader
{
    // LYRICS / UNSYNCEDLYRICS / SYNCEDLYRICS from the Vorbis comments of a FLAC file.
    public static string ReadFlacLyrics(string path)
    {
        using (FileStream stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 8192))
        {
            byte[] id3 = new byte[10];
            long start = 0;
            if (ReadFull(stream, id3, 10) == 10 && id3[0] == 0x49 && id3[1] == 0x44 && id3[2] == 0x33)
            {
                int size = ((id3[6] & 0x7f) << 21) | ((id3[7] & 0x7f) << 14) | ((id3[8] & 0x7f) << 7) | (id3[9] & 0x7f);
                start = 10 + size + ((id3[5] & 0x10) != 0 ? 10 : 0);
            }
            stream.Position = start;
            byte[] magic = new byte[4];
            if (ReadFull(stream, magic, 4) < 4 || magic[0] != 0x66 || magic[1] != 0x4C || magic[2] != 0x61 || magic[3] != 0x43) return null;
            byte[] header = new byte[4];
            bool last = false;
            while (!last)
            {
                if (ReadFull(stream, header, 4) < 4) break;
                last = (header[0] & 0x80) != 0;
                int type = header[0] & 0x7f;
                int length = (header[1] << 16) | (header[2] << 8) | header[3];
                long dataStart = stream.Position;
                if (dataStart + length > stream.Length) break;
                if (type == 4 && length > 8 && length < 16 * 1024 * 1024)
                {
                    byte[] comment = new byte[length];
                    if (ReadFull(stream, comment, length) < length) return null;
                    Dictionary<string, List<string>> tags = new Dictionary<string, List<string>>(StringComparer.OrdinalIgnoreCase);
                    ParseVorbisComment(comment, tags);
                    foreach (string name in new[] { "SYNCEDLYRICS", "LYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS" })
                    {
                        List<string> values;
                        if (tags.TryGetValue(name, out values) && values.Count > 0 && !String.IsNullOrWhiteSpace(values[0])) return values[0];
                    }
                    return null;
                }
                stream.Position = dataStart + length;
            }
            return null;
        }
    }
}

internal static class LyricsTexts
{
    private static readonly Dictionary<string, string> English = new Dictionary<string, string>
    {
        { "lyricsButton", "Lyrics" }, { "lyricsTip", "Synced lyrics (Ctrl+L)" }, { "lyricsHeading", "LYRICS" },
        { "lyricsLoading", "Looking for lyrics…" }, { "lyricsNone", "No lyrics found for this song." },
        { "lyricsNoneHint", "Put an .lrc file with the same name next to the song, or choose one with “Choose file”." },
        { "lyricsNothing", "Play a song to see its lyrics." }, { "lyricsRadio", "Radio stations have no lyrics." },
        { "lyricsOffline", "Lyrics could not be looked up: no connection." },
        { "lyricsPlain", "These lyrics have no times, so they don't scroll by themselves." },
        { "lyricsSearchAgain", "↻ Search again" }, { "lyricsChoose", "Choose file…" }, { "lyricsClose", "✕" },
        { "lyricsEarlier", "−0.5 s" }, { "lyricsLater", "+0.5 s" }, { "lyricsOffset", "Timing {0}" },
        { "lyricsSourcefile", "From the .lrc file next to the song" }, { "lyricsSourcetags", "From the song's tags" },
        { "lyricsSourcelrclib", "From lrclib.net" }, { "lyricsSourcechosen", "From the file you chose" },
        { "lyricsOpenFilter", "Lyrics (*.lrc;*.txt)|*.lrc;*.txt" }, { "lyricsChooseFailed", "That file has no lyrics in it." },
        { "settingsLyricsOnline", "Find lyrics online" },
        { "lyricsOnlineTip", "When a song has no .lrc file or lyrics in its tags, they are looked up on lrclib.net (only the title, artist, album and length are sent)." },
        { "lyricsTranslate", "Translate" }, { "lyricsTranslating", "Translating…" },
        { "lyricsTranslateFailed", "Could not translate lyrics." },
        { "lyricsMeaning", "Meaning" }, { "lyricsMeaningLoading", "Loading song meaning from Genius…" },
        { "lyricsMeaningNone", "No song meaning found on Genius." }, { "lyricsMeaningSource", "From Genius" },
        { "lyricsOpenGenius", "Open on Genius" },
        { "settingsAmbiguousBlack", "AMOLED black background" },
        { "settingsAmbiguousBlackTip", "Use a pure black (#000000) background for the player and lyrics overlay." },
        { "settingsImmersiveLook", "Colours from the cover" },
        { "settingsImmersiveLookTip", "The colours of the song's cover light the whole window. Off: a quiet aurora." },
        { "extTitle", "Lyrics extensions" },
        { "extHint", "Extra lyrics sources made by the community, asked when lrclib.net has no synced lyrics. An extension is a .json file without any code in it." },
        { "extAdd", "Add" },
        { "extRemove", "Remove" },
        { "extTurnOn", "Turn on" },
        { "extTurnOff", "Turn off" },
        { "extInvalid", "This file is not a valid extension: {0}" },
        { "extAsk", "Add “{0}”?" },
        { "extAskText", "When you look for lyrics, the song's title, artist, album and length may be sent to:\n{0}\n\nOnly add extensions you trust." },
        { "lyricsSourceextension", "From an extension" }
    };

    private static readonly Dictionary<string, string> Indonesian = new Dictionary<string, string>
    {
        { "lyricsButton", "Lirik" }, { "lyricsTip", "Lirik sinkron (Ctrl+L)" }, { "lyricsHeading", "LIRIK" },
        { "lyricsLoading", "Mencari lirik…" }, { "lyricsNone", "Lirik untuk lagu ini tidak ditemukan." },
        { "lyricsNoneHint", "Taruh file .lrc dengan nama yang sama di samping lagunya, atau pilih file lewat “Pilih file”." },
        { "lyricsNothing", "Putar lagu untuk melihat liriknya." }, { "lyricsRadio", "Stasiun radio tidak punya lirik." },
        { "lyricsOffline", "Lirik tidak bisa dicari: tidak ada koneksi." },
        { "lyricsPlain", "Lirik ini tidak punya waktu, jadi tidak bergulir sendiri." },
        { "lyricsSearchAgain", "↻ Cari ulang" }, { "lyricsChoose", "Pilih file…" }, { "lyricsClose", "✕" },
        { "lyricsEarlier", "−0,5 dtk" }, { "lyricsLater", "+0,5 dtk" }, { "lyricsOffset", "Waktu {0}" },
        { "lyricsSourcefile", "Dari file .lrc di samping lagu" }, { "lyricsSourcetags", "Dari tag lagu" },
        { "lyricsSourcelrclib", "Dari lrclib.net" }, { "lyricsSourcechosen", "Dari file yang kamu pilih" },
        { "lyricsOpenFilter", "Lirik (*.lrc;*.txt)|*.lrc;*.txt" }, { "lyricsChooseFailed", "File itu tidak berisi lirik." },
        { "settingsLyricsOnline", "Cari lirik online" },
        { "lyricsOnlineTip", "Kalau lagu tidak punya file .lrc atau lirik di tagnya, lirik dicari di lrclib.net (yang dikirim hanya judul, artis, album, dan durasi)." },
        { "lyricsTranslate", "Terjemahkan" }, { "lyricsTranslating", "Menerjemahkan…" },
        { "lyricsTranslateFailed", "Gagal menerjemahkan lirik." },
        { "lyricsMeaning", "Arti lagu" }, { "lyricsMeaningLoading", "Memuat arti lagu dari Genius…" },
        { "lyricsMeaningNone", "Arti lagu tidak ditemukan di Genius." }, { "lyricsMeaningSource", "Dari Genius" },
        { "lyricsOpenGenius", "Buka di Genius" },
        { "settingsAmbiguousBlack", "Latar hitam AMOLED" },
        { "settingsAmbiguousBlackTip", "Gunakan latar hitam murni (#000000) untuk pemutar dan tampilan lirik." },
        { "settingsImmersiveLook", "Warna dari sampul" },
        { "settingsImmersiveLookTip", "Warna sampul lagu menerangi seluruh jendela. Mati: aurora yang tenang." },
        { "extTitle", "Ekstensi lirik" },
        { "extHint", "Sumber lirik tambahan buatan komunitas, dipakai kalau lrclib.net tidak punya lirik sinkron. Ekstensi berupa file .json tanpa kode di dalamnya." },
        { "extAdd", "Tambah" },
        { "extRemove", "Hapus" },
        { "extTurnOn", "Nyalakan" },
        { "extTurnOff", "Matikan" },
        { "extInvalid", "File ini bukan ekstensi yang valid: {0}" },
        { "extAsk", "Tambah “{0}”?" },
        { "extAskText", "Saat kamu mencari lirik, judul, artis, album, dan durasi lagu bisa dikirim ke:\n{0}\n\nTambahkan hanya ekstensi yang kamu percaya." },
        { "lyricsSourceextension", "Dari ekstensi" }
    };

    public static string Get(string language, string key)
    {
        string value;
        return (language == "en" ? English : Indonesian).TryGetValue(key, out value) ? value : key;
    }
}

internal sealed class SongMeaning
{
    public string Title = "";
    public string Artist = "";
    public string Description = "";
    public string Url = "";
    public string ReleaseDate = "";
}

internal static class LyricsExtras
{
    public static List<string> Translate(List<string> lines, string targetLang)
    {
        if (lines == null || lines.Count == 0) return new List<string>();
        List<string> output = new List<string>(new string[lines.Count]);
        int index = 0;
        while (index < lines.Count)
        {
            StringBuilder chunk = new StringBuilder();
            int start = index;
            while (index < lines.Count && (chunk.Length + lines[index].Length < 2400 || index == start))
            {
                if (chunk.Length > 0) chunk.Append('\n');
                chunk.Append(lines[index].Replace('\n', ' '));
                index++;
            }
            string url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl="
                + Uri.EscapeDataString(targetLang) + "&dt=t&q=" + Uri.EscapeDataString(chunk.ToString());
            string raw = Encoding.UTF8.GetString(Web.GetBytes(url, 12000, 2 * 1024 * 1024));
            object parsed = Web.ParseJson(raw);
            object[] top = parsed as object[];
            StringBuilder joined = new StringBuilder();
            if (top != null && top.Length > 0)
            {
                object[] segments = top[0] as object[];
                if (segments != null)
                {
                    foreach (object seg in segments)
                    {
                        object[] pair = seg as object[];
                        if (pair != null && pair.Length > 0 && pair[0] is string) joined.Append((string)pair[0]);
                    }
                }
            }
            string[] split = joined.ToString().Replace("\r\n", "\n").Split('\n');
            int count = index - start;
            for (int i = 0; i < count; i++)
                output[start + i] = i < split.Length ? split[i].Trim() : "";
        }
        return output;
    }

    public static SongMeaning FindGeniusMeaning(string title, string artist)
    {
        if (String.IsNullOrWhiteSpace(title)) return null;
        string cleanTitle = Regex.Replace(title, @"\s*[(\[](feat|ft|with|remaster|live|official|lyric|audio|explicit|from)[^)\]]*[)\]]", "", RegexOptions.IgnoreCase).Trim();
        string firstArtist = Regex.Split(artist ?? "", @"\s*[;/]\s*|,\s+|\s+(?:feat\.?|ft\.?|&|x)\s+", RegexOptions.IgnoreCase)[0].Trim();
        string query = (firstArtist + " " + cleanTitle).Trim();
        string searchUrl = "https://genius.com/api/search/multi?q=" + Uri.EscapeDataString(query);
        object searchJson = Web.ParseJson(Encoding.UTF8.GetString(Web.GetBytes(searchUrl, 12000, 4 * 1024 * 1024)));
        Dictionary<string, object> root = searchJson as Dictionary<string, object>;
        if (root == null || !root.ContainsKey("response")) return null;
        Dictionary<string, object> resp = root["response"] as Dictionary<string, object>;
        object[] sections = resp != null && resp.ContainsKey("sections") ? resp["sections"] as object[] : null;
        if (sections == null) return null;
        Dictionary<string, object> best = null;
        foreach (object secObj in sections)
        {
            Dictionary<string, object> sec = secObj as Dictionary<string, object>;
            if (sec == null || Web.Text(sec, "type") != "song") continue;
            object[] hits = sec.ContainsKey("hits") ? sec["hits"] as object[] : null;
            if (hits == null) continue;
            foreach (object hitObj in hits)
            {
                Dictionary<string, object> hit = hitObj as Dictionary<string, object>;
                Dictionary<string, object> result = hit != null && hit.ContainsKey("result") ? hit["result"] as Dictionary<string, object> : null;
                if (result == null) continue;
                best = result;
                break;
            }
            if (best != null) break;
        }
        if (best == null) return null;
        int songId = (int)Web.Number(best, "id", 0);
        if (songId <= 0) return null;
        string songUrl = "https://genius.com/api/songs/" + songId + "?text_format=plain";
        object songJson = Web.ParseJson(Encoding.UTF8.GetString(Web.GetBytes(songUrl, 12000, 4 * 1024 * 1024)));
        Dictionary<string, object> songRoot = songJson as Dictionary<string, object>;
        Dictionary<string, object> songResp = songRoot != null && songRoot.ContainsKey("response") ? songRoot["response"] as Dictionary<string, object> : null;
        Dictionary<string, object> song = songResp != null && songResp.ContainsKey("song") ? songResp["song"] as Dictionary<string, object> : null;
        if (song == null) return null;
        Dictionary<string, object> descObj = song.ContainsKey("description") ? song["description"] as Dictionary<string, object> : null;
        string description = descObj != null ? (Web.Text(descObj, "plain") ?? "").Trim() : "";
        if (description == "?") description = "";
        return new SongMeaning
        {
            Title = Web.Text(song, "title") ?? title,
            Artist = Web.Text(song, "artist_names") ?? artist,
            Description = description,
            Url = Web.Text(song, "url") ?? "",
            ReleaseDate = Web.Text(song, "release_date_for_display") ?? ""
        };
    }
}

internal sealed partial class PlayerWindow
{
    private Grid lyricsLayer;
    private Image lyricsBackdrop;
    private TextBlock lyricsTitle, lyricsArtist, lyricsMessage, lyricsSource, lyricsOffsetText;
    private ScrollViewer lyricsScroller;
    private StackPanel lyricsLines;
    private Button lyricsButton;
    private readonly DispatcherTimer lyricsTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(40) };
    private Lyrics lyrics;
    private Track lyricsTrack;
    private double lyricsOffset;
    private int lyricsCurrent = -2;
    private DateTime lyricsUserScroll = DateTime.MinValue;
    private bool lyricsOnline = true;
    private int lyricsRequest;
    private bool lyricsShowTranslation;
    private List<string> lyricsTranslation;
    private string lyricsTranslationLang = "";
    private bool lyricsTranslationLoading;
    private int lyricsTranslationRequest;
    private bool lyricsShowMeaning;
    private SongMeaning lyricsMeaning;
    private bool lyricsMeaningLoading;
    private int lyricsMeaningRequest;
    private Button lyricsTranslateButton, lyricsMeaningButton;
    private ScrollViewer lyricsMeaningScroller;
    private StackPanel lyricsMeaningPanel;
    private int lyricsCurrentWord = -2;

    private bool IsLyricsOpen { get { return lyricsLayer != null && lyricsLayer.Visibility == Visibility.Visible; } }

    private Image fullCoverImage;
    private TextBlock fullCoverNote, fullAlbum, fullTech;
    private Border fullBadgeHost;
    private Button fullFavoriteButton, fullShareButton;
    private ColumnDefinition fullSideColumn;

    // The player: covers the whole window above the transport bar, with the cover and song on the left and
    // the synced lyrics on the right (only the lyrics when the window is narrow).
    private void BuildLyricsLayer(Grid root)
    {
        lyricsLayer = new Grid { Visibility = Visibility.Collapsed, Background = MakeBrush("#131118"), ClipToBounds = true };
        Grid.SetRow(lyricsLayer, 0);
        Grid.SetRowSpan(lyricsLayer, 2);
        // Up behind the title bar and down behind the transport bar, which floats over it.
        lyricsLayer.Margin = new Thickness(0, -TitleBarHeight, 0, 0);
        Grid.SetColumn(lyricsLayer, 0);
        Grid.SetColumnSpan(lyricsLayer, 3);
        root.Children.Add(lyricsLayer);

        lyricsBackdrop = new Image { Stretch = Stretch.UniformToFill, Opacity = 0.28, Effect = new BlurEffect { Radius = 70, KernelType = KernelType.Gaussian } };
        lyricsBackdrop.Margin = new Thickness(-80);
        lyricsLayer.Children.Add(lyricsBackdrop);
        lyricsScrim = new Border { Background = new LinearGradientBrush(Color.FromArgb(0x60, 0x11, 0x0E, 0x1B), Color.FromArgb(0xE8, 0x11, 0x0E, 0x1B), 90) };
        lyricsLayer.Children.Add(lyricsScrim);
        ApplyAppearanceMode();

        Grid split = new Grid { Margin = new Thickness(0, TitleBarHeight, 0, TransportHeight) };
        fullSideColumn = new ColumnDefinition { Width = new GridLength(440) };
        split.ColumnDefinitions.Add(fullSideColumn);
        split.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        lyricsLayer.Children.Add(split);
        split.Children.Add(BuildPlayerSide());
        lyricsLayer.SizeChanged += delegate
        {
            fullSideColumn.Width = new GridLength(lyricsLayer.ActualWidth < 900 ? 0 : lyricsLayer.ActualWidth > 1500 ? 520 : 440);
        };

        Grid layout = new Grid { Margin = new Thickness(34, 24, 34, 12) };
        Grid.SetColumn(layout, 1);
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        layout.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        split.Children.Add(layout);

        Grid header = new Grid { Margin = new Thickness(0, 0, 0, 10) };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        layout.Children.Add(header);
        StackPanel names = new StackPanel();
        TextBlock heading = MakeText(TL("lyricsHeading"), 10, "#9A8CD8", FontWeights.Bold);
        heading.Tag = "lyricsHeading";
        names.Children.Add(heading);
        header.Children.Add(names);
        StackPanel headerActions = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Top };
        Grid.SetColumn(headerActions, 1);
        header.Children.Add(headerActions);
        lyricsTranslateButton = LyricsTool("lyricsTranslate", delegate { ToggleLyricsTranslation(); });
        lyricsMeaningButton = LyricsTool("lyricsMeaning", delegate { ToggleLyricsMeaning(); });
        headerActions.Children.Add(lyricsTranslateButton);
        headerActions.Children.Add(lyricsMeaningButton);
        Button close = MakeButton(TL("lyricsClose"), "Transparent", "#B0ADB9", new Thickness(12, 6, 12, 6));
        close.FontSize = 15;
        close.Margin = new Thickness(6, 0, 0, 0);
        close.VerticalAlignment = VerticalAlignment.Center;
        close.Click += delegate { ToggleLyrics(); };
        headerActions.Children.Add(close);

        lyricsScroller = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Hidden, Focusable = false };
        // Lines fade out at the top and bottom edges instead of being cut off.
        GradientStopCollection fade = new GradientStopCollection();
        fade.Add(new GradientStop(Colors.Transparent, 0));
        fade.Add(new GradientStop(Colors.Black, 0.12));
        fade.Add(new GradientStop(Colors.Black, 0.85));
        fade.Add(new GradientStop(Colors.Transparent, 1));
        lyricsScroller.OpacityMask = new LinearGradientBrush(fade, 90);
        Grid.SetRow(lyricsScroller, 1);
        layout.Children.Add(lyricsScroller);
        lyricsLines = new StackPanel();
        lyricsScroller.Content = lyricsLines;
        lyricsScroller.PreviewMouseWheel += delegate { lyricsUserScroll = DateTime.Now; };
        lyricsScroller.PreviewMouseDown += delegate { lyricsUserScroll = DateTime.Now; };
        lyricsMessage = MakeText("", 14, "#8E8C97", null);
        lyricsMessage.TextWrapping = TextWrapping.Wrap;
        lyricsMessage.TextAlignment = TextAlignment.Center;
        lyricsMessage.HorizontalAlignment = HorizontalAlignment.Center;
        lyricsMessage.VerticalAlignment = VerticalAlignment.Center;
        lyricsMessage.MaxWidth = 460;
        Grid.SetRow(lyricsMessage, 1);
        layout.Children.Add(lyricsMessage);

        lyricsMeaningScroller = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto, Visibility = Visibility.Collapsed, Focusable = false };
        lyricsMeaningPanel = new StackPanel { Margin = new Thickness(0, 12, 12, 24), MaxWidth = 640, HorizontalAlignment = HorizontalAlignment.Left };
        lyricsMeaningScroller.Content = lyricsMeaningPanel;
        Grid.SetRow(lyricsMeaningScroller, 1);
        layout.Children.Add(lyricsMeaningScroller);

        Grid footer = new Grid { Margin = new Thickness(0, 8, 0, 0) };
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetRow(footer, 2);
        layout.Children.Add(footer);
        lyricsSource = MakeText("", 10.5, "#73717D", null);
        lyricsSource.VerticalAlignment = VerticalAlignment.Center;
        lyricsSource.TextTrimming = TextTrimming.CharacterEllipsis;
        footer.Children.Add(lyricsSource);
        StackPanel tools = new StackPanel { Orientation = Orientation.Horizontal };
        Grid.SetColumn(tools, 1);
        footer.Children.Add(tools);
        Button earlier = LyricsTool("lyricsEarlier", delegate { ShiftLyrics(-0.5); });
        lyricsOffsetText = MakeText("", 10.5, "#8E8C97", null);
        lyricsOffsetText.VerticalAlignment = VerticalAlignment.Center;
        lyricsOffsetText.Margin = new Thickness(6, 0, 6, 0);
        Button later = LyricsTool("lyricsLater", delegate { ShiftLyrics(0.5); });
        tools.Children.Add(earlier);
        tools.Children.Add(lyricsOffsetText);
        tools.Children.Add(later);
        tools.Children.Add(LyricsTool("lyricsSearchAgain", delegate { LoadLyrics(true); }));
        tools.Children.Add(LyricsTool("lyricsChoose", delegate { ChooseLyricsFile(); }));

        lyricsTimer.Tick += delegate { TickLyrics(); };
    }

    private FrameworkElement BuildPlayerSide()
    {
        StackPanel side = new StackPanel { Margin = new Thickness(48, 40, 16, 20), VerticalAlignment = VerticalAlignment.Center };
        Grid art = new Grid { MaxWidth = 380, MaxHeight = 380, HorizontalAlignment = HorizontalAlignment.Left };
        Border frame = new Border
        {
            CornerRadius = new CornerRadius(14),
            Background = new LinearGradientBrush((Color)ColorConverter.ConvertFromString("#2A3050"), (Color)ColorConverter.ConvertFromString("#37304D"), 35),
            Effect = new DropShadowEffect { BlurRadius = 40, ShadowDepth = 10, Opacity = 0.55, Color = Colors.Black }
        };
        art.Children.Add(frame);
        fullCoverNote = MakeText("♫", 64, "#EBE8FA", null);
        fullCoverNote.HorizontalAlignment = HorizontalAlignment.Center;
        fullCoverNote.VerticalAlignment = VerticalAlignment.Center;
        art.Children.Add(fullCoverNote);
        fullCoverImage = new Image { Stretch = Stretch.UniformToFill };
        RenderOptions.SetBitmapScalingMode(fullCoverImage, BitmapScalingMode.HighQuality);
        art.Children.Add(fullCoverImage);
        // Square, as wide as the column allows.
        art.SizeChanged += delegate
        {
            fullCoverImage.Clip = new RectangleGeometry(new Rect(0, 0, art.ActualWidth, art.ActualHeight), 14, 14);
        };
        side.SizeChanged += delegate
        {
            double size = Math.Max(160, Math.Min(380, Math.Min(side.ActualWidth, lyricsLayer.ActualHeight - 404)));
            art.Width = size;
            art.Height = size;
        };
        side.Children.Add(art);

        lyricsTitle = MakeText("", 26, "#F5F4FB", FontWeights.Bold);
        lyricsTitle.Margin = new Thickness(0, 26, 0, 0);
        lyricsTitle.TextWrapping = TextWrapping.Wrap;
        lyricsTitle.MaxHeight = 72;
        side.Children.Add(lyricsTitle);
        lyricsArtist = MakeText("", 15, "#C8C3DA", null);
        lyricsArtist.Margin = new Thickness(0, 6, 0, 0);
        lyricsArtist.TextTrimming = TextTrimming.CharacterEllipsis;
        side.Children.Add(lyricsArtist);
        fullAlbum = MakeText("", 12, "#8F8B9E", null);
        fullAlbum.Margin = new Thickness(0, 4, 0, 0);
        fullAlbum.TextTrimming = TextTrimming.CharacterEllipsis;
        side.Children.Add(fullAlbum);

        StackPanel quality = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 14, 0, 0) };
        fullBadgeHost = new Border { Margin = new Thickness(0, 0, 10, 0), VerticalAlignment = VerticalAlignment.Center };
        quality.Children.Add(fullBadgeHost);
        fullTech = MakeText("", 11, "#A29EB6", null);
        fullTech.VerticalAlignment = VerticalAlignment.Center;
        fullTech.TextTrimming = TextTrimming.CharacterEllipsis;
        quality.Children.Add(fullTech);
        side.Children.Add(quality);

        StackPanel actions = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 18, 0, 0) };
        fullFavoriteButton = MakeButton("", "#22FFFFFF", "#E9E9EC", new Thickness(14, 7, 14, 7));
        fullFavoriteButton.Click += delegate(object sender, RoutedEventArgs args) { ToggleFavorite(sender, args); UpdateFullPlayer(); };
        fullShareButton = MakeButton("", "#22FFFFFF", "#E9E9EC", new Thickness(14, 7, 14, 7));
        fullShareButton.Margin = new Thickness(8, 0, 0, 0);
        fullShareButton.Click += delegate { ShareNowPlaying(); };
        actions.Children.Add(fullFavoriteButton);
        actions.Children.Add(fullShareButton);
        side.Children.Add(actions);
        return side;
    }

    // Keeps the player's left side in step with the song (called with the now-playing panel).
    private void UpdateFullPlayer()
    {
        if (fullFavoriteButton == null) return;
        Track track = currentTrack;
        lyricsTitle.Text = track == null ? T("nothingPlaying") : track.Title;
        lyricsArtist.Text = track == null ? "" : track.Artist;
        fullAlbum.Text = track == null ? "" : track.Year > 0 ? track.Album + " (" + track.Year + ")" : track.Album;
        fullTech.Text = track == null ? "" : DescribeFormat(track);
        fullBadgeHost.Child = QualityBadge(track, 10);
        fullBadgeHost.Visibility = fullBadgeHost.Child == null ? Visibility.Collapsed : Visibility.Visible;
        bool favorite = track != null && favorites.Contains(track.Path);
        fullFavoriteButton.Content = T(favorite ? "inFavorites" : "addFavorite");
        fullFavoriteButton.Visibility = track == null || track.IsRadio ? Visibility.Collapsed : Visibility.Visible;
        fullShareButton.Content = "↗  " + TH("share");
        fullShareButton.ToolTip = TH("shareTip");
        fullShareButton.Visibility = track == null ? Visibility.Collapsed : Visibility.Visible;
    }

    private void ShowFullCover(BitmapSource image)
    {
        if (fullCoverImage == null) return;
        fullCoverImage.Source = image;
        fullCoverNote.Visibility = image == null ? Visibility.Visible : Visibility.Collapsed;
    }

    private Button LyricsTool(string key, Action click)
    {
        Button button = MakeButton(TL(key), "#22FFFFFF", "#CAC9D1", new Thickness(10, 5, 10, 5));
        button.FontSize = 11;
        button.Margin = new Thickness(6, 0, 0, 0);
        button.Tag = key;
        button.Click += delegate { click(); };
        return button;
    }

    private string TL(string key)
    {
        return LyricsTexts.Get(language, key);
    }

    private void ToggleLyrics()
    {
        if (spotifyOn && !IsLyricsOpen)
        {
            // Spotify shows its own song and lyrics.
            if (!IsSpotifyMode) SetLibraryMode("Spotify");
            return;
        }
        if (IsLyricsOpen)
        {
            lyricsLayer.Visibility = Visibility.Collapsed;
            lyricsTimer.Stop();
        }
        else
        {
            if (IsRecapOpen) HideRecap();
            lyricsLayer.Visibility = Visibility.Visible;
            UpdateFullPlayer();
            if (lyricsTrack != currentTrack || lyrics == null) LoadLyrics(false);
            else ShowLyrics(lyrics);
            lyricsTimer.Start();
        }
        if (lyricsButton != null) SetToggleColor(lyricsButton, IsLyricsOpen);
    }

    // Called when a song starts; the lyrics are only looked up while they are on screen.
    private void LyricsTrackChanged()
    {
        if (IsLyricsOpen && currentTrack != lyricsTrack) LoadLyrics(false);
    }

    private void LoadLyrics(bool refresh)
    {
        Track track = currentTrack;
        lyricsTrack = track;
        lyrics = null;
        lyricsLines.Children.Clear();
        lyricsCurrent = -2;
        lyricsCurrentWord = -2;
        lyricsTranslation = null;
        lyricsTranslationLang = "";
        lyricsTranslationLoading = false;
        lyricsTranslationRequest++;
        lyricsMeaning = null;
        lyricsMeaningLoading = false;
        lyricsMeaningRequest++;
        if (lyricsShowMeaning) { lyricsShowMeaning = false; UpdateLyricsModeVisibility(); }
        UpdateLyricsExtraButtons();
        lyricsTitle.Text = track == null ? "" : track.Title;
        lyricsArtist.Text = track == null ? "" : track.Artist;
        lyricsSource.Text = "";
        lyricsOffset = 0;
        UpdateLyricsOffsetText();
        if (track == null)
        {
            ShowLyricsMessage(TL("lyricsNothing"));
            return;
        }
        if (track.IsRadio)
        {
            ShowLyricsMessage(TL("lyricsRadio"));
            return;
        }
        ShowLyricsMessage(TL("lyricsLoading"));
        int request = ++lyricsRequest;
        bool online = lyricsOnline;
        RunInBackground(delegate
            {
                double offset = LyricsFinder.Offset(track);
                return Tuple.Create(LyricsFinder.Find(track, online, refresh), offset);
            },
            delegate(Tuple<Lyrics, double> found)
            {
                if (request != lyricsRequest) return;
                lyricsOffset = found.Item2;
                UpdateLyricsOffsetText();
                if (found.Item1 == null) ShowLyricsMessage(TL("lyricsNone") + "\n\n" + TL("lyricsNoneHint"));
                else
                {
                    ShowLyrics(found.Item1);
                    if (lyricsShowTranslation) LoadLyricsTranslation();
                }
            },
            delegate(Exception error)
            {
                if (request != lyricsRequest) return;
                ShowLyricsMessage(error is WebException || error is IOException ? TL("lyricsOffline") : error.Message);
            });
    }

    private void ShowLyricsMessage(string message)
    {
        lyricsLines.Children.Clear();
        lyricsMessage.Text = message;
        lyricsMessage.Visibility = Visibility.Visible;
    }

    private bool LyricsMatchCurrentTrack()
    {
        if (currentTrack == null || lyricsTrack == null) return false;
        if (Object.ReferenceEquals(currentTrack, lyricsTrack)) return true;
        try
        {
            return String.Equals(LyricsFinder.KeyOf(currentTrack), LyricsFinder.KeyOf(lyricsTrack), StringComparison.Ordinal);
        }
        catch (Exception)
        {
            return false;
        }
    }

    private void ShowLyrics(Lyrics found)
    {
        lyrics = found;
        lyricsMessage.Visibility = Visibility.Collapsed;
        lyricsLines.Children.Clear();
        lyricsCurrent = -2;
        lyricsCurrentWord = -2;
        bool showTrans = lyricsShowTranslation && lyricsTranslation != null && lyricsTranslationLang == language && lyricsTranslation.Count == found.Lines.Count;
        // Room above and below, so the first and last lines can sit in the middle too.
        lyricsLines.Children.Add(new Border { Height = Math.Max(40, lyricsScroller.ActualHeight / 2 - 30) });
        for (int i = 0; i < found.Lines.Count; i++)
        {
            LyricLine line = found.Lines[i];
            StackPanel container = new StackPanel { Margin = new Thickness(0, found.Synced ? 9 : 4, 0, found.Synced ? 9 : 4), Tag = line };
            TextBlock text = MakeText(line.Text.Length == 0 ? "♪" : line.Text, found.Synced ? 24 : 19,
                found.Synced ? "#62606A" : "#CAC9D1", found.Synced ? FontWeights.Bold : FontWeights.Normal);
            text.TextWrapping = TextWrapping.Wrap;
            text.Tag = line;
            if (found.Synced)
            {
                container.Cursor = Cursors.Hand;
                container.PreviewMouseLeftButtonUp += delegate(object sender, MouseButtonEventArgs args)
                {
                    if (args.ChangedButton != MouseButton.Left) return;
                    LyricLine clicked = (LyricLine)((FrameworkElement)sender).Tag;
                    if (engine.IsActive && LyricsMatchCurrentTrack())
                    {
                        double target = Math.Max(0, clicked.Time - lyricsOffset);
                        engine.Seek(TimeSpan.FromSeconds(target));
                        // Reflect the pending seek immediately. The audio source accepts the
                        // request on its next read, while the normal progress timer runs later.
                        if (seekSlider != null)
                        {
                            seekSlider.Value = Math.Min(target, seekSlider.Maximum);
                            elapsedText.Text = FormatTime(target);
                        }
                        lyricsUserScroll = DateTime.MinValue;
                        args.Handled = true;
                    }
                };
            }
            container.Children.Add(text);
            if (showTrans && !String.IsNullOrWhiteSpace(lyricsTranslation[i]) && !String.Equals(lyricsTranslation[i].Trim(), line.Text.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                TextBlock trans = MakeText(lyricsTranslation[i], found.Synced ? 14.5 : 13.5, "#8E8A9E", FontWeights.Normal);
                trans.TextWrapping = TextWrapping.Wrap;
                trans.Margin = new Thickness(0, 2, 0, 0);
                container.Children.Add(trans);
            }
            lyricsLines.Children.Add(container);
        }
        lyricsLines.Children.Add(new Border { Height = Math.Max(40, lyricsScroller.ActualHeight / 2) });
        string source = TL("lyricsSource" + found.Source);
        lyricsSource.Text = (source.StartsWith("lyricsSource") ? "" : source) + (found.Synced ? "" : (source.StartsWith("lyricsSource") ? "" : " · ") + TL("lyricsPlain"));
        lyricsScroller.ScrollToVerticalOffset(0);
        UpdateLyricsModeVisibility();
        UpdateLyricsExtraButtons();
    }

    private void TickLyrics()
    {
        if (!IsLyricsOpen) return;
        if (lyricsBackdrop.Source != coverImage.Source) lyricsBackdrop.Source = coverImage.Visibility == Visibility.Visible ? coverImage.Source : null;
        if (lyricsShowMeaning) return;
        if (lyrics == null || !lyrics.Synced || !LyricsMatchCurrentTrack()) return;
        // A little ahead, so a line lights up as it starts to be sung rather than just after.
        double position = engine.Position.TotalSeconds + lyricsOffset + 0.15;
        int index = lyrics.LineAt(position);
        int activeWord = -1;
        if (index >= 0 && index < lyrics.Lines.Count && lyrics.Lines[index].Words.Count > 0)
        {
            List<LyricWord> ws = lyrics.Lines[index].Words;
            for (int w = 0; w < ws.Count; w++)
                if (ws[w].Time <= position) activeWord = w;
        }
        if (index != lyricsCurrent)
        {
            for (int i = 1; i < lyricsLines.Children.Count - 1; i++)
            {
                StackPanel container = lyricsLines.Children[i] as StackPanel;
                if (container == null || container.Children.Count == 0) continue;
                TextBlock text = container.Children[0] as TextBlock;
                if (text == null) continue;
                int line = i - 1;
                if (line != index && text.Inlines.Count > 1)
                {
                    text.Inlines.Clear();
                    text.Text = lyrics.Lines[line].Text.Length == 0 ? "♪" : lyrics.Lines[line].Text;
                }
                text.Foreground = MakeBrush(line == index ? "#F5F4FB" : line < index ? "#807D8A" : "#62606A");
            }
            lyricsCurrent = index;
            lyricsCurrentWord = -2;
        }
        if (index >= 0 && index < lyrics.Lines.Count && lyrics.Lines[index].Words.Count > 0 && activeWord != lyricsCurrentWord)
        {
            StackPanel container = lyricsLines.Children[index + 1] as StackPanel;
            if (container != null && container.Children.Count > 0)
            {
                TextBlock text = container.Children[0] as TextBlock;
                if (text != null)
                {
                    text.Inlines.Clear();
                    List<LyricWord> ws = lyrics.Lines[index].Words;
                    for (int w = 0; w < ws.Count; w++)
                    {
                        System.Windows.Documents.Run run = new System.Windows.Documents.Run(ws[w].Text);
                        if (w == activeWord)
                            run.Foreground = MakeBrush("#C7BAFF");
                        else if (w < activeWord)
                            run.Foreground = MakeBrush("#F5F4FB");
                        else
                            run.Foreground = MakeBrush("#787488");
                        text.Inlines.Add(run);
                    }
                }
            }
            lyricsCurrentWord = activeWord;
        }
        if ((DateTime.Now - lyricsUserScroll).TotalSeconds < 4) return;
        FrameworkElement target = index >= 0 ? (FrameworkElement)lyricsLines.Children[index + 1] : null;
        double goal = 0;
        if (target != null && target.ActualHeight > 0)
        {
            Point top = target.TranslatePoint(new Point(0, 0), lyricsLines);
            goal = top.Y + target.ActualHeight / 2 - lyricsScroller.ViewportHeight * 0.42;
        }
        goal = Math.Max(0, Math.Min(goal, lyricsScroller.ScrollableHeight));
        double now = lyricsScroller.VerticalOffset;
        if (Math.Abs(goal - now) > 0.5) lyricsScroller.ScrollToVerticalOffset(now + (goal - now) * 0.16);
    }

    private void UpdateLyricsModeVisibility()
    {
        if (lyricsScroller == null || lyricsMeaningScroller == null) return;
        lyricsMeaningScroller.Visibility = lyricsShowMeaning ? Visibility.Visible : Visibility.Collapsed;
        lyricsScroller.Visibility = lyricsShowMeaning ? Visibility.Collapsed : Visibility.Visible;
        if (lyricsShowMeaning) lyricsMessage.Visibility = Visibility.Collapsed;
        else if (lyrics == null) lyricsMessage.Visibility = Visibility.Visible;
    }

    private void UpdateLyricsExtraButtons()
    {
        if (lyricsTranslateButton != null) SetToggleColor(lyricsTranslateButton, lyricsShowTranslation);
        if (lyricsMeaningButton != null) SetToggleColor(lyricsMeaningButton, lyricsShowMeaning);
    }

    private void ToggleLyricsTranslation()
    {
        lyricsShowTranslation = !lyricsShowTranslation;
        if (lyricsShowMeaning && lyricsShowTranslation)
        {
            lyricsShowMeaning = false;
            UpdateLyricsModeVisibility();
        }
        UpdateLyricsExtraButtons();
        if (!lyricsShowTranslation)
        {
            if (lyrics != null) ShowLyrics(lyrics);
            return;
        }
        LoadLyricsTranslation();
    }

    private void LoadLyricsTranslation()
    {
        Track track = lyricsTrack;
        Lyrics current = lyrics;
        if (track == null || current == null || current.Lines.Count == 0) return;
        string targetLang = language == "id" ? "id" : "en";
        if (lyricsTranslation != null && lyricsTranslationLang == targetLang && lyricsTranslation.Count == current.Lines.Count)
        {
            ShowLyrics(current);
            return;
        }
        if (lyricsTranslationLoading) return;
        lyricsTranslationLoading = true;
        int req = ++lyricsTranslationRequest;
        lyricsSource.Text = TL("lyricsTranslating");
        List<string> linesToTranslate = current.Lines.Select(l => l.Text).ToList();
        RunInBackground(delegate
            {
                List<string> cached = LyricsFinder.LoadTranslation(track, targetLang);
                if (cached != null && cached.Count == linesToTranslate.Count) return cached;
                List<string> translated = LyricsExtras.Translate(linesToTranslate, targetLang);
                if (translated != null && translated.Count == linesToTranslate.Count)
                    LyricsFinder.SaveTranslation(track, targetLang, translated);
                return translated;
            },
            delegate(List<string> translated)
            {
                if (req != lyricsTranslationRequest) return;
                lyricsTranslationLoading = false;
                if (translated != null && translated.Count == current.Lines.Count)
                {
                    lyricsTranslation = translated;
                    lyricsTranslationLang = targetLang;
                    if (lyricsShowTranslation) ShowLyrics(current);
                }
                else
                {
                    lyricsSource.Text = TL("lyricsTranslateFailed");
                }
            },
            delegate(Exception error)
            {
                if (req != lyricsTranslationRequest) return;
                lyricsTranslationLoading = false;
                lyricsShowTranslation = false;
                UpdateLyricsExtraButtons();
                lyricsSource.Text = TL("lyricsTranslateFailed");
            });
    }

    private void ToggleLyricsMeaning()
    {
        lyricsShowMeaning = !lyricsShowMeaning;
        UpdateLyricsModeVisibility();
        UpdateLyricsExtraButtons();
        if (!lyricsShowMeaning) return;
        RenderLyricsMeaning();
    }

    private void RenderLyricsMeaning()
    {
        lyricsMeaningPanel.Children.Clear();
        Track track = lyricsTrack ?? currentTrack;
        if (track == null)
        {
            lyricsMeaningPanel.Children.Add(MakeText(TL("lyricsNothing"), 14, "#8E8C97", null));
            return;
        }
        if (lyricsMeaning != null)
        {
            ShowMeaningData(lyricsMeaning);
            return;
        }
        if (lyricsMeaningLoading)
        {
            lyricsMeaningPanel.Children.Add(MakeText(TL("lyricsMeaningLoading"), 14, "#8E8C97", null));
            return;
        }
        lyricsMeaningLoading = true;
        int req = ++lyricsMeaningRequest;
        lyricsMeaningPanel.Children.Add(MakeText(TL("lyricsMeaningLoading"), 14, "#8E8C97", null));
        RunInBackground(delegate
            {
                SongMeaning cached = LyricsFinder.LoadMeaning(track);
                if (cached != null && !String.IsNullOrWhiteSpace(cached.Url)) return cached;
                SongMeaning fetched = LyricsExtras.FindGeniusMeaning(track.Title, track.ArtistMissing ? "" : track.Artist);
                if (fetched != null) LyricsFinder.SaveMeaning(track, fetched);
                return fetched;
            },
            delegate(SongMeaning found)
            {
                if (req != lyricsMeaningRequest) return;
                lyricsMeaningLoading = false;
                lyricsMeaning = found;
                if (lyricsShowMeaning) ShowMeaningData(found);
            },
            delegate(Exception error)
            {
                if (req != lyricsMeaningRequest) return;
                lyricsMeaningLoading = false;
                if (lyricsShowMeaning) ShowMeaningData(null);
            });
    }

    private void ShowMeaningData(SongMeaning found)
    {
        lyricsMeaningPanel.Children.Clear();
        if (found == null)
        {
            lyricsMeaningPanel.Children.Add(MakeText(TL("lyricsMeaningNone"), 15, "#CAC9D1", null));
            return;
        }
        TextBlock title = MakeText(found.Title, 22, "#F5F4FB", FontWeights.Bold);
        title.TextWrapping = TextWrapping.Wrap;
        lyricsMeaningPanel.Children.Add(title);
        string meta = found.Artist + (String.IsNullOrWhiteSpace(found.ReleaseDate) ? "" : " · " + found.ReleaseDate);
        TextBlock artist = MakeText(meta, 13, "#9A8CD8", null);
        artist.Margin = new Thickness(0, 4, 0, 14);
        lyricsMeaningPanel.Children.Add(artist);
        if (!String.IsNullOrWhiteSpace(found.Description))
        {
            TextBlock body = MakeText(found.Description, 15, "#D9D6E6", null);
            body.TextWrapping = TextWrapping.Wrap;
            body.LineHeight = 24;
            lyricsMeaningPanel.Children.Add(body);
        }
        else
        {
            lyricsMeaningPanel.Children.Add(MakeText(TL("lyricsMeaningNone"), 14, "#8E8C97", null));
        }
        StackPanel footer = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 18, 0, 0) };
        TextBlock src = MakeText(TL("lyricsMeaningSource"), 11.5, "#73717D", null);
        src.VerticalAlignment = VerticalAlignment.Center;
        footer.Children.Add(src);
        if (!String.IsNullOrWhiteSpace(found.Url))
        {
            Button open = MakeButton(TL("lyricsOpenGenius"), "#22FFFFFF", "#E9E9EC", new Thickness(12, 6, 12, 6));
            open.FontSize = 11.5;
            open.Margin = new Thickness(12, 0, 0, 0);
            string url = found.Url;
            open.Click += delegate
            {
                try { System.Diagnostics.Process.Start(url); }
                catch (Exception) { }
            };
            footer.Children.Add(open);
        }
        lyricsMeaningPanel.Children.Add(footer);
    }

    private void ShiftLyrics(double seconds)
    {
        if (lyricsTrack == null) return;
        lyricsOffset = Math.Round(lyricsOffset + seconds, 2);
        lyricsCurrent = -2;
        UpdateLyricsOffsetText();
        Track track = lyricsTrack;
        double offset = lyricsOffset;
        RunInBackground(delegate { LyricsFinder.SaveOffset(track, offset); return true; }, delegate(bool done) { }, delegate(Exception error) { });
    }

    private void UpdateLyricsOffsetText()
    {
        lyricsOffsetText.Text = String.Format(TL("lyricsOffset"), (lyricsOffset > 0 ? "+" : "") + lyricsOffset.ToString("0.0", CultureInfo.CurrentCulture) + " s");
    }

    private void ChooseLyricsFile()
    {
        Track track = lyricsTrack ?? currentTrack;
        if (track == null || track.IsRadio) return;
        Microsoft.Win32.OpenFileDialog dialog = new Microsoft.Win32.OpenFileDialog { Filter = TL("lyricsOpenFilter") };
        if (!track.IsOnline && !track.Path.StartsWith(Track.ServerPrefix, StringComparison.Ordinal))
        {
            try { dialog.InitialDirectory = System.IO.Path.GetDirectoryName(track.Path); }
            catch (ArgumentException) { }
        }
        if (dialog.ShowDialog(this) != true) return;
        Lyrics chosen = null;
        try { chosen = LyricsFinder.Choose(track, dialog.FileName); }
        catch (Exception ex)
        {
            ShowMessage(ex.Message);
            return;
        }
        if (chosen == null)
        {
            ShowMessage(TL("lyricsChooseFailed"));
            return;
        }
        lyricsRequest++;
        lyricsTrack = track;
        ShowLyrics(chosen);
    }

    private void ApplyLyricsLanguage()
    {
        if (lyricsButton != null)
        {
            lyricsButton.Content = TL("lyricsButton");
            lyricsButton.ToolTip = TL("lyricsTip");
        }
        if (lyricsLayer == null) return;
        foreach (Button tool in FindVisualChildren<Button>(lyricsLayer))
            if (tool.Tag is string) tool.Content = TL((string)tool.Tag);
        foreach (TextBlock text in FindVisualChildren<TextBlock>(lyricsLayer))
            if (text.Tag is string) text.Text = TL((string)text.Tag);
        UpdateLyricsOffsetText();
    }

    private static IEnumerable<T> FindVisualChildren<T>(DependencyObject parent) where T : DependencyObject
    {
        int count = VisualTreeHelper.GetChildrenCount(parent);
        for (int i = 0; i < count; i++)
        {
            DependencyObject child = VisualTreeHelper.GetChild(parent, i);
            T found = child as T;
            if (found != null) yield return found;
            foreach (T deeper in FindVisualChildren<T>(child)) yield return deeper;
        }
    }

    private Border lyricsScrim;
    private bool amoledBlack;
    private bool immersiveLook = true;

    private void ApplyAppearanceMode()
    {
        if (lyricsLayer != null)
            lyricsLayer.Background = MakeBrush(amoledBlack ? "#000000" : "#131118");
        if (lyricsBackdrop != null)
            lyricsBackdrop.Opacity = immersiveLook ? 0.48 : 0.22;
        if (lyricsScrim != null)
        {
            byte topAlpha = immersiveLook ? (byte)0x42 : (byte)0x78;
            byte botAlpha = amoledBlack ? (byte)0xF0 : (byte)0xE8;
            byte r = amoledBlack ? (byte)0x00 : (byte)0x11;
            byte g = amoledBlack ? (byte)0x00 : (byte)0x0E;
            byte b = amoledBlack ? (byte)0x00 : (byte)0x1B;
            ShowGlassLight(glassCover);
            lyricsScrim.Background = new LinearGradientBrush(Color.FromArgb(topAlpha, r, g, b), Color.FromArgb(botAlpha, r, g, b), 90);
        }
    }

    private void AddLyricsSettings()
    {
        AddSettingsRow(TL("settingsLyricsOnline"), TL("lyricsOnlineTip"), MakeSwitch(lyricsOnline, delegate
        {
            lyricsOnline = !lyricsOnline;
            RefreshSettings();
            SaveState();
        }));
        AddExtensionSettings();
        AddSettingsRow(TL("settingsImmersiveLook"), TL("settingsImmersiveLookTip"), MakeSwitch(immersiveLook, delegate
        {
            immersiveLook = !immersiveLook;
            ApplyAppearanceMode();
            RefreshSettings();
            SaveState();
        }));
        AddSettingsRow(TL("settingsAmbiguousBlack"), TL("settingsAmbiguousBlackTip"), MakeSwitch(amoledBlack, delegate
        {
            amoledBlack = !amoledBlack;
            ApplyAppearanceMode();
            RefreshSettings();
            SaveState();
        }));
    }
}
