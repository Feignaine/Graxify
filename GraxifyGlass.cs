// Graxify for Windows: the glass look. The window is lit by the colours of the song's cover (or a quiet aurora when
// nothing plays), and the panels are sheets of clear glass floating over it: a light fill, a bright edge that catches
// the light where the mouse is, and round corners.
//
// The light behind the glass is one small picture, made once per cover and stretched over the window, so it costs
// nothing while music plays.

using System;
using System.Collections.Generic;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;

internal static class GlassLight
{
    // Colours of flat panels and buttons, and what they become on glass: light added to whatever is behind.
    public static readonly Dictionary<string, string> OnGlass = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
    {
        { "#211F29", "#16FFFFFF" }, { "#25232F", "#1CFFFFFF" }, { "#2A2835", "#1CFFFFFF" }, { "#26232F", "#16FFFFFF" },
        { "#1C1A24", "#12FFFFFF" }, { "#24212E", "#24FFFFFF" }, { "#25222F", "#14FFFFFF" }, { "#262330", "#16FFFFFF" },
        { "#25222D", "#1CFFFFFF" }, { "#302C39", "#2CFFFFFF" }, { "#2B2837", "#1CFFFFFF" }, { "#272431", "#26AFA2EC" },
        { "#26223A", "#38AFA2EC" }, { "#312B47", "#48AFA2EC" }, { "#3C3947", "#30FFFFFF" },
        // Small grey texts need a little more light over the colours.
        { "#6C6A76", "#9C99A8" }, { "#73717D", "#A3A0AF" }, { "#76737F", "#A3A0AF" }, { "#787582", "#A6A3B1" },
        { "#807D8A", "#A6A3B1" }, { "#827F8B", "#A9A6B4" }, { "#85838E", "#A9A6B4" }, { "#898792", "#AEABB8" },
        { "#8E8C97", "#B1AEBB" }, { "#95939E", "#B4B1BE" }
    };

    public const int Width = 480, Height = 300;
    private const int Field = 24;

    // Soft lights on near-black: where (0 to 1), how far they reach, and their colour.
    private static readonly double[][] Aurora =
    {
        new[] { 0.08, 0.02, 0.46, 84, 68, 172 },
        new[] { 0.92, 0.10, 0.42, 34, 92, 128 },
        new[] { 0.70, 1.02, 0.50, 116, 54, 116 },
        new[] { 0.20, 0.95, 0.36, 46, 58, 138 }
    };

    /// <summary>The light for a cover, or the aurora for null. Runs on any thread.</summary>
    public static BitmapSource Make(BitmapSource cover)
    {
        double[] field = cover == null ? null : Blurred(cover);
        byte[] pixels = new byte[Width * Height * 4];
        Random noise = new Random(7);
        double[] c = new double[3];
        for (int y = 0; y < Height; y++)
            for (int x = 0; x < Width; x++)
            {
                double u = (x + 0.5) / Width, v = (y + 0.5) / Height;
                double weight = field == null ? 1 : 0.35;
                c[0] = 13; c[1] = 12; c[2] = 20;
                foreach (double[] light in Aurora)
                {
                    double dx = (u - light[0]) * 1.25, dy = v - light[1];
                    double strength = Math.Exp(-(dx * dx + dy * dy) / (light[2] * light[2])) * 0.62 * weight;
                    for (int i = 0; i < 3; i++) c[i] += light[3 + i] * strength;
                }
                if (field != null)
                {
                    // The cover fills the window like a picture on a wall far behind the glass.
                    double fx = u * (Field - 1), fy = (0.5 + (v - 0.5) * 0.8) * (Field - 1);
                    int x0 = Math.Min((int)fx, Field - 2), y0 = Math.Min((int)fy, Field - 2);
                    double tx = Smooth(fx - x0), ty = Smooth(fy - y0);
                    for (int i = 0; i < 3; i++)
                    {
                        double top = field[(y0 * Field + x0) * 3 + i] * (1 - tx) + field[(y0 * Field + x0 + 1) * 3 + i] * tx;
                        double bottom = field[((y0 + 1) * Field + x0) * 3 + i] * (1 - tx) + field[((y0 + 1) * Field + x0 + 1) * 3 + i] * tx;
                        c[i] += (top * (1 - ty) + bottom * ty) * 0.62;
                    }
                }
                // Never bright: white text must stay readable, and the eyes must stay comfortable.
                double luma = 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2];
                double limit = 62 - 16 * v;
                double soft = luma <= 0 ? 1 : limit * (1 - Math.Exp(-luma / limit)) / luma;
                double grain = noise.NextDouble() - 0.5;
                int at = (y * Width + x) * 4;
                for (int i = 0; i < 3; i++) pixels[at + 2 - i] = (byte)Math.Max(0, Math.Min(255, c[i] * soft + grain + 0.5));
                pixels[at + 3] = 255;
            }
        BitmapSource result = BitmapSource.Create(Width, Height, 96, 96, PixelFormats.Bgra32, null, pixels, Width * 4);
        result.Freeze();
        return result;
    }

    private static double Smooth(double t)
    {
        return t * t * (3 - 2 * t);
    }

    // The cover as a small field of soft, slightly more vivid colours (0 to 255).
    private static double[] Blurred(BitmapSource cover)
    {
        FormatConvertedBitmap plain = new FormatConvertedBitmap(cover, PixelFormats.Bgr32, null, 0);
        int width = plain.PixelWidth, height = plain.PixelHeight;
        byte[] source = new byte[width * height * 4];
        plain.CopyPixels(source, width * 4, 0);
        double[] field = new double[Field * Field * 3];
        double[] count = new double[Field * Field];
        int step = Math.Max(1, Math.Min(width, height) / 160);
        for (int y = 0; y < height; y += step)
            for (int x = 0; x < width; x += step)
            {
                int cell = y * Field / height * Field + x * Field / width;
                int at = (y * width + x) * 4;
                for (int i = 0; i < 3; i++) field[cell * 3 + i] += source[at + 2 - i];
                count[cell]++;
            }
        for (int cell = 0; cell < Field * Field; cell++)
            for (int i = 0; i < 3; i++) field[cell * 3 + i] /= Math.Max(1, count[cell]);
        for (int pass = 0; pass < 3; pass++) field = Box(Box(field, true), false);
        for (int cell = 0; cell < Field * Field; cell++)
        {
            double grey = 0.299 * field[cell * 3] + 0.587 * field[cell * 3 + 1] + 0.114 * field[cell * 3 + 2];
            for (int i = 0; i < 3; i++) field[cell * 3 + i] = Math.Max(0, grey + (field[cell * 3 + i] - grey) * 1.45);
        }
        return field;
    }

    private static double[] Box(double[] from, bool across)
    {
        double[] to = new double[from.Length];
        for (int y = 0; y < Field; y++)
            for (int x = 0; x < Field; x++)
                for (int i = 0; i < 3; i++)
                {
                    double sum = 0;
                    for (int d = -2; d <= 2; d++)
                    {
                        int sx = across ? Math.Max(0, Math.Min(Field - 1, x + d)) : x;
                        int sy = across ? y : Math.Max(0, Math.Min(Field - 1, y + d));
                        sum += from[(sy * Field + sx) * 3 + i];
                    }
                    to[(y * Field + x) * 3 + i] = sum / 5;
                }
        return to;
    }
}

internal sealed partial class PlayerWindow
{
    private const double GlassGap = 10;
    private Image glassLight, glassLightNext;
    private BitmapSource glassCover;
    private int glassRequest;
    private Grid glassBody;
    private readonly List<KeyValuePair<Border, RadialGradientBrush>> glassEdges = new List<KeyValuePair<Border, RadialGradientBrush>>();

    private static Brush GlassFill(byte top, byte bottom)
    {
        LinearGradientBrush fill = new LinearGradientBrush { StartPoint = new Point(0, 0), EndPoint = new Point(0, 1) };
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(top, 255, 255, 255), 0));
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(bottom, 255, 255, 255), 0.35));
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(bottom, 255, 255, 255), 1));
        fill.Freeze();
        return fill;
    }

    private static Brush GlassEdge()
    {
        LinearGradientBrush edge = new LinearGradientBrush { StartPoint = new Point(0, 0), EndPoint = new Point(1, 1) };
        edge.GradientStops.Add(new GradientStop(Color.FromArgb(0x70, 255, 255, 255), 0));
        edge.GradientStops.Add(new GradientStop(Color.FromArgb(0x1C, 255, 255, 255), 0.3));
        edge.GradientStops.Add(new GradientStop(Color.FromArgb(0x12, 255, 255, 255), 0.7));
        edge.GradientStops.Add(new GradientStop(Color.FromArgb(0x48, 255, 255, 255), 1));
        edge.Freeze();
        return edge;
    }

    /// <summary>Turns a panel into a sheet of glass. Its child stays where it was.</summary>
    private void MakeGlass(Border panel, double radius)
    {
        panel.Background = GlassFill(0x1C, 0x0D);
        panel.BorderBrush = GlassEdge();
        panel.BorderThickness = new Thickness(1);
        panel.CornerRadius = new CornerRadius(radius);

        // A second edge, lit only near the mouse.
        RadialGradientBrush glow = new RadialGradientBrush { MappingMode = BrushMappingMode.Absolute, RadiusX = 190, RadiusY = 190 };
        glow.GradientStops.Add(new GradientStop(Color.FromArgb(0xB8, 0xE6, 0xDF, 0xFF), 0));
        glow.GradientStops.Add(new GradientStop(Color.FromArgb(0x00, 0xE6, 0xDF, 0xFF), 1));
        Border edge = new Border
        {
            BorderBrush = glow,
            BorderThickness = new Thickness(1.2),
            CornerRadius = new CornerRadius(radius),
            IsHitTestVisible = false,
            Opacity = 0
        };
        UIElement child = panel.Child;
        Thickness inner = panel.Padding;
        panel.Child = null;
        panel.Padding = new Thickness(0);
        Grid both = new Grid();
        both.Children.Add(new Border { Child = child, Padding = inner });
        edge.Margin = new Thickness(-1);
        both.Children.Add(edge);
        panel.Child = both;
        glassEdges.Add(new KeyValuePair<Border, RadialGradientBrush>(edge, glow));
    }

    // The player's icons, drawn instead of typed: Windows shows the characters for them as boxed emoji.
    // Per icon: the thickness of its lines, whether it is filled, and its shape on a 24 by 24 grid.
    private static FrameworkElement PlayerIcon(string name, double size)
    {
        Canvas canvas = new Canvas { Width = 24, Height = 24 };
        switch (name)
        {
            case "play": AddShape(canvas, 2.2, true, "M8.6,5.8 L8.6,18.2 L18.4,12 Z"); break;
            case "pause": AddShape(canvas, 3.8, false, "M8.4,6.6 V17.4 M15.6,6.6 V17.4"); break;
            case "previous":
                AddShape(canvas, 2, true, "M18,6.6 L18,17.4 L9.4,12 Z");
                AddShape(canvas, 2.4, false, "M5.6,6.6 V17.4");
                break;
            case "next":
                AddShape(canvas, 2, true, "M6,6.6 L6,17.4 L14.6,12 Z");
                AddShape(canvas, 2.4, false, "M18.4,6.6 V17.4");
                break;
            case "volume":
            case "muted":
                AddShape(canvas, 1.8, true, "M4,9.6 H7.4 L11.6,6 V18 L7.4,14.4 H4 Z");
                AddShape(canvas, 1.8, false, name == "muted" ? "M15.4,9.6 L20.2,14.4 M20.2,9.6 L15.4,14.4" : "M15,9.2 A4,4 0 0 1 15,14.8 M17.6,6.6 A7.6,7.6 0 0 1 17.6,17.4");
                break;
            case "shuffle":
                AddShape(canvas, 1.9, false, "M3,7 H6.2 C11.2,7 11.8,17 16.8,17 H20.4 M3,17 H6.2 C8.2,17 9.4,15.6 10.3,13.9 M12.7,10.1 C13.6,8.4 14.8,7 16.8,7 H20.4 M17.8,4.3 L20.6,7 L17.8,9.7 M17.8,14.3 L20.6,17 L17.8,19.7");
                break;
            default:
                AddShape(canvas, 1.9, false, "M4.8,11 V9.5 A3,3 0 0 1 7.8,6.5 H19 M16.4,3.7 L19.2,6.5 L16.4,9.3 M19.2,13 V14.5 A3,3 0 0 1 16.2,17.5 H5 M7.6,14.7 L4.8,17.5 L7.6,20.3");
                if (name == "repeatOne") AddShape(canvas, 1.6, false, "M11,10.6 L12.4,9.8 V14.2");
                break;
        }
        return new Viewbox { Width = size, Height = size, Child = canvas };
    }

    // The colour follows the button's, so the toggles light up as before.
    private static void AddShape(Canvas canvas, double line, bool filled, string shape)
    {
        System.Windows.Shapes.Path path = new System.Windows.Shapes.Path
        {
            Data = Geometry.Parse(shape),
            StrokeThickness = line,
            StrokeLineJoin = PenLineJoin.Round,
            StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round
        };
        Binding color = new Binding("Foreground") { RelativeSource = new RelativeSource(RelativeSourceMode.FindAncestor, typeof(Button), 1) };
        path.SetBinding(System.Windows.Shapes.Shape.StrokeProperty, color);
        if (filled) path.SetBinding(System.Windows.Shapes.Shape.FillProperty, color);
        canvas.Children.Add(path);
    }

    /// <summary>A text field with round ends and an edge that lights up while typing.</summary>
    private static void RoundField(TextBox field, double radius)
    {
        FrameworkElementFactory border = new FrameworkElementFactory(typeof(Border));
        border.Name = "Edge";
        border.SetValue(Border.BackgroundProperty, new TemplateBindingExtension(Control.BackgroundProperty));
        border.SetValue(Border.BorderBrushProperty, GlassEdge());
        border.SetValue(Border.BorderThicknessProperty, new Thickness(1));
        border.SetValue(Border.CornerRadiusProperty, new CornerRadius(radius));
        FrameworkElementFactory content = new FrameworkElementFactory(typeof(ScrollViewer));
        content.Name = "PART_ContentHost";
        content.SetValue(FrameworkElement.MarginProperty, new TemplateBindingExtension(Control.PaddingProperty));
        content.SetValue(UIElement.FocusableProperty, false);
        border.AppendChild(content);
        ControlTemplate template = new ControlTemplate(typeof(TextBox)) { VisualTree = border };
        Trigger typing = new Trigger { Property = UIElement.IsKeyboardFocusWithinProperty, Value = true };
        typing.Setters.Add(new Setter(Border.BorderBrushProperty, AccentBrush, "Edge"));
        template.Triggers.Add(typing);
        field.Template = template;
    }

    // Glass over other glass (settings, dialogs): dark enough to read on while what is behind it is blurred.
    private static void MakeGlassCard(Border card)
    {
        LinearGradientBrush fill = new LinearGradientBrush { StartPoint = new Point(0, 0), EndPoint = new Point(0, 1) };
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(0xE0, 0x35, 0x31, 0x44), 0));
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(0xE6, 0x21, 0x1E, 0x2B), 0.3));
        fill.GradientStops.Add(new GradientStop(Color.FromArgb(0xEA, 0x1B, 0x19, 0x24), 1));
        fill.Freeze();
        card.Background = fill;
        card.BorderBrush = GlassEdge();
        card.CornerRadius = new CornerRadius(20);
    }

    // The light goes behind the title bar and everything else.
    private void BuildGlassLight(Grid frame, UIElement body)
    {
        glassBody = body as Grid;
        glassLight = NewLight();
        glassLightNext = NewLight();
        glassLightNext.Opacity = 0;
        frame.Children.Insert(0, glassLight);
        frame.Children.Insert(1, glassLightNext);
        glassLight.Source = GlassLight.Make(null);
        MouseMove += delegate(object sender, MouseEventArgs args) { LightEdges(args); };
        MouseLeave += delegate { foreach (KeyValuePair<Border, RadialGradientBrush> pair in glassEdges) FadeEdge(pair.Key, 0); };
    }

    private static Image NewLight()
    {
        Image image = new Image { Stretch = Stretch.Fill, IsHitTestVisible = false };
        RenderOptions.SetBitmapScalingMode(image, BitmapScalingMode.HighQuality);
        Grid.SetRowSpan(image, 2);
        return image;
    }

    private void LightEdges(MouseEventArgs args)
    {
        foreach (KeyValuePair<Border, RadialGradientBrush> pair in glassEdges)
        {
            Border edge = pair.Key;
            if (!edge.IsVisible) continue;
            Point at = args.GetPosition(edge);
            bool near = at.X > -60 && at.Y > -60 && at.X < edge.ActualWidth + 60 && at.Y < edge.ActualHeight + 60;
            if (near)
            {
                pair.Value.Center = at;
                pair.Value.GradientOrigin = at;
            }
            FadeEdge(edge, near ? 1 : 0);
        }
    }

    private static void FadeEdge(Border edge, double opacity)
    {
        if (edge.Tag is double && (double)edge.Tag == opacity) return;
        edge.Tag = opacity;
        edge.BeginAnimation(OpacityProperty, new DoubleAnimation(opacity, TimeSpan.FromMilliseconds(260)));
    }

    /// <summary>Lights the window with this cover (null: the aurora). Called whenever the song's cover changes.</summary>
    private void ShowGlassLight(BitmapSource cover)
    {
        glassCover = cover;
        if (glassLight == null) return;
        int request = ++glassRequest;
        BitmapSource source = immersiveLook ? cover : null;
        if (source != null && !source.IsFrozen)
        {
            if (!source.CanFreeze) source = null;
            else source.Freeze();
        }
        glassLight.Visibility = glassLightNext.Visibility = amoledBlack ? Visibility.Collapsed : Visibility.Visible;
        if (amoledBlack) return;
        ThreadPool.QueueUserWorkItem(delegate
        {
            BitmapSource light;
            try { light = GlassLight.Make(source); }
            catch (Exception) { return; }
            Dispatcher.BeginInvoke(new Action(delegate
            {
                if (request == glassRequest) FadeToLight(light);
            }));
        });
    }

    private void FadeToLight(BitmapSource light)
    {
        if (!IsVisible)
        {
            glassLightNext.BeginAnimation(OpacityProperty, null);
            glassLightNext.Opacity = 0;
            glassLight.Source = light;
            return;
        }
        // A song skipped halfway through the fade: carry on from the newer light.
        if (glassLightNext.Source != null && glassLightNext.Opacity > 0.5) glassLight.Source = glassLightNext.Source;
        glassLightNext.Source = light;
        DoubleAnimation fade = new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(900)) { EasingFunction = new SineEase { EasingMode = EasingMode.EaseInOut } };
        fade.Completed += delegate
        {
            if (glassLightNext.Source != light) return;
            glassLight.Source = light;
            glassLightNext.BeginAnimation(OpacityProperty, null);
            glassLightNext.Opacity = 0;
            glassLightNext.Source = null;
        };
        glassLightNext.BeginAnimation(OpacityProperty, fade);
    }

    // While a card is open over the window, everything behind it is out of focus, as seen through thick glass.
    private void BlurBehind(params Grid[] layers)
    {
        foreach (Grid layer in layers)
        {
            layer.Background = MakeBrush("#66000000");
            layer.Margin = new Thickness(0, -TitleBarHeight, 0, 0);
            layer.IsVisibleChanged += delegate
            {
                bool open = false;
                foreach (Grid one in layers) if (one.Visibility == Visibility.Visible) open = true;
                // Without a graphics card the blur would be drawn by the processor.
                bool blur = open && (RenderCapability.Tier >> 16) >= 2;
                foreach (UIElement element in glassBody.Children)
                {
                    if (Array.IndexOf(layers, element) >= 0) continue;
                    element.Effect = blur ? new BlurEffect { Radius = 22, RenderingBias = RenderingBias.Performance } : null;
                }
            };
        }
    }
}
