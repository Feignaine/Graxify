# Graxify extensions (v1)

An extension adds a **lyrics source** to Graxify on Windows, Android and Linux. It is one `.json` file that says which address to ask and where the lyrics are in the reply. It contains no code, so it cannot do anything else.

```json
{
  "id": "example.extra-lyrics",
  "name": "Extra Lyrics",
  "version": "1.0.0",
  "author": "Your name",
  "description": "Lyrics from example.com.",
  "capabilities": ["lyrics"],
  "hosts": ["api.example.com"],
  "lyrics": {
    "url": "https://api.example.com/search?title={title}&artist={artist}&duration={duration}",
    "paths": ["results.0.syncedLyrics", "results.0.plainLyrics"]
  }
}
```

| Field | Required | Meaning |
|---|---|---|
| `id` | Yes | 2–64 characters: `a-z`, `0-9`, `.`, `-`, `_`. Adding a file with the same `id` replaces the old one. |
| `name`, `version` | Yes | Shown to the user. |
| `author`, `description` | No | Shown before the extension is added. |
| `capabilities` | Yes | Must be `["lyrics"]`. Other kinds do not exist yet. |
| `hosts` | Yes | 1–10 host names. No wildcards, IP addresses or home network names (`.local`, `.lan`…). |
| `lyrics.url` | Yes | An `https://` address on one of the `hosts`, without a port. |
| `lyrics.paths` | No | Up to 10 places in the JSON reply, tried in order. Parts are separated by dots; numbers pick a list item. Without `paths`, the whole reply is the lyrics. |

The address can contain `{title}`, `{artist}`, `{album}` and `{duration}` (whole seconds). They are URL-encoded for you.

## When it is used

Graxify looks in the song and next to it first, then on lrclib.net. Extensions are asked only when that gave no **synced** lyrics, in the order they were added. The first synced (LRC) lyrics win; plain lyrics are used when nothing is synced. What was found is saved. For a song that already has saved lyrics, use “Search again”.

Turning off “Find lyrics online” turns off extensions as well.

## Limits

- The request is a plain `GET` with Graxify's user agent. Keys, cookies and other headers are not supported.
- Only a `200` reply is read, up to 1 MB. Redirects are not followed.
- An extension that fails is skipped.
