# Spotify Web Player

Goal: sign in to Spotify inside Graxify and play through Spotify's own web player. The Windows version has it (`GraxifySpotify.cs`, WebView2); Android and Linux are still a plan. The Spotify **playlist import**, which finds the songs on YouTube Music, is separate.

## What makes it hard

- **DRM.** Spotify's web player needs Widevine. Graxify must not decrypt or save the audio, so a real browser engine has to play it.
- **No Graxify audio features.** The sound never passes through Graxify's own player: no equalizer, ReplayGain, gapless playback, exclusive output, offline songs or output device choice.
- **Spotify's terms.** Driving the web player from another app is not something Spotify offers. It can break without warning, and the user's account carries the risk. The official Web Playback SDK needs Premium and a registered app that Spotify approves.

## Per platform

| Platform | Engine | To find out first |
|---|---|---|
| Android | System WebView with protected media allowed | Does playback continue with the screen off? Does Spotify accept sign-in in a WebView? |
| Windows | WebView2 | Built. Widevine works in WebView2 (checked with runtime 145). The WebView2 libraries are inside Graxify.exe; the runtime comes with Windows or Edge. |
| Linux | WebKitGTK | Widevine is normally not available there. Likely fallback: control the user's own Spotify app over MPRIS. |

## Suggested order

1. Android test build: open the web player in a visible WebView, sign in, play, turn the screen off. Stop here if this fails.
2. Connect play, pause, next, seek and song details to Graxify's player screen and notification.
3. Windows with WebView2 (done first, since it could be tried on a PC directly).
4. Linux through MPRIS only.

## Rules

- Sign-in happens only on Spotify's own page. Graxify never sees the password and never sends Spotify cookies anywhere.
- No ad blocking, no Premium bypass, no recording or downloading.
- Off by default, with the risk explained before sign-in.
