// Graxify for Windows: the library card of the sidebar. Favorites, downloads and playlists are rows with a cover,
// a name and what they are, so a list is found by its picture.

using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

internal sealed partial class PlayerWindow
{
    private readonly Dictionary<string, List<Image>> sideWaiting = new Dictionary<string, List<Image>>(StringComparer.CurrentCultureIgnoreCase);
    private TextBlock favoritesCount, offlineCount;

    // A row of the library: picture, name, and a quieter line below it.
    private static FrameworkElement LibraryRow(FrameworkElement art, string name, TextBlock detail)
    {
        DockPanel row = new DockPanel();
        art.Margin = new Thickness(0, 0, 11, 0);
        DockPanel.SetDock(art, Dock.Left);
        row.Children.Add(art);
        StackPanel lines = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        lines.Children.Add(new TextBlock { Text = name, FontSize = 13, FontWeight = FontWeights.SemiBold, TextTrimming = TextTrimming.CharacterEllipsis });
        detail.Margin = new Thickness(0, 2, 0, 0);
        detail.TextTrimming = TextTrimming.CharacterEllipsis;
        lines.Children.Add(detail);
        row.Children.Add(lines);
        return row;
    }

    private static Border ArtBox(double size, double radius)
    {
        return new Border
        {
            Width = size,
            Height = size,
            Background = MakeBrush("#25232F"),
            Clip = new RectangleGeometry(new Rect(0, 0, size, size), radius, radius)
        };
    }

    private static FrameworkElement GlyphArt(string glyph, Color from, Color to)
    {
        Border box = ArtBox(42, 8);
        box.Background = new LinearGradientBrush(from, to, 45);
        box.Child = new TextBlock
        {
            Text = glyph, FontFamily = new FontFamily("Segoe MDL2 Assets"), FontSize = 16, Foreground = Brushes.White,
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center
        };
        return box;
    }

    // The cover of the first song, or four covers together when the playlist has that many different ones.
    private Border PlaylistArt(PlaylistData playlist, double size, double radius)
    {
        Border box = ArtBox(size, radius);
        List<Track> covers = new List<Track>();
        HashSet<string> seen = new HashSet<string>(StringComparer.CurrentCultureIgnoreCase);
        foreach (string path in playlist.Paths.Take(60))
        {
            Track track;
            if (trackByPath.TryGetValue(path, out track) && seen.Add(CoverKey(track))) covers.Add(track);
            if (covers.Count == 4) break;
        }
        Grid layers = new Grid();
        layers.Children.Add(new TextBlock
        {
            Text = IsCollab(playlist) ? "\uE716" : "\uE8D6", FontFamily = new FontFamily("Segoe MDL2 Assets"), FontSize = size * 0.38, Foreground = AccentBrush,
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center
        });
        if (covers.Count > 0)
        {
            int side = covers.Count == 4 ? 2 : 1;
            System.Windows.Controls.Primitives.UniformGrid pictures = new System.Windows.Controls.Primitives.UniformGrid { Rows = side, Columns = side };
            foreach (Track track in covers.Take(side * side))
            {
                Image image = new Image { Stretch = Stretch.UniformToFill, Width = size / side, Height = size / side };
                RenderOptions.SetBitmapScalingMode(image, BitmapScalingMode.HighQuality);
                pictures.Children.Add(image);
                WantSideCover(CoverKey(track), track, image);
            }
            layers.Children.Add(pictures);
        }
        box.Child = layers;
        return box;
    }

    // Kept apart from Home's pictures, which are forgotten whenever Home is drawn again.
    private void WantSideCover(string key, Track track, Image image)
    {
        ImageSource cached;
        if (thumbCache.TryGetValue(key, out cached))
        {
            image.Source = cached;
            return;
        }
        List<Image> waiting;
        if (!sideWaiting.TryGetValue(key, out waiting)) sideWaiting[key] = waiting = new List<Image>();
        waiting.Add(image);
        RequestThumb(key, track);
    }

    private void SideThumbLoaded(string key, ImageSource image)
    {
        List<Image> waiting;
        if (!sideWaiting.TryGetValue(key, out waiting)) return;
        foreach (Image target in waiting) target.Source = image;
        sideWaiting.Remove(key);
    }

    private void ShowLibraryRows()
    {
        favoritesCount = MakeText("", 11, "#A3A0AF", null);
        favoritesButton.Content = LibraryRow(GlyphArt("\uEB52", Color.FromRgb(0x4B, 0x3F, 0xA0), Color.FromRgb(0xA9, 0x9C, 0xEE)), TH("favorites"), favoritesCount);
        offlineCount = MakeText("", 11, "#A3A0AF", null);
        offlineButton.Content = LibraryRow(GlyphArt("\uE896", Color.FromRgb(0x1F, 0x5F, 0x5B), Color.FromRgb(0x5C, 0xA0, 0x96)), TO("offPage"), offlineCount);
        System.Windows.Automation.AutomationProperties.SetName(favoritesButton, TH("favorites"));
        System.Windows.Automation.AutomationProperties.SetName(offlineButton, TO("offPage"));
        CountLibraryRows();
    }

    private void CountLibraryRows()
    {
        if (favoritesCount == null) return;
        favoritesCount.Text = "Playlist · " + String.Format(TH("songs"), allTracks.Count(t => favorites.Contains(t.Path)) + FavoriteYouTubeTracks().Count());
        offlineCount.Text = "Playlist · " + String.Format(TH("songs"), OfflineTracks().Count());
        // The big button is for starting out; later the folders are in the + menu and in Settings.
        folderButton.Visibility = libraryFolders.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
    }
}
