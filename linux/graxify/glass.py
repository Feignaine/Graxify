"""The glass look: the window is lit by the colours of the song's cover (or a quiet aurora when nothing plays), and
the panels are sheets of clear glass floating over it (see style.css).

The light is one small picture made once per cover and stretched over the window, so it costs nothing while music plays."""

import math
import random
import threading

import cairo
import gi

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gdk, GdkPixbuf, GLib, Gtk  # noqa: E402

FIELD = 24
WIDTH, HEIGHT = 136, 85
BASE = (13.0, 12.0, 20.0)
# Soft lights on near-black: where (0 to 1), how far they reach, and their colour.
AURORA = (
    (0.08, 0.02, 0.46, (84, 68, 172)),
    (0.92, 0.10, 0.42, (34, 92, 128)),
    (0.70, 1.02, 0.50, (116, 54, 116)),
    (0.20, 0.95, 0.36, (46, 58, 138)),
)
STEPS = 14


def cover_field(pixbuf):
    """The cover as FIELD × FIELD soft, slightly more vivid colours."""
    small = pixbuf.scale_simple(FIELD, FIELD, GdkPixbuf.InterpType.BILINEAR)
    data, stride, channels = small.get_pixels(), small.get_rowstride(), small.get_n_channels()
    field = [[tuple(float(data[y * stride + x * channels + i]) for i in range(3)) for x in range(FIELD)] for y in range(FIELD)]
    last = FIELD - 1
    for _ in range(3):
        field = [[tuple(sum(row[min(last, max(0, x + d))][i] for d in (-2, -1, 0, 1, 2)) / 5 for i in range(3)) for x in range(FIELD)] for row in field]
        field = [[tuple(sum(field[min(last, max(0, y + d))][x][i] for d in (-2, -1, 0, 1, 2)) / 5 for i in range(3)) for x in range(FIELD)] for y in range(FIELD)]

    def vivid(color):
        grey = 0.299 * color[0] + 0.587 * color[1] + 0.114 * color[2]
        return tuple(max(0.0, grey + (c - grey) * 1.45) for c in color)
    return [[vivid(color) for color in row] for row in field]


def make_light(field):
    """The pixels of the light (cairo RGB24) for a cover's field, or the aurora for None. Runs on any thread."""
    noise = random.Random(7)
    stride = cairo.ImageSurface.format_stride_for_width(cairo.FORMAT_RGB24, WIDTH)
    data = bytearray(stride * HEIGHT)
    weight = 0.62 if field is None else 0.22
    # The lights are round, so each one is the product of a row and a column.
    across = [[math.exp(-((((x + 0.5) / WIDTH - light[0]) * 1.25 / light[2]) ** 2)) for x in range(WIDTH)] for light in AURORA]
    for y in range(HEIGHT):
        v = (y + 0.5) / HEIGHT
        down = [math.exp(-(((v - light[1]) / light[2]) ** 2)) * weight for light in AURORA]
        limit = 62 - 16 * v
        if field is not None:
            fy = (0.5 + (v - 0.5) * 0.8) * (FIELD - 1)
            y0 = min(int(fy), FIELD - 2)
            ty = fy - y0
            ty = ty * ty * (3 - 2 * ty)
            row = [tuple(a[i] * (1 - ty) + b[i] * ty for i in range(3)) for a, b in zip(field[y0], field[y0 + 1])]
        for x in range(WIDTH):
            r, g, b = BASE
            for index, light in enumerate(AURORA):
                s = across[index][x] * down[index]
                r += light[3][0] * s
                g += light[3][1] * s
                b += light[3][2] * s
            if field is not None:
                fx = (x + 0.5) / WIDTH * (FIELD - 1)
                x0 = min(int(fx), FIELD - 2)
                tx = fx - x0
                tx = tx * tx * (3 - 2 * tx)
                one, two = row[x0], row[x0 + 1]
                r += (one[0] * (1 - tx) + two[0] * tx) * 0.62
                g += (one[1] * (1 - tx) + two[1] * tx) * 0.62
                b += (one[2] * (1 - tx) + two[2] * tx) * 0.62
            # Never bright: the text must stay readable, and the eyes comfortable.
            luma = 0.299 * r + 0.587 * g + 0.114 * b
            soft = limit * (1 - math.exp(-luma / limit)) / luma
            grain = noise.random()  # hides the steps in dark gradients
            at = y * stride + x * 4
            data[at] = min(255, int(b * soft + grain))
            data[at + 1] = min(255, int(g * soft + grain))
            data[at + 2] = min(255, int(r * soft + grain))
    return data, stride


class Light:
    """The light of the whole program; every window that shows it registers with attach()."""

    def __init__(self):
        self.surface = None
        self.old = None
        self.step = STEPS
        self.timer = 0
        self.request = 0
        self.windows = []
        self.show(None)

    def show(self, pixbuf):
        """Lights the windows with this cover (None: the aurora). The picture is made in the background."""
        self.request += 1
        request = self.request
        field = cover_field(pixbuf) if pixbuf is not None else None

        def work():
            data, stride = make_light(field)
            GLib.idle_add(self._made, request, data, stride)
        threading.Thread(target=work, name="light", daemon=True).start()

    def _made(self, request, data, stride):
        if request != self.request:
            return False
        self.old, self.surface = self.surface, cairo.ImageSurface.create_for_data(data, cairo.FORMAT_RGB24, WIDTH, HEIGHT, stride)
        self.step = 0 if self.old is not None else STEPS
        self._redraw()
        if self.step < STEPS and not self.timer:
            self.timer = GLib.timeout_add(45, self._fade)
        return False

    def _fade(self):
        self.step += 1
        self._redraw()
        if self.step >= STEPS:
            self.old = None
            self.timer = 0
            return False
        return True

    def _redraw(self):
        for window in self.windows:
            window.queue_draw()

    def attach(self, window):
        window.get_style_context().add_class("gx-glass")
        self.windows.append(window)
        window.connect("draw", self._draw)
        window.connect("destroy", lambda w: self.windows.remove(w) if w in self.windows else None)

    def _draw(self, window, context):
        if window.get_style_context().has_class("gx-amoled"):
            return False
        # The light covers the title bar and the page, not the shadow around the window.
        x, y, width, height = 0, 0, window.get_allocated_width(), window.get_allocated_height()
        page, bar = window.get_child(), window.get_titlebar()
        for widget in (bar, page):
            if widget is not None and widget.get_visible():
                x, y = widget.translate_coordinates(window, 0, 0) or (0, 0)
                break
        if page is not None:
            width = page.get_allocated_width()
            bottom = page.translate_coordinates(window, 0, page.get_allocated_height()) or (0, height)
            height = bottom[1] - y
            border = window.get_border_width()
            width, height = width + 2 * border, height + border
        # Without a compositor the window has a plain frame instead of a shadow, and the light fills that too.
        solid = window.get_style_context().has_class("solid-csd")
        if solid:
            x, y, width, height = 0, 0, window.get_allocated_width(), window.get_allocated_height()
        context.save()
        state = window.get_window().get_state() if window.get_window() else 0
        filled = state & (Gdk.WindowState.MAXIMIZED | Gdk.WindowState.FULLSCREEN | Gdk.WindowState.TILED)
        if bar is not None and not filled and not solid:
            radius = 9
            context.new_sub_path()
            context.arc(x + width - radius, y + radius, radius, -math.pi / 2, 0)
            context.line_to(x + width, y + height)
            context.line_to(x, y + height)
            context.arc(x + radius, y + radius, radius, math.pi, 1.5 * math.pi)
            context.close_path()
        else:
            context.rectangle(x, y, width, height)
        context.clip()
        context.set_source_rgb(*(c / 255 for c in BASE))
        context.paint()
        context.translate(x, y)
        context.scale(width / WIDTH, height / HEIGHT)
        share = self.step / STEPS
        for surface, alpha in ((self.old, 1.0), (self.surface, share * share * (3 - 2 * share))):
            if surface is None:
                continue
            context.set_source_surface(surface, 0, 0)
            context.get_source().set_filter(cairo.FILTER_BILINEAR)
            context.get_source().set_extend(cairo.EXTEND_PAD)
            context.paint_with_alpha(alpha)
        context.restore()
        return False
