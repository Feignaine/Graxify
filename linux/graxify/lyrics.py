"""Synced lyrics for Linux: enhanced word-by-word LRC, lrclib.net, translation and Genius song meanings."""

import hashlib
import json
import os
import re
import threading
import urllib.error
import urllib.parse
import urllib.request
import webbrowser

import gi

gi.require_version("Gtk", "3.0")
from gi.repository import GLib, Gtk, Pango  # noqa: E402

from . import USER_AGENT  # noqa: E402
from .extensions import ExtensionRegistry  # noqa: E402
from .texts import language, t  # noqa: E402

_TIME_RE = re.compile(r"\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]")
_WORD_RE = re.compile(r"<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>")
_INFO_RE = re.compile(r"^\[(ar|ti|al|au|by|re|ve|length|offset|la|id|tool|#)\s*:.*\]$", re.IGNORECASE)
_OFFSET_RE = re.compile(r"\[offset\s*:\s*([+-]?\d+)\]", re.IGNORECASE)


def _parse_stamp(match):
    minutes = int(match.group(1))
    seconds = int(match.group(2))
    fraction = match.group(3)
    total = minutes * 60.0 + seconds
    if fraction:
        total += int(fraction) / (10.0 ** len(fraction))
    return total


def _parse_words(raw, line_time, offset):
    matches = list(_WORD_RE.finditer(raw))
    if not matches:
        return []
    words = []
    if matches[0].start() > 0:
        lead = raw[:matches[0].start()]
        if lead.strip():
            words.append((max(0.0, line_time), lead))
    for i, m in enumerate(matches):
        start = m.end()
        end = matches[i + 1].start() if i + 1 < len(matches) else len(raw)
        piece = raw[start:end]
        if piece:
            words.append((max(0.0, _parse_stamp(m) - offset), piece))
    return words


class LyricLine:
    def __init__(self, time_sec, text, words=None):
        self.time = time_sec
        self.text = text
        self.words = words or []


class Lyrics:
    def __init__(self, lines, synced, source=""):
        self.lines = lines
        self.synced = synced
        self.source = source

    def line_at(self, seconds):
        if not self.synced:
            return -1
        low, high, found = 0, len(self.lines) - 1, -1
        while low <= high:
            mid = (low + high) // 2
            if self.lines[mid].time <= seconds:
                found = mid
                low = mid + 1
            else:
                high = mid - 1
        return found


def parse_lrc(text):
    if not text or not text.strip():
        return None
    offset = 0.0
    om = _OFFSET_RE.search(text)
    if om:
        offset = int(om.group(1)) / 1000.0
    timed = []
    plain = []
    for raw in text.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        line = raw.strip().lstrip("\ufeff")
        times = list(_TIME_RE.finditer(line))
        if times and times[0].start() == 0:
            without_line = _TIME_RE.sub("", line).strip()
            clean = _WORD_RE.sub("", without_line).strip()
            for tm in times:
                lt = max(0.0, _parse_stamp(tm) - offset)
                timed.append(LyricLine(lt, clean, _parse_words(without_line, lt, offset)))
        elif not _INFO_RE.match(line):
            plain.append(line)
    if timed:
        timed.sort(key=lambda l: l.time)
        while timed and not timed[-1].text:
            timed.pop()
        if any(l.text for l in timed):
            return Lyrics(timed, True)
    while plain and not plain[0]:
        plain.pop(0)
    while plain and not plain[-1]:
        plain.pop()
    if not plain:
        return None
    return Lyrics([LyricLine(-1.0, p) for p in plain], False)


def _http_json(url, timeout=12):
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as err:
        if err.code == 404:
            return None
        raise


def _clean_title(title):
    s = re.sub(r"\s*[(\[](feat|ft|with|remaster|live|official|lyric|audio|explicit|from)[^)\]]*[)\]]", "", title or "", flags=re.IGNORECASE)
    return re.sub(r"\s+-\s+.*(remaster|version|mono|stereo).*$", "", s, flags=re.IGNORECASE).strip() or (title or "")


def _first_artist(artist):
    return re.split(r"\s*[;/]\s*|,\s+|\s+(?:feat\.?|ft\.?|&|x)\s+", artist or "", flags=re.IGNORECASE)[0].strip() or (artist or "")


def _track_key(track):
    path = getattr(track, "path", "") or ""
    if path and not path.startswith("yt:") and not path.startswith("audius:") and not path.startswith("jamendo:"):
        return "file:" + path.lower()
    title = re.sub(r"[^\w]", "", (getattr(track, "title", "") or "").lower())
    artist = re.sub(r"[^\w]", "", (getattr(track, "artist", "") or "").lower())
    dur = int(round(getattr(track, "duration", 0) or 0))
    return "song:%s|%s|%d" % (artist, title, dur)


class LyricsCache:
    def __init__(self, data_dir):
        self.folder = os.path.join(data_dir, "lyrics")

    def _path(self, key):
        digest = hashlib.sha1(key.encode("utf-8")).hexdigest()[:24]
        return os.path.join(self.folder, digest + ".json")

    def load(self, key):
        try:
            with open(self._path(key), "r", encoding="utf-8") as f:
                data = json.load(f)
                return data if isinstance(data, dict) else {}
        except Exception:
            return {}

    def save(self, key, update):
        try:
            data = self.load(key)
            update(data)
            os.makedirs(self.folder, exist_ok=True)
            with open(self._path(key), "w", encoding="utf-8") as f:
                json.dump(data, f, ensure_ascii=False)
        except Exception:
            pass


def find_lrclib(title, artist, album, duration):
    if not title or not artist:
        return None
    sec = int(round(duration or 0))
    exact = None
    if sec > 0 and album:
        q = urllib.parse.urlencode({"track_name": title, "artist_name": artist, "album_name": album, "duration": sec})
        exact = _http_json("https://lrclib.net/api/get?" + q)
        if exact and (exact.get("syncedLyrics") or "").strip():
            return exact["syncedLyrics"]
    q = urllib.parse.urlencode({"track_name": _clean_title(title), "artist_name": _first_artist(artist)})
    results = _http_json("https://lrclib.net/api/search?" + q) or []
    def dist(item):
        return 0.0 if sec <= 0 else abs(float(item.get("duration") or 0) - sec)
    timed = [r for r in results if (r.get("syncedLyrics") or "").strip() and dist(r) <= 3]
    if timed:
        timed.sort(key=dist)
        return timed[0]["syncedLyrics"]
    if exact and (exact.get("plainLyrics") or "").strip():
        return exact["plainLyrics"]
    plain = [r for r in results if (r.get("plainLyrics") or "").strip() and dist(r) <= 10]
    if plain:
        plain.sort(key=dist)
        return plain[0]["plainLyrics"]
    return None


def translate_lines(lines, target_lang):
    if not lines:
        return []
    out = [""] * len(lines)
    i = 0
    while i < len(lines):
        chunk = []
        length = 0
        start = i
        while i < len(lines) and (length + len(lines[i]) < 2400 or i == start):
            clean = lines[i].replace("\n", " ")
            chunk.append(clean)
            length += len(clean) + 1
            i += 1
        q = urllib.parse.urlencode({"client": "gtx", "sl": "auto", "tl": target_lang, "dt": "t", "q": "\n".join(chunk)})
        data = _http_json("https://translate.googleapis.com/translate_a/single?" + q)
        joined = ""
        if isinstance(data, list) and data and isinstance(data[0], list):
            for seg in data[0]:
                if isinstance(seg, list) and seg and isinstance(seg[0], str):
                    joined += seg[0]
        split = joined.replace("\r\n", "\n").split("\n")
        for k in range(i - start):
            out[start + k] = split[k].strip() if k < len(split) else ""
    return out


def find_genius_meaning(title, artist):
    if not title:
        return None
    query = (_first_artist(artist) + " " + _clean_title(title)).strip()
    search = _http_json("https://genius.com/api/search/multi?q=" + urllib.parse.quote(query))
    sections = ((search or {}).get("response") or {}).get("sections") or []
    song_id = 0
    for sec in sections:
        if sec.get("type") != "song":
            continue
        hits = sec.get("hits") or []
        if hits and isinstance(hits[0], dict):
            song_id = int((hits[0].get("result") or {}).get("id") or 0)
            if song_id > 0:
                break
    if song_id <= 0:
        return None
    detail = _http_json("https://genius.com/api/songs/%d?text_format=plain" % song_id)
    song = ((detail or {}).get("response") or {}).get("song")
    if not song:
        return None
    desc = ((song.get("description") or {}).get("plain") or "").strip()
    if desc == "?":
        desc = ""
    return {
        "title": song.get("title") or title,
        "artist": song.get("artist_names") or artist,
        "description": desc,
        "url": song.get("url") or "",
        "releaseDate": song.get("release_date_for_display") or "",
    }


def _read_lrc_file(path):
    try:
        with open(path, "rb") as f:
            raw = f.read()
        try:
            return raw.decode("utf-8-sig")
        except UnicodeDecodeError:
            return raw.decode("latin-1", errors="replace")
    except Exception:
        return None


def _markup_escape(text):
    return GLib.markup_escape_text(text)


class LyricsWindow(Gtk.Window):
    def __init__(self, main_window):
        super().__init__(title=t("lyrics"))
        self.main = main_window
        self.app = main_window.app
        self.cache = LyricsCache(self.app.paths.data)
        self.extensions = ExtensionRegistry(self.app.paths.data)
        self.set_transient_for(main_window)
        self.set_default_size(560, 640)
        light = getattr(main_window, "light", None)
        if light is not None:
            light.attach(self)
        self.lyrics = None
        self.track = None
        self.offset = 0.0
        self.current_line = -2
        self.current_word = -2
        self.show_translation = False
        self.translation = None
        self.translation_lang = ""
        self.show_meaning = False
        self.meaning = None
        self.line_widgets = []
        self.req_id = 0
        self.tick_id = None

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        root.set_border_width(16)
        self.add(root)

        header = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        titles = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        self.title_label = Gtk.Label(xalign=0)
        self.title_label.set_ellipsize(Pango.EllipsizeMode.END)
        self.title_label.get_style_context().add_class("gx-section-title")
        self.artist_label = Gtk.Label(xalign=0)
        self.artist_label.set_ellipsize(Pango.EllipsizeMode.END)
        self.artist_label.get_style_context().add_class("gx-muted")
        titles.pack_start(self.title_label, False, False, 0)
        titles.pack_start(self.artist_label, False, False, 0)
        header.pack_start(titles, True, True, 0)

        self.translate_btn = Gtk.ToggleButton(label=t("lyricsTranslate"))
        self.translate_btn.set_focus_on_click(False)
        self.translate_btn.connect("toggled", self._on_translate_toggled)
        header.pack_start(self.translate_btn, False, False, 0)

        self.meaning_btn = Gtk.ToggleButton(label=t("lyricsMeaning"))
        self.meaning_btn.set_focus_on_click(False)
        self.meaning_btn.connect("toggled", self._on_meaning_toggled)
        header.pack_start(self.meaning_btn, False, False, 0)

        self.amoled_btn = Gtk.ToggleButton(label="AMOLED")
        self.amoled_btn.set_focus_on_click(False)
        self.amoled_btn.connect("toggled", self._on_amoled_toggled)
        header.pack_start(self.amoled_btn, False, False, 0)
        root.pack_start(header, False, False, 0)

        self.stack = Gtk.Stack()
        self.lyrics_scroll = Gtk.ScrolledWindow()
        self.lyrics_scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.lyrics_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.lyrics_box.set_border_width(8)
        self.lyrics_scroll.add(self.lyrics_box)
        self.stack.add_named(self.lyrics_scroll, "lyrics")

        self.meaning_scroll = Gtk.ScrolledWindow()
        self.meaning_scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.meaning_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        self.meaning_box.set_border_width(8)
        self.meaning_scroll.add(self.meaning_box)
        self.stack.add_named(self.meaning_scroll, "meaning")
        root.pack_start(self.stack, True, True, 0)

        footer = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=6)
        self.source_label = Gtk.Label(xalign=0)
        self.source_label.get_style_context().add_class("gx-muted")
        footer.pack_start(self.source_label, True, True, 0)

        earlier = Gtk.Button(label=t("lyricsEarlier"))
        earlier.connect("clicked", lambda *_: self._shift(-0.5))
        self.offset_label = Gtk.Label()
        self.offset_label.get_style_context().add_class("gx-muted")
        later = Gtk.Button(label=t("lyricsLater"))
        later.connect("clicked", lambda *_: self._shift(0.5))
        refresh = Gtk.Button(label=t("lyricsSearchAgain"))
        refresh.connect("clicked", lambda *_: self.load_track(self.app.player.current, refresh=True))
        footer.pack_start(earlier, False, False, 0)
        footer.pack_start(self.offset_label, False, False, 0)
        footer.pack_start(later, False, False, 0)
        footer.pack_start(refresh, False, False, 0)
        root.pack_start(footer, False, False, 0)

        self.connect("delete-event", self._on_close)
        self.app.player.connect("track-changed", self._track_changed)
        self._update_offset_label()

    def _on_close(self, *_args):
        if self.tick_id is not None:
            GLib.source_remove(self.tick_id)
            self.tick_id = None
        self.hide()
        return True

    def _track_changed(self, player):
        if self.get_visible():
            self.load_track(player.current)
            if self.show_meaning:
                self._load_meaning()

    def open_for_current(self):
        self.show_all()
        self.present()
        track = self.app.player.current
        if track is not self.track or self.lyrics is None:
            self.load_track(track, refresh=False)
        if self.tick_id is None:
            self.tick_id = GLib.timeout_add(60, self._tick)

    def _shift(self, delta):
        if not self.track:
            return
        self.offset = round(self.offset + delta, 2)
        self.current_line = -2
        self._update_offset_label()
        key = _track_key(self.track)
        val = self.offset
        def save(d):
            if abs(val) < 0.001:
                d.pop("offset", None)
            else:
                d["offset"] = val
        self.cache.save(key, save)

    def _update_offset_label(self):
        self.offset_label.set_text(("%+.1f s" % self.offset))

    def _clear_box(self, box):
        for child in list(box.get_children()):
            box.remove(child)

    def _show_message(self, text):
        self._clear_box(self.lyrics_box)
        self.line_widgets = []
        lbl = Gtk.Label(label=text, wrap=True, xalign=0.5)
        lbl.get_style_context().add_class("gx-muted")
        lbl.set_margin_top(48)
        self.lyrics_box.pack_start(lbl, False, False, 0)
        self.lyrics_box.show_all()

    def load_track(self, track, refresh=False):
        self.track = track
        self.lyrics = None
        self.translation = None
        self.translation_lang = ""
        self.meaning = None
        self.current_line = -2
        self.current_word = -2
        self.offset = 0.0
        self.req_id += 1
        req = self.req_id
        self.title_label.set_text(getattr(track, "title", "") if track else t("nothingPlaying"))
        self.artist_label.set_text(getattr(track, "artist", "") if track else "")
        self.source_label.set_text("")
        self._update_offset_label()
        if not track:
            self._show_message(t("nothingPlaying"))
            return
        self._show_message(t("lyricsLoading"))

        def worker():
            key = _track_key(track)
            if refresh:
                self.cache.save(key, lambda d: (d.pop("text", None), d.pop("source", None)))
            saved = self.cache.load(key)
            offset = float(saved.get("offset") or 0.0)
            path = getattr(track, "path", "") or ""
            found = None
            if path and os.path.isfile(path):
                lrc_path = os.path.splitext(path)[0] + ".lrc"
                if os.path.isfile(lrc_path):
                    parsed = parse_lrc(_read_lrc_file(lrc_path))
                    if parsed:
                        parsed.source = "file"
                        found = parsed
            if not found and saved.get("text"):
                parsed = parse_lrc(saved["text"])
                if parsed:
                    parsed.source = saved.get("source") or "lrclib"
                    found = parsed
            if not found:
                song = (track.title, track.artist, getattr(track, "album", ""), getattr(track, "duration", 0))
                source = "lrclib"
                try:
                    raw = find_lrclib(*song)
                except (OSError, ValueError):
                    raw = None  # no connection: the window says that nothing was found
                found = parse_lrc(raw)
                if not found or not found.synced:
                    extra = self.extensions.find_lyrics(*song, parse_lrc)
                    parsed = parse_lrc(extra)
                    if parsed and (parsed.synced or not found):
                        raw, source, found = extra, "extension", parsed
                if found:
                    found.source = source
                    self.cache.save(key, lambda d: d.update({"text": raw, "source": source}))
            GLib.idle_add(self._on_loaded, req, found, offset)

        threading.Thread(target=worker, daemon=True).start()

    def _on_loaded(self, req, found, offset):
        if req != self.req_id:
            return False
        self.offset = offset
        self._update_offset_label()
        if not found:
            self._show_message(t("lyricsNone"))
            return False
        self._render_lyrics(found)
        if self.show_translation:
            self._load_translation()
        return False

    def _render_lyrics(self, found):
        self.lyrics = found
        self._clear_box(self.lyrics_box)
        self.line_widgets = []
        self.current_line = -2
        self.current_word = -2
        lang = language()
        show_trans = self.show_translation and self.translation and self.translation_lang == lang and len(self.translation) == len(found.lines)
        for i, line in enumerate(found.lines):
            row = Gtk.EventBox()
            box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
            lbl = Gtk.Label(xalign=0, wrap=True)
            text = line.text or "♪"
            size = "15pt" if found.synced else "12pt"
            lbl.set_markup('<span size="%s" weight="bold" foreground="#807D8A">%s</span>' % (size, _markup_escape(text)))
            box.pack_start(lbl, False, False, 0)
            if show_trans:
                tr_text = self.translation[i]
                if tr_text and tr_text.strip().lower() != (line.text or "").strip().lower():
                    tr_lbl = Gtk.Label(label=tr_text, xalign=0, wrap=True)
                    tr_lbl.get_style_context().add_class("gx-muted")
                    box.pack_start(tr_lbl, False, False, 0)
            row.add(box)
            if found.synced:
                line_time = line.time
                row.connect("button-release-event", lambda _w, _e, tm=line_time: self._seek(tm))
            self.lyrics_box.pack_start(row, False, False, 2)
            self.line_widgets.append(lbl)
        src_map = {"file": t("lyricsSourceFile"), "lrclib": "LRCLIB", "extension": t("extSource")}
        self.source_label.set_text(src_map.get(found.source, found.source))
        self.lyrics_box.show_all()

    def _seek(self, line_time):
        if self.track:
            self.app.player.seek(max(0.0, line_time - self.offset))

    def _tick(self):
        if not self.get_visible() or self.show_meaning:
            return True
        if not self.lyrics or not self.lyrics.synced:
            return True
        pos = (self.app.player.position() or 0.0) + self.offset + 0.15
        idx = self.lyrics.line_at(pos)
        active_word = -1
        if 0 <= idx < len(self.lyrics.lines) and self.lyrics.lines[idx].words:
            for wi, (wt, _) in enumerate(self.lyrics.lines[idx].words):
                if wt <= pos:
                    active_word = wi
        if idx != self.current_line:
            for i, lbl in enumerate(self.line_widgets):
                txt = _markup_escape(self.lyrics.lines[i].text or "♪")
                if i == idx:
                    lbl.set_markup('<span size="15pt" weight="bold" foreground="#F5F4FB">%s</span>' % txt)
                elif i < idx:
                    lbl.set_markup('<span size="15pt" weight="bold" foreground="#807D8A">%s</span>' % txt)
                else:
                    lbl.set_markup('<span size="15pt" weight="bold" foreground="#62606A">%s</span>' % txt)
            self.current_line = idx
            self.current_word = -2
            self._center(idx)
        if 0 <= idx < len(self.lyrics.lines) and self.lyrics.lines[idx].words and active_word != self.current_word:
            parts = []
            for wi, (_, wt_text) in enumerate(self.lyrics.lines[idx].words):
                color = "#C7BAFF" if wi == active_word else ("#F5F4FB" if wi < active_word else "#787488")
                parts.append('<span foreground="%s">%s</span>' % (color, _markup_escape(wt_text)))
            self.line_widgets[idx].set_markup('<span size="15pt" weight="bold">%s</span>' % "".join(parts))
            self.current_word = active_word
        return True

    def _center(self, idx):
        """Keeps the current line in the middle of the window."""
        if not 0 <= idx < len(self.line_widgets):
            return
        row = self.line_widgets[idx]
        place = row.translate_coordinates(self.lyrics_box, 0, 0)
        if place is None:
            return
        adjustment = self.lyrics_scroll.get_vadjustment()
        middle = place[1] + row.get_allocated_height() / 2 - adjustment.get_page_size() / 2
        adjustment.set_value(max(0.0, min(middle, adjustment.get_upper() - adjustment.get_page_size())))

    def _on_translate_toggled(self, button):
        self.show_translation = button.get_active()
        if self.show_translation and self.show_meaning:
            self.meaning_btn.set_active(False)
        if not self.show_translation:
            if self.lyrics:
                self._render_lyrics(self.lyrics)
            return
        self._load_translation()

    def _load_translation(self):
        if not self.track or not self.lyrics:
            return
        target = "id" if language() == "id" else "en"
        if self.translation and self.translation_lang == target and len(self.translation) == len(self.lyrics.lines):
            self._render_lyrics(self.lyrics)
            return
        key = _track_key(self.track)
        lines = [l.text for l in self.lyrics.lines]
        self.source_label.set_text(t("lyricsTranslating"))
        req = self.req_id

        def worker():
            try:
                saved = self.cache.load(key).get("trans_" + target)
                if isinstance(saved, list) and len(saved) == len(lines):
                    result = saved
                else:
                    result = translate_lines(lines, target)
                    if len(result) == len(lines):
                        self.cache.save(key, lambda d: d.update({"trans_" + target: result}))
            except Exception:
                result = None
            GLib.idle_add(self._on_translated, req, result, target)

        threading.Thread(target=worker, daemon=True).start()

    def _on_translated(self, req, result, target):
        if req != self.req_id:
            return False
        if not result:
            self.source_label.set_text(t("lyricsTranslateFailed"))
            self.translate_btn.set_active(False)
            return False
        self.translation = result
        self.translation_lang = target
        if self.show_translation and self.lyrics:
            self._render_lyrics(self.lyrics)
        return False

    def _on_meaning_toggled(self, button):
        self.show_meaning = button.get_active()
        self.stack.set_visible_child_name("meaning" if self.show_meaning else "lyrics")
        if self.show_meaning:
            self._load_meaning()

    def _on_amoled_toggled(self, button):
        ctx = self.get_style_context()
        if button.get_active():
            ctx.add_class("gx-amoled")
        else:
            ctx.remove_class("gx-amoled")

    def _load_meaning(self):
        self._clear_box(self.meaning_box)
        if not self.track:
            self.meaning_box.pack_start(Gtk.Label(label=t("nothingPlaying")), False, False, 12)
            self.meaning_box.show_all()
            return
        if self.meaning is not None:
            self._render_meaning(self.meaning)
            return
        self.meaning_box.pack_start(Gtk.Label(label=t("lyricsMeaningLoading")), False, False, 12)
        self.meaning_box.show_all()
        track = self.track
        req = self.req_id
        key = _track_key(track)

        def worker():
            try:
                cached = self.cache.load(key).get("meaning")
                if isinstance(cached, dict) and (cached.get("url") or cached.get("description")):
                    found = cached
                else:
                    found = find_genius_meaning(track.title, track.artist)
                    if found:
                        self.cache.save(key, lambda d: d.update({"meaning": found}))
            except Exception:
                found = None
            GLib.idle_add(self._on_meaning_loaded, req, found)

        threading.Thread(target=worker, daemon=True).start()

    def _on_meaning_loaded(self, req, found):
        if req != self.req_id:
            return False
        self.meaning = found
        if self.show_meaning:
            self._render_meaning(found)
        return False

    def _render_meaning(self, found):
        self._clear_box(self.meaning_box)
        if not found:
            lbl = Gtk.Label(label=t("lyricsMeaningNone"), wrap=True, xalign=0)
            lbl.get_style_context().add_class("gx-muted")
            self.meaning_box.pack_start(lbl, False, False, 12)
            self.meaning_box.show_all()
            return
        title = Gtk.Label(xalign=0, wrap=True)
        title.set_markup('<span size="16pt" weight="bold">%s</span>' % _markup_escape(found.get("title") or ""))
        self.meaning_box.pack_start(title, False, False, 0)
        meta = " · ".join(x for x in (found.get("artist") or "", found.get("releaseDate") or "") if x)
        if meta:
            meta_lbl = Gtk.Label(label=meta, xalign=0, wrap=True)
            meta_lbl.get_style_context().add_class("gx-muted")
            self.meaning_box.pack_start(meta_lbl, False, False, 0)
        desc = Gtk.Label(label=found.get("description") or t("lyricsMeaningNone"), xalign=0, wrap=True)
        desc.set_margin_top(8)
        self.meaning_box.pack_start(desc, False, False, 0)
        if found.get("url"):
            btn = Gtk.Button(label=t("lyricsOpenGenius"))
            btn.set_halign(Gtk.Align.START)
            url = found["url"]
            btn.connect("clicked", lambda *_: webbrowser.open(url))
            self.meaning_box.pack_start(btn, False, False, 12)
        self.meaning_box.show_all()


class LyricsButton:
    """Mixed into the main window: opens the synced lyrics window."""

    def make_lyrics_button(self):
        self.lyrics_button = Gtk.Button(label=t("lyrics"))
        self.lyrics_button.set_relief(Gtk.ReliefStyle.NONE)
        self.lyrics_button.set_focus_on_click(False)
        self.lyrics_button.get_style_context().add_class("gx-eq-button")
        self.lyrics_button.set_tooltip_text(t("lyricsTip"))
        self.lyrics_button.connect("clicked", lambda *_: self.open_lyrics())
        return self.lyrics_button

    def open_lyrics(self):
        win = getattr(self, "_lyrics_window", None)
        if win is None:
            win = LyricsWindow(self)
            self._lyrics_window = win
        win.open_for_current()
