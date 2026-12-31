using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media.Imaging;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.Wpf;

// Spotify's own web player inside Graxify, in the browser engine that comes with Windows (WebView2).
// Spotify signs the listener in, plays the sound and shows its ads; Graxify only gives the page its colours, reads what
// is playing and presses the page's own buttons. It never sees the password and never touches the audio.

internal static class SpotifyTexts
{
    private static readonly Dictionary<string, string> English = new Dictionary<string, string>
    {
        { "spNav", "◉    Spotify" },
        { "spIntroTitle", "Your Spotify, inside Graxify" },
        { "spIntro", "This opens Spotify's own web player here. You sign in on Spotify's page; Graxify never sees your password. A free account works too, with Spotify's usual ads." },
        { "spRisk", "Good to know: this is not an official Spotify app. It can stop working when Spotify changes its site, and Spotify could object to it, so using it is at your own risk. Graxify's equalizer, lyrics, downloads and sound output choice do not work for Spotify songs." },
        { "spOpen", "Open Spotify" }, { "spBack", "Back" }, { "spReload", "Reload" }, { "spSignOut", "Remove Spotify from this PC" },
        { "spSignOutAsk", "Click again to remove" },
        { "spLoading", "Opening Spotify…" }, { "spRemoved", "Spotify sign-in and data removed from this PC" },
        { "spNoRuntime", "Spotify needs Microsoft Edge WebView2, which is missing on this PC. Install it from Microsoft (free), then try again." },
        { "spGetRuntime", "Get WebView2" }, { "spFailed", "Spotify could not be opened: {0}" },
        { "spCrashed", "The Spotify page stopped. Open it again." }, { "spPlaying", "Playing from Spotify" },
        { "spInJam", "A Jam is playing. Pause or leave it before playing Spotify." }
    };

    private static readonly Dictionary<string, string> Indonesian = new Dictionary<string, string>
    {
        { "spNav", "◉    Spotify" },
        { "spIntroTitle", "Spotify kamu, di dalam Graxify" },
        { "spIntro", "Ini membuka web player resmi Spotify di sini. Kamu masuk di halaman Spotify sendiri; Graxify tidak pernah melihat kata sandimu. Akun gratis juga bisa, dengan iklan Spotify seperti biasa." },
        { "spRisk", "Perlu tahu: ini bukan aplikasi resmi Spotify. Bisa berhenti berfungsi kalau Spotify mengubah situsnya, dan Spotify bisa saja tidak setuju, jadi risikonya kamu tanggung sendiri. Equalizer, lirik, download, dan pilihan output suara Graxify tidak berlaku untuk lagu Spotify." },
        { "spOpen", "Buka Spotify" }, { "spBack", "Kembali" }, { "spReload", "Muat ulang" }, { "spSignOut", "Hapus Spotify dari PC ini" },
        { "spSignOutAsk", "Klik lagi untuk menghapus" },
        { "spLoading", "Membuka Spotify…" }, { "spRemoved", "Akun dan data Spotify dihapus dari PC ini" },
        { "spNoRuntime", "Spotify butuh Microsoft Edge WebView2, yang belum ada di PC ini. Pasang dari Microsoft (gratis), lalu coba lagi." },
        { "spGetRuntime", "Ambil WebView2" }, { "spFailed", "Spotify tidak bisa dibuka: {0}" },
        { "spCrashed", "Halaman Spotify berhenti. Buka lagi." }, { "spPlaying", "Diputar dari Spotify" },
        { "spInJam", "Jam sedang diputar. Jeda atau keluar dulu sebelum memutar Spotify." }
    };

    public static string Get(string language, string key)
    {
        string text;
        if (language == "id" && Indonesian.TryGetValue(key, out text)) return text;
        return English.TryGetValue(key, out text) ? text : key;
    }
}

internal sealed class SpotifyState
{
    public string Title = "", Artist = "", Cover = "";
    public bool Playing, Shuffle;
    public int Repeat;
    public double Position, Duration;
}

// The browser part. Kept apart so that WebView2 is only loaded once the listener opens Spotify.
internal sealed class SpotifyView
{
    private const string Home = "https://open.spotify.com/";
    private static readonly string[] SignInHosts = { "spotify.com", "accounts.google.com", "facebook.com", "appleid.apple.com" };

    private readonly WebView2 view = new WebView2 { DefaultBackgroundColor = System.Drawing.Color.FromArgb(255, 21, 19, 30), ZoomFactor = 0.85 };
    public event Action<SpotifyState> Changed;
    public event Action Loaded;
    public event Action Crashed;

    public FrameworkElement Element { get { return view; } }

    public static bool IsInstalled()
    {
        PrepareLoader();
        try { return !String.IsNullOrEmpty(CoreWebView2Environment.GetAvailableBrowserVersionString()); }
        catch (WebView2RuntimeNotFoundException) { return false; }
    }

    private static string Folder { get { return Path.Combine(AppInfo.DataDirectory, "Spotify"); } }
    private static bool loaderReady;

    // The small native part of WebView2 cannot be loaded from inside Graxify.exe, so it is written next to the settings.
    private static void PrepareLoader()
    {
        if (loaderReady) return;
        string folder = Path.Combine(Folder, "loader");
        string file = Path.Combine(folder, "WebView2Loader.dll");
        using (Stream stream = typeof(SpotifyView).Assembly.GetManifestResourceStream("WebView2Loader.dll"))
        using (MemoryStream copy = new MemoryStream())
        {
            stream.CopyTo(copy);
            byte[] data = copy.ToArray();
            if (!File.Exists(file) || !File.ReadAllBytes(file).SequenceEqual(data))
            {
                Directory.CreateDirectory(folder);
                File.WriteAllBytes(file, data);
            }
        }
        CoreWebView2Environment.SetLoaderDllFolderPath(folder);
        loaderReady = true;
    }

    public async Task Start()
    {
        PrepareLoader();
        // Graxify's play button presses the page's button by script, which browsers do not count as a click.
        CoreWebView2EnvironmentOptions options = new CoreWebView2EnvironmentOptions("--autoplay-policy=no-user-gesture-required");
        CoreWebView2Environment environment = await CoreWebView2Environment.CreateAsync(null, Path.Combine(Folder, "profile"), options);
        await view.EnsureCoreWebView2Async(environment);
        CoreWebView2 core = view.CoreWebView2;
        core.Settings.AreDevToolsEnabled = false;
        core.Settings.IsStatusBarEnabled = false;
        core.Settings.IsPasswordAutosaveEnabled = false;
        core.Settings.IsGeneralAutofillEnabled = false;
        core.PermissionRequested += delegate(object sender, CoreWebView2PermissionRequestedEventArgs args)
        {
            args.State = CoreWebView2PermissionState.Deny;
        };
        core.NewWindowRequested += delegate(object sender, CoreWebView2NewWindowRequestedEventArgs args)
        {
            Uri uri;
            if (!Uri.TryCreate(args.Uri, UriKind.Absolute, out uri)) return;
            // Sign-in windows stay in this browser; other links open in the listener's own one.
            if (SignInHosts.Any(host => uri.Host == host || uri.Host.EndsWith("." + host, StringComparison.OrdinalIgnoreCase))) return;
            args.Handled = true;
            if (uri.Scheme != "https" && uri.Scheme != "http") return;
            try { Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true }); }
            catch (System.ComponentModel.Win32Exception) { }
        };
        core.WebMessageReceived += delegate(object sender, CoreWebView2WebMessageReceivedEventArgs args)
        {
            if (args.Source.StartsWith(Home, StringComparison.OrdinalIgnoreCase)) Read(args.WebMessageAsJson);
        };
        core.NavigationCompleted += delegate { if (Loaded != null) Loaded(); };
        core.ProcessFailed += delegate(object sender, CoreWebView2ProcessFailedEventArgs args)
        {
            if (args.ProcessFailedKind != CoreWebView2ProcessFailedKind.BrowserProcessExited && args.ProcessFailedKind != CoreWebView2ProcessFailedKind.RenderProcessExited) return;
            if (Crashed != null) Crashed();
        };
        await core.AddScriptToExecuteOnDocumentCreatedAsync(PageScript);
        core.Navigate(Home);
    }

    private void Read(string json)
    {
        object node;
        try { node = new JavaScriptSerializer().DeserializeObject(json); }
        catch (ArgumentException) { return; }
        SpotifyState state = new SpotifyState
        {
            Title = Text(node, "title"), Artist = Text(node, "artist"), Cover = Text(node, "cover"),
            Playing = Text(node, "playing") == "True", Shuffle = Text(node, "shuffle") == "True",
            Repeat = Web.Int(node, "repeat"), Position = Web.Number(node, "position", 0), Duration = Web.Number(node, "duration", 0)
        };
        if (Changed != null) Changed(state);
    }

    private static string Text(object node, string key)
    {
        return Convert.ToString(Web.Child(node, key), CultureInfo.InvariantCulture) ?? "";
    }

    // One of the page's own buttons, "pause" (only when it plays), or its "seek" and "volume" sliders from 0 to 1.
    public void Send(string command, double value)
    {
        CoreWebView2 core = view.CoreWebView2;
        if (core == null || !core.Source.StartsWith(Home, StringComparison.OrdinalIgnoreCase)) return;
        core.ExecuteScriptAsync("window.graxify&&graxify('" + command + "'," + value.ToString("0.#####", CultureInfo.InvariantCulture) + ")");
    }

    public void Back()
    {
        if (view.CoreWebView2 != null && view.CoreWebView2.CanGoBack) view.CoreWebView2.GoBack();
    }

    public void Reload()
    {
        if (view.CoreWebView2 != null) view.CoreWebView2.Navigate(Home);
    }

    public async Task Forget()
    {
        if (view.CoreWebView2 != null) await view.CoreWebView2.Profile.ClearBrowsingDataAsync();
    }

    public void Close()
    {
        view.Dispose();
    }

    private const string PageScript = @"(() => {
  if (window !== top || location.hostname !== 'open.spotify.com') return;
  // The page can have several players; one of them gives the sound.
  const sounds = new Set();
  const proto = HTMLMediaElement.prototype, play = proto.play;
  proto.play = function () { sounds.add(this); return play.apply(this, arguments); };
  const find = id => document.querySelector('[data-testid=""' + id + '""]');
  const seconds = text => { const m = /^-?(\d+(?::\d+)+)$/.exec((text || '').trim()); return m ? m[1].split(':').reduce((a, b) => a * 60 + +b, 0) : 0; };
  const slide = (id, part) => {
    const input = document.querySelector('[data-testid=""' + id + '""] input[type=range]');
    if (!input) return;
    const from = +input.min || 0, to = +input.max || 1;
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, from + (to - from) * part);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    input.dispatchEvent(new Event('change', { bubbles: true }));
  };
  const audible = () => [...sounds].filter(s => !s.paused && !s.ended && !s.muted);
  const playing = () => sounds.size ? audible().length > 0 : !!navigator.mediaSession && navigator.mediaSession.playbackState === 'playing';
  const buttons = { play: 'control-button-playpause', next: 'control-button-skip-forward', previous: 'control-button-skip-back', shuffle: 'control-button-shuffle', repeat: 'control-button-repeat' };
  window.graxify = (what, value) => {
    if (what === 'seek') return slide('playback-progressbar', value);
    if (what === 'volume') return slide('volume-bar', value);
    if (what === 'pause') {
      if (!playing()) return;
      what = 'play';
      // The page's button can be switched off for a moment; Graxify's own song must not play over it.
      const old = audible();
      setTimeout(() => old.forEach(s => s.pause()), 400);
    }
    const button = find(buttons[what]);
    if (button) button.click();
  };
  // The black ground between the page's sheets gives way to Graxify's light.
  const clear = () => {
    for (const start of [find('global-nav-bar'), document.getElementById('main-view'), document.getElementById('Desktop_LeftSidebar_Id'), find('now-playing-bar')])
      for (let e = start; e && e.id !== 'main' && e !== document.body; e = e.parentElement)
        if (getComputedStyle(e).backgroundColor === 'rgb(0, 0, 0)') e.style.setProperty('background-color', 'transparent', 'important');
  };
  let last = '';
  setInterval(() => {
    clear();
    const about = navigator.mediaSession && navigator.mediaSession.metadata;
    const position = seconds((find('playback-position') || {}).textContent);
    const length = ((find('playback-duration') || {}).textContent || '').trim();
    const art = about && about.artwork && about.artwork.length ? about.artwork[about.artwork.length - 1].src : '';
    const checked = id => { const b = find(id); return b ? b.getAttribute('aria-checked') : ''; };
    const state = { title: about ? about.title : '', artist: about ? about.artist : '', cover: art, playing: playing(),
      shuffle: checked(buttons.shuffle) === 'true', repeat: { 'true': 1, mixed: 2 }[checked(buttons.repeat)] || 0,
      position: position, duration: length[0] === '-' ? position + seconds(length) : seconds(length) };
    const text = JSON.stringify(state);
    if (text !== last) { last = text; chrome.webview.postMessage(state); }
  }, 500);
  const css = `
    html, body, #main { background: linear-gradient(150deg, #1d1a30 0%, #14131e 45%, #201a28 100%) fixed !important; }
    .encore-dark-theme, .encore-base-set {
      --background-base: #1f1c2e !important; --background-highlight: #2a263c !important; --background-press: #191725 !important;
      --background-elevated-base: #29253a !important; --background-elevated-highlight: #353049 !important; --background-tinted-base: rgba(255,255,255,.08) !important;
      --background-tinted-highlight: rgba(255,255,255,.13) !important;
      --text-bright-accent: #AFA2EC !important; --essential-bright-accent: #AFA2EC !important; }
    .encore-bright-accent-set { --background-base: #AFA2EC !important; --background-highlight: #C2B7F2 !important; --background-press: #9A8CD8 !important; }
    #main-view, #Desktop_LeftSidebar_Id, #Desktop_PanelContainer_Id { border-radius: 14px !important; box-shadow: inset 0 0 0 1px rgba(255,255,255,.1) !important; overflow: hidden }
    ::-webkit-scrollbar { width: 10px; height: 10px } ::-webkit-scrollbar-thumb { background: rgba(175,162,236,.35); border-radius: 6px }
  `;
  const dress = () => { const style = document.createElement('style'); style.textContent = css; document.head.appendChild(style); };
  if (document.head) dress(); else document.addEventListener('DOMContentLoaded', dress);
})();";
}

internal sealed partial class PlayerWindow
{
    private Button spotifyButton;
    private Grid spotifyPanel;
    private Grid spotifyHost;
    private StackPanel spotifyIntro;
    private DockPanel spotifyBar;
    private TextBlock spotifyNote;
    private SpotifyView spotify;
    private SpotifyState spotifyState;
    private bool spotifyReady;
    private bool spotifyAccepted;
    private bool spotifyStarting;
    // Spotify is what the player bar shows and controls.
    private bool spotifyOn;
    private string spotifyCover;
    private Grid pageHeader;
    private ColumnDefinition nowColumn;

    private bool narrowWindow;

    // The song panel at the right gives its room to the page in a small window (the player bar shows the song too) and to Spotify.
    private void SizeNowPanel()
    {
        nowColumn.Width = new GridLength(IsSpotifyMode || narrowWindow ? 0 : 300);
    }

    private bool IsSpotifyMode { get { return libraryMode == "Spotify"; } }

    private string TSp(string key)
    {
        return SpotifyTexts.Get(language, key);
    }

    private Button MakeSpotifyButton()
    {
        spotifyButton = MakeButton("", "Transparent", "#DEDDE3", new Thickness(12, 9, 12, 9));
        spotifyButton.HorizontalContentAlignment = HorizontalAlignment.Left;
        spotifyButton.Click += delegate { SetLibraryMode("Spotify"); };
        return spotifyButton;
    }

    private void BuildSpotifyPanel(Grid main)
    {
        spotifyPanel = new Grid { Visibility = Visibility.Collapsed };
        spotifyPanel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        spotifyPanel.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        Grid.SetRow(spotifyPanel, 1);
        main.Children.Add(spotifyPanel);
        spotifyBar = new DockPanel { Margin = new Thickness(0, 0, 0, 8), Visibility = Visibility.Collapsed, LastChildFill = false };
        spotifyPanel.Children.Add(spotifyBar);
        spotifyHost = new Grid();
        Border box = new Border { Background = PanelBrush, BorderBrush = GlassEdge(), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(18), Padding = new Thickness(9), Child = spotifyHost };
        Grid.SetRow(box, 1);
        spotifyPanel.Children.Add(box);
        spotifyIntro = new StackPanel { MaxWidth = 520, VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(20) };
        spotifyHost.Children.Add(spotifyIntro);
    }

    // A web page always lies on top of everything else in the window, so it steps aside for anything that opens over it.
    private UIElement[] SpotifyCovers()
    {
        return new UIElement[] { settingsLayer, dialogLayer, serverLayer, lyricsLayer, recapLayer, eqPanel }.Where(layer => layer != null).ToArray();
    }

    private void WatchSpotifyCovers()
    {
        foreach (UIElement layer in SpotifyCovers()) layer.IsVisibleChanged += delegate { ShowSpotifyView(); };
    }

    private void ShowSpotifyView()
    {
        if (spotify == null) return;
        bool covered = SpotifyCovers().Any(layer => layer.Visibility == Visibility.Visible);
        spotify.Element.Visibility = IsSpotifyMode && spotifyReady && !covered ? Visibility.Visible : Visibility.Hidden;
    }

    private void UpdateSpotifyPage()
    {
        bool active = IsSpotifyMode;
        spotifyButton.Content = TSp("spNav");
        spotifyButton.Background = MakeBrush(active ? "#26223A" : "Transparent");
        spotifyButton.Foreground = MakeBrush(active ? "#D4CCF5" : spotifyOn ? "#AFA2EC" : "#DEDDE3");
        spotifyPanel.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
        pageHeader.Visibility = active ? Visibility.Collapsed : Visibility.Visible;
        SizeNowPanel();
        ShowSpotifyView();
        if (!active) return;
        libraryContent.Visibility = Visibility.Collapsed;
        if (eqPanel.Visibility == Visibility.Visible) ToggleEqualizerPanel();
        BuildSpotifyBar();
        if (spotify != null) return;
        if (spotifyAccepted) OpenSpotify();
        else ShowSpotifyIntro(null, false);
    }

    private void BuildSpotifyBar()
    {
        spotifyBar.Children.Clear();
        spotifyBar.Visibility = spotifyReady ? Visibility.Visible : Visibility.Collapsed;
        Button back = MakeSettingsAction("‹  " + TSp("spBack"), false);
        back.Click += delegate { if (spotify != null) spotify.Back(); };
        Button reload = MakeSettingsAction(TSp("spReload"), false);
        reload.Margin = new Thickness(8, 0, 0, 0);
        reload.Click += delegate { if (spotify != null) spotify.Reload(); };
        Button remove = MakeSettingsAction(TSp("spSignOut"), false);
        bool asked = false;
        remove.Click += delegate
        {
            if (asked) RemoveSpotify();
            asked = true;
            remove.Content = TSp("spSignOutAsk");
        };
        DockPanel.SetDock(remove, Dock.Right);
        spotifyBar.Children.Add(remove);
        spotifyBar.Children.Add(back);
        spotifyBar.Children.Add(reload);
    }

    private void ShowSpotifyIntro(string problem, bool missing)
    {
        spotifyIntro.Children.Clear();
        spotifyIntro.Visibility = Visibility.Visible;
        spotifyIntro.Children.Add(MakeText(TSp("spIntroTitle"), 22, "#F2F0FA", FontWeights.SemiBold));
        foreach (string part in new[] { TSp("spIntro"), TSp("spRisk") })
        {
            TextBlock text = MakeText(part, 13, "#B0ADB9", null);
            text.TextWrapping = TextWrapping.Wrap;
            text.LineHeight = 20;
            text.Margin = new Thickness(0, 12, 0, 0);
            spotifyIntro.Children.Add(text);
        }
        StackPanel row = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 20, 0, 0) };
        Button open = MakeButton(TSp("spOpen"), "#AFA2EC", "#1B1730", new Thickness(20, 10, 20, 10));
        open.FontWeight = FontWeights.Bold;
        open.Click += delegate
        {
            spotifyAccepted = true;
            SaveState();
            OpenSpotify();
        };
        row.Children.Add(open);
        if (missing)
        {
            Button get = MakeButton(TSp("spGetRuntime"), "#26223A", "#D4CCF5", new Thickness(16, 10, 16, 10));
            get.Margin = new Thickness(8, 0, 0, 0);
            get.Click += delegate { Process.Start(new ProcessStartInfo("https://developer.microsoft.com/microsoft-edge/webview2/") { UseShellExecute = true }); };
            row.Children.Add(get);
        }
        spotifyIntro.Children.Add(row);
        spotifyNote = MakeText(problem ?? "", 12, problem == null ? "#95939E" : "#E8A0A0", null);
        spotifyNote.TextWrapping = TextWrapping.Wrap;
        spotifyNote.Margin = new Thickness(0, 14, 0, 0);
        spotifyIntro.Children.Add(spotifyNote);
    }

    private async void OpenSpotify()
    {
        if (spotify != null || spotifyStarting) return;
        spotifyStarting = true;
        ShowSpotifyIntro(null, false);
        spotifyNote.Text = TSp("spLoading");
        try
        {
            if (!SpotifyView.IsInstalled())
            {
                ShowSpotifyIntro(TSp("spNoRuntime"), true);
                return;
            }
            SpotifyView opened = new SpotifyView();
            spotify = opened;
            opened.Changed += delegate(SpotifyState state) { if (spotify == opened) SpotifyChanged(state); };
            opened.Loaded += delegate
            {
                if (spotify != opened || spotifyReady) return;
                spotifyReady = true;
                spotifyIntro.Visibility = Visibility.Collapsed;
                BuildSpotifyBar();
                ShowSpotifyView();
            };
            opened.Crashed += delegate
            {
                Dispatcher.BeginInvoke(new Action(delegate
                {
                    if (spotify != opened) return;
                    CloseSpotify();
                    ShowSpotifyIntro(TSp("spCrashed"), false);
                }));
            };
            // The page needs a place in the window before it can start.
            opened.Element.Visibility = Visibility.Hidden;
            spotifyHost.Children.Add(opened.Element);
            await opened.Start();
        }
        catch (Exception ex)
        {
            CloseSpotify();
            ShowSpotifyIntro(String.Format(TSp("spFailed"), ex.Message), false);
        }
        finally
        {
            spotifyStarting = false;
        }
    }

    private void CloseSpotify()
    {
        LeaveSpotify();
        SpotifyView old = spotify;
        spotify = null;
        spotifyReady = false;
        spotifyState = null;
        spotifyBar.Visibility = Visibility.Collapsed;
        if (old == null) return;
        spotifyHost.Children.Remove(old.Element);
        old.Close();
    }

    private async void RemoveSpotify()
    {
        if (spotify == null) return;
        try { await spotify.Forget(); }
        catch (Exception ex)
        {
            ShowMessage(ex.Message);
            return;
        }
        CloseSpotify();
        spotifyAccepted = false;
        SaveState();
        ShowSpotifyIntro(null, false);
        ShowMessage(TSp("spRemoved"));
    }

    // ───── The player bar ─────

    private void SpotifyChanged(SpotifyState state)
    {
        bool started = state.Playing && (spotifyState == null || !spotifyState.Playing);
        spotifyState = state;
        if (started && InJam && JamPlaying)
        {
            // The Jam keeps its own clock for everyone; two songs at once is no use.
            PauseSpotify();
            spotifyState.Playing = false;
            ShowMessage(TSp("spInJam"));
            return;
        }
        if (started && !spotifyOn)
        {
            // One sound at a time: what Graxify played waits.
            if (engine.IsOpening || (engine.IsActive && currentTrack != null && currentTrack.IsRadio)) engine.Stop();
            else if (engine.IsPlaying) engine.Pause();
            MarkPlayingStation();
            spotifyOn = true;
            spotifyCover = null;
            spotify.Send("volume", volumeSlider.Value);
            spotifyButton.Foreground = MakeBrush(IsSpotifyMode ? "#D4CCF5" : "#AFA2EC");
            ShowMessage(TSp("spPlaying"));
        }
        if (!spotifyOn) return;
        playButton.Content = PlayerIcon(state.Playing ? "pause" : "play", 22);
        SetToggleColor(shuffleButton, state.Shuffle);
        SetToggleColor(repeatButton, state.Repeat > 0);
        UpdateNowPlaying();
        seekSlider.IsEnabled = state.Duration > 0;
        seekSlider.Maximum = Math.Max(1, state.Duration);
        if (!isSeeking) seekSlider.Value = Math.Min(state.Position, seekSlider.Maximum);
        elapsedText.Text = FormatTime(state.Position);
        durationText.Text = FormatTime(state.Duration);
        if (spotifyCover != state.Cover) LoadSpotifyCover(state.Cover);
    }

    private void LoadSpotifyCover(string url)
    {
        spotifyCover = url;
        coverTrack = null;
        ThreadPool.QueueUserWorkItem(delegate
        {
            BitmapSource image = null;
            byte[] data = OnlineArt.ReadLogo(url);
            if (data != null)
            {
                try
                {
                    BitmapImage bitmap = new BitmapImage();
                    bitmap.BeginInit();
                    bitmap.CacheOption = BitmapCacheOption.OnLoad;
                    bitmap.DecodePixelWidth = PixelsFor(260);
                    bitmap.StreamSource = new MemoryStream(data);
                    bitmap.EndInit();
                    image = Detached(bitmap);
                }
                catch (Exception)
                {
                    image = null;
                }
            }
            Dispatcher.BeginInvoke(new Action(delegate { if (spotifyOn && spotifyCover == url) ShowCover(image); }));
        });
    }

    private void ShowSpotifyNowPlaying()
    {
        string title = spotifyState.Title.Length > 0 ? spotifyState.Title : "Spotify";
        Title = title + (spotifyState.Artist.Length > 0 ? " — " + spotifyState.Artist : "") + "  ·  Graxify";
        nowTitle.Text = miniTitle.Text = title;
        nowArtist.Text = miniArtist.Text = spotifyState.Artist;
        nowAlbum.Text = "";
        techText.Text = "Spotify";
        outputText.Text = gainText.Text = "";
        nextTitle.Text = "—";
        nextArtist.Text = "";
        nowBadgeHost.Child = null;
        favoriteButton.Visibility = shareButton.Visibility = Visibility.Collapsed;
    }

    // True when Spotify took the button.
    private bool SpotifyTakes(string button)
    {
        if (!spotifyOn || spotify == null) return false;
        spotify.Send(button, 0);
        return true;
    }

    private void PauseSpotify()
    {
        if (spotify != null) spotify.Send("pause", 0);
    }

    // Graxify plays something itself: the bar is Graxify's again.
    private void LeaveSpotify()
    {
        if (!spotifyOn) return;
        PauseSpotify();
        spotifyOn = false;
        spotifyCover = null;
        spotifyButton.Foreground = MakeBrush(IsSpotifyMode ? "#D4CCF5" : "#DEDDE3");
        SetToggleColor(shuffleButton, shuffle);
        UpdateRepeatButton();
        seekSlider.IsEnabled = true;
        playButton.Content = PlayerIcon(engine.IsPlaying ? "pause" : "play", 22);
        if (currentTrack != null) LoadCover(currentTrack);
        else
        {
            ShowCover(null);
            seekSlider.Value = 0;
            elapsedText.Text = durationText.Text = "0:00";
        }
        UpdateNowPlaying();
    }
}
