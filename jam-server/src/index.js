// Graxify Jam: listening together. Each Jam is one Durable Object holding the shared queue and the
// playback clock ("song X, at second Y, playing or paused, as of server time T"). Every player plays
// the song itself and follows that clock; no audio passes through here.

import { handleAccounts, isAccountPath } from "./accounts.js";

const CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";   // no 0/O or 1/I
const CODE_LENGTH = 6;
const MAX_MEMBERS = 20;
const MAX_QUEUE = 500;
const MAX_MESSAGE = 64 * 1024;
const IDLE_LIFETIME = 6 * 60 * 60 * 1000;   // a Jam nobody is in is forgotten after 6 hours
const END_SLACK = 12;    // seconds: an "ended" report counts from this close to the end of the song
const END_GRACE = 8;     // seconds past the end before the Jam moves on without any report

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

const MUSIC_VERSION = "1.20260804.16.00";
const VISION_VERSION = "1.04";
const VISION_MODEL = "RealityDevice17,1";
const VISION_OS = "26.6.0.23O770";
const MUSIC_AGENT = "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0";
const SONGS_FILTER = "Eg-KAQwIARAAGAAgACgAMABqChAEEAUQAxAKEAk=";
const VISION_AGENT = "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)";
let webVisitorCache = null;
const webAudioCache = new Map();

async function youtubePost(path, body, vision = false) {
  const headers = { "Content-Type": "application/json" };
  if (vision) {
    headers["User-Agent"] = VISION_AGENT;
    headers["X-Goog-Api-Format-Version"] = "2";
  } else {
    headers["User-Agent"] = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1";
    headers.Origin = "https://music.youtube.com";
    headers.Referer = "https://music.youtube.com/";
    headers["X-YouTube-Client-Name"] = "67";
    headers["X-YouTube-Client-Version"] = MUSIC_VERSION;
  }
  const response = await fetch(`https://${vision ? "youtubei.googleapis.com" : "music.youtube.com"}/youtubei/v1/${path}?prettyPrint=false`, {
    method: "POST", headers, body: JSON.stringify(body),
  });
  if (!response.ok) throw new Error(`upstream-${response.status}`);
  return response.json();
}

function musicBody(client) {
  return { context: { client, request: { internalExperimentFlags: [], useSsl: true }, user: { lockedSafetyMode: false } } };
}
function text(v) { return v == null ? "" : String(v).trim(); }
function runs(v) { return Array.isArray(v) ? v.map(x => text(x.text)).join("").trim() : ""; }
function duration(v) {
  if (!/^\d+(?::\d+)+$/.test(v || "")) return 0;
  return v.split(":").reduce((a, b) => a * 60 + Number(b), 0);
}
function track(id, title, byline, thumbs, length) {
  const artists = [];
  let album = "";
  for (const part of byline || []) {
    const kind = part.navigationEndpoint?.browseEndpoint?.browseEndpointContextSupportedConfigs?.browseEndpointContextMusicConfig?.pageType;
    if (kind === "MUSIC_PAGE_TYPE_ARTIST" || kind === "MUSIC_PAGE_TYPE_USER_CHANNEL") artists.push(text(part.text));
    else if (kind === "MUSIC_PAGE_TYPE_ALBUM") album = text(part.text);
  }
  if (!artists.length && byline?.[0]?.text) artists.push(text(byline[0].text));
  const cover = (thumbs || []).at(-1)?.url || "";
  return { id, title: title || id, artist: artists.join(", "), album, seconds: duration(length), cover: cover.replace(/=w\d+-h\d+.*$/, "=w544-h544-l90-rj") };
}
function parseSong(row) {
  const columns = row?.flexColumns || [];
  const titleRun = columns[0]?.musicResponsiveListItemFlexColumnRenderer?.text?.runs || [];
  const id = row?.playlistItemData?.videoId || titleRun[0]?.navigationEndpoint?.watchEndpoint?.videoId;
  if (!id) return null;
  const title = runs(titleRun);
  const byline = columns[1]?.musicResponsiveListItemFlexColumnRenderer?.text?.runs || [];
  return track(id, title, byline, row.thumbnail?.musicThumbnailRenderer?.thumbnail?.thumbnails, "");
}

async function webSearch(query) {
  const body = musicBody({ clientName: "WEB_REMIX", clientVersion: MUSIC_VERSION, hl: "id", gl: "ID", platform: "DESKTOP", utcOffsetMinutes: 0 });
  body.query = query.slice(0, 120);
  body.params = SONGS_FILTER;
  const reply = await youtubePost("search", body);
  const sections = reply.contents?.tabbedSearchResultsRenderer?.tabs?.[0]?.tabRenderer?.content?.sectionListRenderer?.contents || [];
  const shelf = sections.find(x => x.musicShelfRenderer)?.musicShelfRenderer;
  return (shelf?.contents || []).map(x => parseSong(x.musicResponsiveListItemRenderer)).filter(Boolean).slice(0, 30);
}

async function webRadio(videoId) {
  const body = musicBody({ clientName: "WEB_REMIX", clientVersion: MUSIC_VERSION, hl: "id", gl: "ID", platform: "DESKTOP", utcOffsetMinutes: 0 });
  body.videoId = videoId;
  body.playlistId = "RDAMVM" + videoId;
  body.isAudioOnly = true;
  const reply = await youtubePost("next", body);
  const items = reply.contents?.singleColumnMusicWatchNextResultsRenderer?.tabbedRenderer?.watchNextTabbedResultsRenderer?.tabs?.[0]?.tabRenderer?.content?.musicQueueRenderer?.content?.playlistPanelRenderer?.contents || [];
  const songs = [];
  for (const item of items) {
    const v = item.playlistPanelVideoRenderer;
    const id = v?.videoId;
    if (!id || id === videoId || songs.some(x => x.id === id)) continue;
    songs.push(track(id, runs(v.title?.runs), v.longBylineText?.runs || [], v.thumbnail?.thumbnails, runs(v.lengthText?.runs)));
  }
  return songs.slice(0, 20);
}

async function webAudio(videoId, request, preferVision = false) {
  const cacheKey = new Request(`https://graxify-audio-cache.invalid/${videoId}`);
  let cached = webAudioCache.get(videoId);
  if (!cached && !preferVision) {
    try { cached = await (await caches.default.match(cacheKey))?.json(); } catch (e) { }
  }
  if (cached && Date.now() - cached.at > 60 * 60 * 1000) { webAudioCache.delete(videoId); cached = null; }
  if (!cached) {
    // Try the same client identity used for catalog search before the VisionOS player.
    try {
      const musicBase = musicBody({ clientName: "WEB_REMIX", clientVersion: MUSIC_VERSION, hl: "id", gl: "ID", platform: "DESKTOP", utcOffsetMinutes: 0 });
      musicBase.videoId = videoId;
      musicBase.contentCheckOk = true;
      musicBase.racyCheckOk = true;
      const musicReply = await youtubePost("player", musicBase);
      const musicFormats = musicReply.streamingData?.adaptiveFormats || [];
      const musicFormat = [140, 139, 251, 250, 249].map(id => musicFormats.find(x => Number(x.itag) === id && x.url && x.audioTrack?.audioIsDefault !== false)).find(Boolean);
      if (musicFormat) cached = { url: musicFormat.url, mimeType: musicFormat.mimeType, client: "WEB_REMIX", at: Date.now() };
    } catch (e) { }
  }
  if (!cached) {
    const base = musicBody({ clientName: "VISIONOS", clientVersion: VISION_VERSION, clientScreen: "WATCH", platform: "MOBILE", deviceMake: "Apple", deviceModel: VISION_MODEL, osName: "visionOS", osVersion: VISION_OS, hl: "en", gl: "US", utcOffsetMinutes: 0 });
    if (!webVisitorCache || Date.now() - webVisitorCache.at > 60 * 60 * 1000) {
      const visitor = await youtubePost("visitor_id", base, true);
      webVisitorCache = { value: visitor.responseContext?.visitorData, at: Date.now() };
    }
    base.context.client.visitorData = webVisitorCache.value;
    base.videoId = videoId;
    base.cpn = crypto.randomUUID().replaceAll("-", "").slice(0, 16);
    base.contentCheckOk = true;
    base.racyCheckOk = true;
    const reply = await youtubePost(`player?t=${crypto.randomUUID().replaceAll("-", "").slice(0, 12)}&id=${videoId}`, base, true);
    const available = reply.streamingData?.adaptiveFormats || [];
    // Prefer AAC for broad Safari/iPhone support; Opus remains a fallback for clients without AAC.
    const chosen = [140, 139, 251, 250, 249].map(id => available.find(x => Number(x.itag) === id && x.url && x.audioTrack?.audioIsDefault !== false)).find(Boolean);
    if (!chosen) throw new Error(reply.playabilityStatus?.reason || "no-audio");
    cached = { url: chosen.url, mimeType: chosen.mimeType, client: "VISIONOS", at: Date.now() };
    webAudioCache.set(videoId, cached);
    try { await caches.default.put(cacheKey, new Response(JSON.stringify(cached), { headers: { "Cache-Control": "public, max-age=3600", "Content-Type": "application/json" } })); } catch (e) { }
  }
  const u = new URL(cached.url);
  const range = request.headers.get("Range");
  const rangeMatch = range?.match(/^bytes=(\d+)-(\d*)$/);
  const total = Number(u.searchParams.get("clen")) || 0;
  const start = rangeMatch ? Number(rangeMatch[1]) : 0;
  const end = rangeMatch ? Math.min(rangeMatch[2] ? Number(rangeMatch[2]) : total - 1, total - 1) : total - 1;
  const isVision = !cached.client || cached.client === "VISIONOS";
  if (rangeMatch && total && isVision) {
    if (start >= total || end < start) return new Response(null, { status: 416, headers: { ...CORS, "Content-Range": `bytes */${total}`, "Content-Length": "0" } });
    u.searchParams.set("range", `${start}-${end}`);
  }
  const upstream = await fetch(u, { headers: { "User-Agent": isVision ? VISION_AGENT : MUSIC_AGENT,
    ...(rangeMatch && total && !isVision ? { Range: `bytes=${start}-${end}` } : range && !total ? { Range: range } : {}) } });
  if (upstream.status === 403 || upstream.status === 410) {
    webAudioCache.delete(videoId);
    try { await caches.default.delete(cacheKey); } catch (e) { }
    if (!isVision) return webAudio(videoId, request, true);
    return json({ error: "Stream expired. Please retry the song." }, 502);
  }
  const headers = new Headers(CORS);
  headers.set("Content-Type", cached.mimeType?.split(";")[0] || upstream.headers.get("Content-Type") || "audio/mp4");
  if (rangeMatch && total) {
    headers.set("Content-Length", String(end - start + 1));
    headers.set("Content-Range", `bytes ${start}-${end}/${total}`);
    headers.set("Accept-Ranges", "bytes");
  } else {
    for (const key of ["Content-Length", "Content-Range", "Accept-Ranges"]) if (upstream.headers.has(key)) headers.set(key, upstream.headers.get(key));
    if (total) headers.set("Accept-Ranges", "bytes");
  }
  headers.set("Cache-Control", "no-store");
  return new Response(upstream.body, { status: rangeMatch && total ? 206 : upstream.status, headers });
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json", ...CORS } });
}

function newCode() {
  const bytes = new Uint8Array(CODE_LENGTH);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => CODE_ALPHABET[b % CODE_ALPHABET.length]).join("");
}

function cleanCode(text) {
  const code = String(text || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  return code.length === CODE_LENGTH && [...code].every((c) => CODE_ALPHABET.includes(c)) ? code : null;
}

function cleanText(value, max) {
  return String(value == null ? "" : value).replace(/[\u0000-\u001f]/g, " ").trim().slice(0, max);
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") return new Response(null, { headers: CORS });
    if (url.pathname === "/" || url.pathname === "/health") return json({ service: "graxify-jam", ok: true });
    if (url.pathname === "/web/search" && request.method === "GET") {
      const q = (url.searchParams.get("q") || "").trim();
      if (q.length < 1) return json({ songs: [] });
      try { return json({ songs: await webSearch(q) }); }
      catch (error) { return json({ error: String(error.message || error).slice(0, 160) }, 502); }
    }
    if (url.pathname.match(/^\/web\/radio\/[A-Za-z0-9_-]{6,20}$/) && request.method === "GET") {
      try { return json({ songs: await webRadio(url.pathname.split("/").pop()) }); }
      catch (error) { return json({ error: String(error.message || error).slice(0, 160) }, 502); }
    }
    if (url.pathname.match(/^\/web\/audio\/[A-Za-z0-9_-]{6,20}$/) && request.method === "GET") {
      try { return await webAudio(url.pathname.split("/").pop(), request); }
      catch (error) { return json({ error: String(error.message || error).slice(0, 160) }, 502); }
    }
    if (isAccountPath(url.pathname)) return handleAccounts(request, env, url, json);

    // POST /jam/new {member, name, platform} → {code}
    if (url.pathname === "/jam/new" && request.method === "POST") {
      let body = {};
      try { body = await request.json(); } catch (e) { return json({ error: "bad-request" }, 400); }
      const member = cleanText(body.member, 64);
      if (!member) return json({ error: "bad-request" }, 400);
      for (let attempt = 0; attempt < 5; attempt++) {
        const code = newCode();
        const stub = env.JAM.get(env.JAM.idFromName(code));
        const reply = await stub.fetch("https://jam/init", {
          method: "POST",
          body: JSON.stringify({ code, member, name: cleanText(body.name, 40) }),
        });
        if (reply.status === 200) return json({ code });
      }
      return json({ error: "busy" }, 503);
    }

    // GET /jam/<code> (about a Jam, for the join page) and GET /jam/<code>/ws (joining it)
    const match = url.pathname.match(/^\/jam\/([A-Za-z0-9]+)(\/ws)?$/);
    if (match) {
      const code = cleanCode(match[1]);
      if (!code) return json({ error: "no-jam" }, 404);
      const stub = env.JAM.get(env.JAM.idFromName(code));
      if (match[2]) {
        if (request.headers.get("Upgrade") !== "websocket") return json({ error: "websocket-only" }, 426);
        return stub.fetch(request);
      }
      const reply = await stub.fetch("https://jam/info");
      return new Response(reply.body, { status: reply.status, headers: { "Content-Type": "application/json", ...CORS } });
    }
    return json({ error: "not-found" }, 404);
  },
};

export class Jam {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.state = null;
    ctx.blockConcurrencyWhile(async () => {
      this.state = (await ctx.storage.get("state")) || null;
    });
    // Answered without waking the Jam up, so players can keep the connection alive cheaply.
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('{"type":"keepalive"}', '{"type":"keepalive-ok"}'));
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/init") {
      if (this.state) return json({ error: "taken" }, 409);
      const body = await request.json();
      this.state = {
        code: body.code, host: body.member, hostName: body.name || "Host", created: Date.now(),
        settings: { guestsControl: true },
        queue: [], index: -1, playing: false, pos: 0, updated: Date.now(), version: 1, nextKey: 1,
      };
      await this.save();
      return json({ code: body.code });
    }
    if (url.pathname === "/info") {
      if (!this.state) return json({ error: "no-jam" }, 404);
      const song = this.state.queue[this.state.index];
      return json({
        code: this.state.code, host: this.state.hostName, members: this.members().length,
        nowPlaying: song ? { title: song.title, artist: song.artist, cover: song.cover } : null,
      });
    }

    // Joining.
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    const member = cleanText(url.searchParams.get("member"), 64);
    const name = cleanText(url.searchParams.get("name"), 40) || "Teman";
    const platform = cleanText(url.searchParams.get("platform"), 16);
    this.ctx.acceptWebSocket(server);
    const refuse = (code) => {
      server.send(JSON.stringify({ type: "error", code }));
      server.close(4000, code);
      return new Response(null, { status: 101, webSocket: client });
    };
    if (!this.state) return refuse("no-jam");
    if (!member) return refuse("bad-request");
    // The same person joining again (a new connection after a network change) replaces the old one.
    for (const ws of this.ctx.getWebSockets()) {
      const info = ws.deserializeAttachment();
      if (ws !== server && info && info.member === member) {
        try { ws.close(4001, "replaced"); } catch (e) { }
      }
    }
    if (this.members().filter((m) => m.member !== member).length >= MAX_MEMBERS) return refuse("full");
    server.serializeAttachment({ member, name, platform, joined: Date.now() });
    if (member === this.state.host && name) this.state.hostName = name;
    await this.ctx.storage.deleteAlarm();
    await this.scheduleEnd();
    server.send(JSON.stringify({ type: "welcome", you: member, host: member === this.state.host }));
    this.broadcast({ type: "joined", name });
    this.sendState();
    return new Response(null, { status: 101, webSocket: client });
  }

  members() {
    const seen = new Map();
    for (const ws of this.ctx.getWebSockets()) {
      const info = ws.deserializeAttachment();
      if (info && info.member && ws.readyState === 1) seen.set(info.member, info);
    }
    return [...seen.values()].map((m) => ({ member: m.member, name: m.name, platform: m.platform, host: this.state && m.member === this.state.host }));
  }

  async webSocketMessage(ws, message) {
    if (!this.state) return;
    if (typeof message !== "string" || message.length > MAX_MESSAGE) return;
    let msg;
    try { msg = JSON.parse(message); } catch (e) { return; }
    const info = ws.deserializeAttachment() || {};
    const isHost = info.member === this.state.host;
    const canControl = isHost || this.state.settings.guestsControl;
    const s = this.state;
    const now = Date.now();
    const current = s.queue[s.index];
    const position = () => (s.playing ? s.pos + (now - s.updated) / 1000 : s.pos);
    const startAt = (index) => {
      s.index = index;
      s.pos = 0;
      s.playing = index >= 0 && index < s.queue.length;
      s.updated = now;
    };

    switch (msg.type) {
      case "ping":
        ws.send(JSON.stringify({ type: "pong", t: msg.t, server: Date.now() }));
        return;
      case "add": {
        const songs = Array.isArray(msg.songs) ? msg.songs : [];
        const fresh = [];
        for (const song of songs.slice(0, 100)) {
          const videoId = cleanText(song.videoId, 20);
          if (!/^[A-Za-z0-9_-]{6,20}$/.test(videoId)) continue;
          fresh.push({
            key: s.nextKey++, videoId,
            title: cleanText(song.title, 200), artist: cleanText(song.artist, 200), album: cleanText(song.album, 200),
            seconds: Math.max(0, Math.min(Number(song.seconds) || 0, 6 * 3600)), cover: cleanText(song.cover, 500),
            by: info.member, byName: info.name,
          });
        }
        if (fresh.length === 0) return;
        const room = MAX_QUEUE - s.queue.length;
        if (room <= 0) { ws.send(JSON.stringify({ type: "error", code: "queue-full" })); return; }
        const added = fresh.slice(0, room);
        const before = s.queue.length;
        // "Play next" goes right after the current song; otherwise at the end.
        const at = msg.next && s.index >= 0 && s.index < before ? s.index + 1 : before;
        s.queue.splice(at, 0, ...added);
        // Nothing to play before (an empty Jam, or the end was reached): start the first new song.
        if (s.index < 0 || s.index >= before) startAt(at);
        this.broadcast({ type: "added", name: info.name, count: added.length, title: added[0].title });
        break;
      }
      case "remove": {
        if (!canControl && !s.queue.some((q) => q.key === msg.key && q.by === info.member)) return;
        const i = s.queue.findIndex((q) => q.key === msg.key);
        if (i < 0) return;
        s.queue.splice(i, 1);
        if (i < s.index) s.index--;
        else if (i === s.index) {
          if (s.index >= s.queue.length) { s.index = s.queue.length - 1; s.playing = false; s.pos = 0; s.updated = now; }
          else startAt(s.index);
        }
        break;
      }
      case "move": {
        if (!canControl) return;
        const from = s.queue.findIndex((q) => q.key === msg.key);
        const to = Math.max(0, Math.min(Number(msg.to) | 0, s.queue.length - 1));
        if (from < 0 || from === to) return;
        const playingKey = current && current.key;
        const [item] = s.queue.splice(from, 1);
        s.queue.splice(to, 0, item);
        if (playingKey != null) s.index = s.queue.findIndex((q) => q.key === playingKey);
        break;
      }
      case "jump": {
        if (!canControl) return;
        const i = s.queue.findIndex((q) => q.key === msg.key);
        if (i < 0) return;
        startAt(i);
        break;
      }
      case "play":
      case "pause":
      case "seek": {
        if (!canControl || !current) return;
        const pos = msg.pos == null ? position() : Math.max(0, Math.min(Number(msg.pos) || 0, current.seconds || 6 * 3600));
        s.pos = pos;
        s.updated = now;
        if (msg.type === "play") s.playing = true;
        if (msg.type === "pause") s.playing = false;
        break;
      }
      case "next":
        if (!canControl) return;
        if (s.index + 1 < s.queue.length) startAt(s.index + 1);
        else { s.playing = false; s.pos = 0; s.updated = now; }
        break;
      case "prev":
        if (!canControl) return;
        if (position() > 4 || s.index <= 0) { s.pos = 0; s.updated = now; }
        else startAt(s.index - 1);
        break;
      case "ended":
        // Every player says so when the song finishes; the first one moves the Jam on.
        if (!current || msg.key !== current.key) return;
        // A player whose stream broke off, or that jumped past the end while catching up, says "ended" early.
        // Only believe it once the Jam's own clock is near the end of the song too.
        if (!this.nearEnd(current, position())) return;
        if (s.index + 1 < s.queue.length) startAt(s.index + 1);
        else { s.index = s.queue.length; s.playing = false; s.pos = 0; s.updated = now; }
        break;
      case "settings":
        if (!isHost) return;
        if (typeof msg.guestsControl === "boolean") s.settings.guestsControl = msg.guestsControl;
        break;
      case "kick": {
        if (!isHost || msg.member === s.host) return;
        for (const other of this.ctx.getWebSockets()) {
          const o = other.deserializeAttachment();
          if (o && o.member === msg.member) {
            try { other.send(JSON.stringify({ type: "kicked" })); other.close(4002, "kicked"); } catch (e) { }
          }
        }
        break;
      }
      case "end":
        if (!isHost) return;
        this.broadcast({ type: "jam-ended" });
        for (const other of this.ctx.getWebSockets()) { try { other.close(4003, "ended"); } catch (e) { } }
        this.state = null;
        await this.ctx.storage.deleteAll();
        return;
      default:
        return;
    }
    s.version++;
    await this.save();
    await this.scheduleEnd();
    this.sendState();
  }

  nearEnd(song, pos) {
    return song.seconds > 0 ? pos >= song.seconds - END_SLACK : pos >= 20;
  }

  // In case nobody reports the end (every player stopped early, or all went quiet), the Jam moves on by itself.
  async scheduleEnd() {
    const s = this.state;
    if (!s) return;
    const song = s.queue[s.index];
    if (!s.playing || !song || !(song.seconds > 0)) return;
    if (!this.ctx.getWebSockets().some((ws) => ws.readyState === 1)) return;
    const left = song.seconds - (s.pos + (Date.now() - s.updated) / 1000);
    await this.ctx.storage.setAlarm(Date.now() + Math.max(0, left) * 1000 + END_GRACE * 1000);
  }

  async webSocketClose(ws) {
    await this.left(ws);
  }

  async webSocketError(ws) {
    await this.left(ws);
  }

  async left(ws) {
    if (!this.state) return;
    const info = ws.deserializeAttachment();
    const others = this.ctx.getWebSockets().filter((o) => o !== ws && o.readyState === 1);
    if (info && !others.some((o) => (o.deserializeAttachment() || {}).member === info.member)) {
      this.broadcast({ type: "left", name: info.name }, ws);
    }
    this.sendState(ws);
    if (others.length === 0) await this.ctx.storage.setAlarm(Date.now() + IDLE_LIFETIME);
  }

  async alarm() {
    if (this.ctx.getWebSockets().some((ws) => ws.readyState === 1)) {
      const s = this.state;
      const song = s && s.queue[s.index];
      if (!song || !s.playing || !(song.seconds > 0)) return;
      const now = Date.now();
      const pos = s.pos + (now - s.updated) / 1000;
      if (pos < song.seconds + END_GRACE - 1) { await this.scheduleEnd(); return; }
      if (s.index + 1 < s.queue.length) { s.index++; s.pos = 0; s.playing = true; }
      else { s.index = s.queue.length; s.playing = false; s.pos = 0; }
      s.updated = now;
      s.version++;
      await this.save();
      await this.scheduleEnd();
      this.sendState();
      return;
    }
    this.state = null;
    await this.ctx.storage.deleteAll();
  }

  async save() {
    await this.ctx.storage.put("state", this.state);
  }

  snapshot() {
    const s = this.state;
    return {
      type: "state", server: Date.now(), code: s.code, host: s.host, hostName: s.hostName, settings: s.settings,
      queue: s.queue, index: s.index, playing: s.playing, pos: s.pos, updated: s.updated, version: s.version,
      members: this.members(),
    };
  }

  sendState(except) {
    if (!this.state) return;
    this.broadcast(this.snapshot(), except);
  }

  broadcast(message, except) {
    const text = JSON.stringify(message);
    for (const ws of this.ctx.getWebSockets()) {
      if (ws === except || ws.readyState !== 1) continue;
      try { ws.send(text); } catch (e) { }
    }
  }
}
