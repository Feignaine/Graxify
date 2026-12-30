"""Community lyrics sources, described by a JSON file (docs/extensions/API.md).

An extension holds no code: only an address to ask and where the lyrics are in the reply.
Graxify contacts nothing but the hosts listed in it.
"""

import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request

from . import USER_AGENT

MAX_MANIFEST = 64 * 1024
MAX_REPLY = 1024 * 1024
_PLACEHOLDER = re.compile(r"\{(title|artist|album|duration)\}")
_ID = re.compile(r"[a-z0-9][a-z0-9._-]{1,63}")
_HOST = re.compile(r"(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}")
_PRIVATE_HOST = re.compile(r".*\.(local|localhost|internal|lan|home|arpa)")
_ADDRESS = re.compile(r"https://([a-z0-9.-]+)/[^\s\\]*")


def _strings(value):
    return [str(item) for item in value] if isinstance(value, list) else []


def parse(raw):
    """Returns the checked manifest. Raises ValueError (naming the field) when anything is missing or not allowed."""
    if len(raw) > MAX_MANIFEST:
        raise ValueError("The file is too large")
    data = json.loads(raw.lstrip("\ufeff"))
    if not isinstance(data, dict):
        raise ValueError("JSON")

    def text(name, limit):
        value = data.get(name)
        return value.strip()[:limit] if isinstance(value, str) else ""

    def need(ok, what):
        if not ok:
            raise ValueError(what)

    lyrics = data.get("lyrics")
    hosts = list(dict.fromkeys(host.strip().lower() for host in _strings(data.get("hosts"))))
    need(_ID.fullmatch(text("id", 100).lower()), "id")
    need(text("name", 80), "name")
    need(text("version", 40), "version")
    need(data.get("capabilities") == ["lyrics"], "capabilities")
    need(0 < len(hosts) <= 10 and all(_HOST.fullmatch(h) and not _PRIVATE_HOST.fullmatch(h) for h in hosts), "hosts")
    need(isinstance(lyrics, dict), "lyrics")
    url = str(lyrics.get("url") or "").strip()
    match = _ADDRESS.fullmatch(url)
    need(match and match.group(1) in hosts, "lyrics.url")
    need(not re.search(r"[{}]", _PLACEHOLDER.sub("", url)), "lyrics.url")
    paths = _strings(lyrics.get("paths"))
    need(len(paths) <= 10 and all(path.strip() for path in paths), "lyrics.paths")
    return {"id": text("id", 100).lower(), "name": text("name", 80), "version": text("version", 40),
            "author": text("author", 80), "description": text("description", 300),
            "capabilities": ["lyrics"], "hosts": hosts, "lyrics": {"url": url, "paths": paths}}


def address(manifest, title, artist, album, duration):
    values = {"title": title or "", "artist": artist or "", "album": album or "", "duration": str(int(duration or 0))}
    return _PLACEHOLDER.sub(lambda m: urllib.parse.quote(values[m.group(1)], safe=""), manifest["lyrics"]["url"])


def texts(manifest, reply):
    """All texts the reply has at the manifest's paths, in order. Without paths the reply itself is the lyrics."""
    paths = manifest["lyrics"]["paths"]
    if not paths:
        return [reply] if reply.strip() else []
    root = json.loads(reply)
    found = []
    for path in paths:
        node = root
        for part in path.split("."):
            if isinstance(node, dict):
                node = node.get(part)
            elif isinstance(node, list) and part.isdecimal() and int(part) < len(node):
                node = node[int(part)]
            else:
                node = None
        if isinstance(node, str) and node.strip():
            found.append(node)
    return found


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect could lead to a host the user never agreed to."""

    def redirect_request(self, *_args, **_kwargs):
        return None


def _fetch(url):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.build_opener(_NoRedirect).open(request, timeout=12) as response:
        if response.status != 200:
            return ""
        body = response.read(MAX_REPLY + 1)
    if len(body) > MAX_REPLY:
        raise ValueError("The reply is too large")
    return body.decode("utf-8", errors="replace")


class ExtensionRegistry:
    def __init__(self, data_dir):
        self.path = os.path.join(data_dir, "extensions.json")

    def list(self):
        """[(manifest, enabled)]; entries that no longer pass the check are left out."""
        try:
            with open(self.path, encoding="utf-8") as handle:
                saved = json.load(handle)
        except (OSError, ValueError):
            return []
        items = []
        for item in saved if isinstance(saved, list) else []:
            try:
                items.append((parse(json.dumps(item["manifest"])), bool(item.get("enabled"))))
            except (ValueError, KeyError, TypeError, AttributeError):
                pass
        return items

    def _save(self, items):
        os.makedirs(os.path.dirname(self.path), exist_ok=True)
        temporary = self.path + ".tmp"
        with open(temporary, "w", encoding="utf-8") as handle:
            json.dump([{"enabled": enabled, "manifest": manifest} for manifest, enabled in items], handle, ensure_ascii=False)
        os.replace(temporary, self.path)

    def install(self, manifest):
        self._save([item for item in self.list() if item[0]["id"] != manifest["id"]] + [(manifest, True)])

    def enable(self, ext_id, enabled):
        self._save([(m, enabled if m["id"] == ext_id else on) for m, on in self.list()])

    def remove(self, ext_id):
        self._save([item for item in self.list() if item[0]["id"] != ext_id])

    def find_lyrics(self, title, artist, album, duration, parse_lyrics):
        """Asks every enabled extension; timed lyrics win, else the first plain ones. A broken extension is passed over."""
        plain = None
        for manifest, enabled in self.list():
            if not enabled or not title:
                continue
            try:
                for text in texts(manifest, _fetch(address(manifest, title, artist, album, duration))):
                    lyrics = parse_lyrics(text)
                    if lyrics and lyrics.synced:
                        return text
                    if lyrics and plain is None:
                        plain = text
            except (OSError, ValueError):
                pass
        return plain
