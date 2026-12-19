using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;

// ───────────────────────────── Updates ─────────────────────────────
// A new Graxify on GitHub is offered once it is out (checked at start and twice a day). An installed copy updates
// itself: the new Setup.exe is downloaded, checked against the published SHA-256 and started for this folder, and
// Graxify closes so it can be replaced. A portable or hand-built copy opens the website instead.

internal sealed class UpdateInfo
{
    public string Version;
    public string SetupUrl;
    public string SumsUrl;
}

internal static class UpdateTexts
{
    private static readonly Dictionary<string, string> En = new Dictionary<string, string>
    {
        { "upTitle", "Graxify {0} is out" },
        { "upText", "You have {0}. Update now to get the new version: it installs over this one and keeps your library, playlists and settings." },
        { "upTextSite", "You have {0}. Get the new version from the website." },
        { "upNow", "Update now" }, { "upSite", "Open website" }, { "upLater", "Later" },
        { "upDownloading", "Downloading the update… {0}%" }, { "upDownloadFailed", "The update could not be downloaded. Try again, or get it from the website." },
        { "upFailed", "Could not check for updates. Check your internet connection." },
        { "upNone", "Graxify {0} is the newest version." }, { "upCheck", "Check for updates" },
        { "upCheckHint", "Graxify tells you when a new version is out." }, { "upAvailable", "Version {0} is available" },
        { "upCheckButton", "Check" }, { "upShow", "Update" },
    };

    private static readonly Dictionary<string, string> Id = new Dictionary<string, string>
    {
        { "upTitle", "Graxify {0} sudah keluar" },
        { "upText", "Kamu memakai {0}. Update sekarang untuk versi baru: dipasang di atas versi ini, library, playlist dan pengaturanmu tetap ada." },
        { "upTextSite", "Kamu memakai {0}. Unduh versi baru dari situs." },
        { "upNow", "Update sekarang" }, { "upSite", "Buka situs" }, { "upLater", "Nanti" },
        { "upDownloading", "Mengunduh update… {0}%" }, { "upDownloadFailed", "Update gagal diunduh. Coba lagi, atau unduh dari situs." },
        { "upFailed", "Tidak bisa memeriksa update. Periksa koneksi internetmu." },
        { "upNone", "Graxify {0} sudah versi terbaru." }, { "upCheck", "Cek update" },
        { "upCheckHint", "Graxify memberi tahu kalau ada versi baru." }, { "upAvailable", "Versi {0} tersedia" },
        { "upCheckButton", "Cek" }, { "upShow", "Update" },
    };

    public static string Get(string language, string key)
    {
        string value;
        if (language == "id" && Id.TryGetValue(key, out value)) return value;
        return En.TryGetValue(key, out value) ? value : key;
    }
}

internal sealed partial class PlayerWindow
{
    private const string LatestReleaseUrl = "https://api.github.com/repos/Feignaine/Graxify/releases/latest";
    private const string SiteDownloadUrl = "https://graxify.my.id/#download";

    private UpdateInfo updateAvailable;
    private bool updateChecking;
    private bool updateDownloading;
    private Window updateWindow;
    private DispatcherTimer updateTimer;

    private string TU(string key)
    {
        return UpdateTexts.Get(language, key);
    }

    // Installed with Setup.exe (its uninstaller sits next to Graxify.exe): this copy can update itself.
    private static bool CanUpdateItself
    {
        get
        {
            if (AppInfo.Portable) return false;
            string folder = AppDomain.CurrentDomain.BaseDirectory;
            return File.Exists(System.IO.Path.Combine(folder, "Uninstall.exe"));
        }
    }

    private string UpdateLaterFile
    {
        get { return System.IO.Path.Combine(dataDirectory, "update-later.txt"); }
    }

    private void StartUpdateChecks()
    {
        // Tests and builds made by hand can turn it off.
        if (Environment.GetEnvironmentVariable("GRAXIFY_NO_UPDATE_CHECK") == "1") return;
        updateTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(6) };
        updateTimer.Tick += delegate
        {
            updateTimer.Interval = TimeSpan.FromHours(12);
            CheckForUpdate(false);
        };
        updateTimer.Start();
    }

    private void CheckForUpdate(bool asked)
    {
        if (updateChecking) return;
        updateChecking = true;
        if (asked) RefreshSettings();
        ThreadPool.QueueUserWorkItem(delegate
        {
            UpdateInfo found = null;
            try { found = ReadLatestRelease(); }
            catch (Exception) { }
            Dispatcher.BeginInvoke(new Action(delegate
            {
                updateChecking = false;
                if (found == null)
                {
                    if (asked) ShowMessage(TU("upFailed"));
                    RefreshSettings();
                    return;
                }
                if (!IsNewerVersion(found.Version, AppInfo.Version))
                {
                    updateAvailable = null;
                    if (asked) ShowMessage(String.Format(TU("upNone"), AppInfo.Version));
                    RefreshSettings();
                    return;
                }
                updateAvailable = found;
                RefreshSettings();
                string later = "";
                try { if (File.Exists(UpdateLaterFile)) later = File.ReadAllText(UpdateLaterFile).Trim(); }
                catch { }
                if (asked || later != found.Version) ShowUpdateWindow();
            }));
        });
    }

    private static UpdateInfo ReadLatestRelease()
    {
        object release = Web.GetJson(LatestReleaseUrl, 15000);
        UpdateInfo info = new UpdateInfo { Version = Web.Text(release, "tag_name").TrimStart('v') };
        foreach (object asset in Web.Items(Web.Child(release, "assets")))
        {
            string name = Web.Text(asset, "name");
            string link = Web.Text(asset, "browser_download_url");
            if (name.EndsWith("-Setup.exe", StringComparison.OrdinalIgnoreCase)) info.SetupUrl = link;
            if (name.Equals("SHA256SUMS.txt", StringComparison.OrdinalIgnoreCase)) info.SumsUrl = link;
        }
        return info.Version.Length > 0 ? info : null;
    }

    // "1.10.0" is newer than "1.9.2": compared number by number.
    internal static bool IsNewerVersion(string candidate, string current)
    {
        string[] a = (candidate ?? "").Split('.', '-');
        string[] b = (current ?? "").Split('.', '-');
        for (int i = 0; i < Math.Max(a.Length, b.Length); i++)
        {
            int x = 0, y = 0;
            if (i < a.Length) Int32.TryParse(a[i], out x);
            if (i < b.Length) Int32.TryParse(b[i], out y);
            if (x != y) return x > y;
        }
        return false;
    }

    private void ShowUpdateWindow()
    {
        UpdateInfo info = updateAvailable;
        if (info == null) return;
        if (updateWindow != null)
        {
            updateWindow.Activate();
            return;
        }
        bool itself = CanUpdateItself && info.SetupUrl != null;
        Window window = new Window
        {
            Owner = IsVisible ? this : null,
            WindowStartupLocation = IsVisible ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen,
            SizeToContent = SizeToContent.Height,
            Width = 420,
            ResizeMode = ResizeMode.NoResize,
            WindowStyle = WindowStyle.None,
            AllowsTransparency = true,
            Background = Brushes.Transparent,
            ShowInTaskbar = !IsVisible,
            Title = "Graxify",
            // Shown quietly while you are in another app; it is there when you come back.
            ShowActivated = IsActive,
        };
        Border frame = new Border
        {
            Background = MakeBrush("#1A1820"),
            BorderBrush = MakeBrush("#34303F"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(22, 20, 22, 18),
        };
        StackPanel body = new StackPanel();
        frame.Child = body;
        TextBlock title = MakeText(String.Format(TU("upTitle"), info.Version), 17, "#F2F2F4", FontWeights.Bold);
        body.Children.Add(title);
        TextBlock text = MakeText(String.Format(TU(itself ? "upText" : "upTextSite"), AppInfo.Version), 13, "#B9B6C6", null);
        text.TextWrapping = TextWrapping.Wrap;
        text.Margin = new Thickness(0, 8, 0, 0);
        body.Children.Add(text);
        TextBlock status = MakeText("", 12, "#AFA2EC", null);
        status.Margin = new Thickness(0, 10, 0, 0);
        status.Visibility = Visibility.Collapsed;
        body.Children.Add(status);
        WrapPanel buttons = new WrapPanel { HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 16, 0, 0) };
        body.Children.Add(buttons);
        Button later = MakeSettingsAction(TU("upLater"), false);
        Button site = MakeSettingsAction(TU("upSite"), false);
        Button now = MakeButton(TU("upNow"), "#AFA2EC", "#1B1730", new Thickness(14, 6, 14, 6));
        now.FontSize = 12;
        now.FontWeight = FontWeights.SemiBold;
        foreach (Button button in new[] { later, site })
        {
            button.Margin = new Thickness(0, 0, 8, 0);
            buttons.Children.Add(button);
        }
        if (itself) buttons.Children.Add(now);
        later.Click += delegate
        {
            try
            {
                Directory.CreateDirectory(dataDirectory);
                File.WriteAllText(UpdateLaterFile, info.Version);
            }
            catch { }
            window.Close();
        };
        site.Click += delegate
        {
            OpenUrl(SiteDownloadUrl);
            window.Close();
        };
        now.Click += delegate
        {
            if (updateDownloading) return;
            updateDownloading = true;
            now.IsEnabled = site.IsEnabled = later.IsEnabled = false;
            status.Visibility = Visibility.Visible;
            status.Text = String.Format(TU("upDownloading"), 0);
            DownloadUpdate(info, delegate(int percent)
            {
                status.Text = String.Format(TU("upDownloading"), percent);
            }, delegate(string setup)
            {
                updateDownloading = false;
                if (setup == null)
                {
                    status.Text = TU("upDownloadFailed");
                    now.IsEnabled = site.IsEnabled = later.IsEnabled = true;
                    return;
                }
                RunSetupAndQuit(setup);
            });
        };
        frame.MouseLeftButtonDown += delegate { try { window.DragMove(); } catch { } };
        window.Content = frame;
        window.Closed += delegate { updateWindow = null; };
        updateWindow = window;
        window.Show();
    }

    private void DownloadUpdate(UpdateInfo info, Action<int> progress, Action<string> done)
    {
        ThreadPool.QueueUserWorkItem(delegate
        {
            string file = null;
            try
            {
                string folder = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "Graxify-update");
                Directory.CreateDirectory(folder);
                foreach (string old in Directory.GetFiles(folder))
                {
                    try { File.Delete(old); }
                    catch { }
                }
                string target = System.IO.Path.Combine(folder, "Graxify-" + info.Version + "-Setup.exe");
                string hash;
                HttpWebRequest request = Web.Create(info.SetupUrl, 30000);
                using (WebResponse response = request.GetResponse())
                using (Stream input = response.GetResponseStream())
                using (FileStream output = new FileStream(target, FileMode.Create, FileAccess.Write, FileShare.None))
                using (SHA256 sha = SHA256.Create())
                {
                    long total = response.ContentLength;
                    long received = 0;
                    int shown = -1;
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        output.Write(buffer, 0, read);
                        sha.TransformBlock(buffer, 0, read, null, 0);
                        received += read;
                        int percent = total > 0 ? (int)(received * 100 / total) : 0;
                        if (percent != shown)
                        {
                            shown = percent;
                            Dispatcher.BeginInvoke(new Action(delegate { progress(percent); }));
                        }
                    }
                    sha.TransformFinalBlock(new byte[0], 0, 0);
                    hash = String.Concat(sha.Hash.Select(b => b.ToString("x2")));
                }
                // Only the file GitHub published for this version is started.
                string expected = null;
                if (info.SumsUrl != null)
                {
                    string sums = System.Text.Encoding.UTF8.GetString(Web.GetBytes(info.SumsUrl, 15000, 1024 * 1024));
                    foreach (string line in sums.Split('\n'))
                    {
                        string[] parts = line.Trim().Split(new[] { ' ', '\t', '*' }, StringSplitOptions.RemoveEmptyEntries);
                        if (parts.Length >= 2 && parts[1].EndsWith("-Setup.exe", StringComparison.OrdinalIgnoreCase)) expected = parts[0].ToLowerInvariant();
                    }
                }
                if (expected == null || expected != hash) throw new IOException("The download does not match its checksum.");
                file = target;
            }
            catch (Exception)
            {
                file = null;
            }
            Dispatcher.BeginInvoke(new Action(delegate { done(file); }));
        });
    }

    private void RunSetupAndQuit(string setup)
    {
        try
        {
            string folder = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');
            Process.Start(new ProcessStartInfo(setup, "\"/DIR=" + folder + "\"") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            ShowMessage(ex.Message);
            return;
        }
        if (updateWindow != null) updateWindow.Close();
        // Graxify closes (saving everything) so Setup can replace it; Setup starts the new version when it is done.
        reallyQuit = true;
        Close();
    }

    // Settings, "About": the version check by hand.
    private void AddUpdateSettingsRow()
    {
        Button button;
        if (updateAvailable != null)
        {
            button = MakeSettingsAction(TU("upShow"), false);
            button.Click += delegate { ShowUpdateWindow(); };
        }
        else
        {
            button = MakeSettingsAction(TU("upCheckButton"), false);
            button.IsEnabled = !updateChecking;
            button.Click += delegate { CheckForUpdate(true); };
        }
        AddSettingsRow(TU("upCheck"),
            updateAvailable != null ? String.Format(TU("upAvailable"), updateAvailable.Version) : TU("upCheckHint"), button);
    }
}
