"""Tells the user when a new Graxify is out (checked at start and twice a day); the website has the new packages."""

import json
import urllib.request

import gi

gi.require_version("Gtk", "3.0")
from gi.repository import GLib, Gtk  # noqa: E402

from . import USER_AGENT, VERSION  # noqa: E402
from .texts import t, tf  # noqa: E402

LATEST_RELEASE = "https://api.github.com/repos/Feignaine/Graxify/releases/latest"
SITE_DOWNLOAD = "https://graxify.my.id/#download"


def is_newer(candidate, current):
    """"1.10.0" is newer than "1.9.2": compared number by number."""
    def numbers(text):
        out = []
        for part in str(text or "").replace("-", ".").split("."):
            try:
                out.append(int(part))
            except ValueError:
                out.append(0)
        return out
    a, b = numbers(candidate), numbers(current)
    for i in range(max(len(a), len(b))):
        x = a[i] if i < len(a) else 0
        y = b[i] if i < len(b) else 0
        if x != y:
            return x > y
    return False


def latest_version():
    request = urllib.request.Request(LATEST_RELEASE, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=15) as reply:
        release = json.loads(reply.read().decode("utf-8"))
    version = str(release.get("tag_name") or "").lstrip("v")
    return version or None


class Updates:
    def __init__(self, app):
        self.app = app
        self.available = None
        self.checking = False
        self.dialog = None
        self.later = None   # the version "Later" was chosen for (asked again at the next start)

    def start(self, delay=6):
        GLib.timeout_add_seconds(delay, self._first)

    def _first(self):
        self.check(False)
        GLib.timeout_add_seconds(12 * 3600, lambda: self.check(False) or True)
        return False

    def check(self, asked):
        if self.checking:
            return
        self.checking = True

        def done(version):
            self.checking = False
            self._refresh_settings()
            if not version or not is_newer(version, VERSION):
                self.available = None
                if asked:
                    self.app.toast(t("upNone") % VERSION)
                return
            self.available = version
            self._refresh_settings()
            if asked or self.later != version:
                self.show()

        def failed(_error):
            self.checking = False
            self._refresh_settings()
            if asked:
                self.app.toast(t("upFailed"))
        self.app.in_background(latest_version, done, failed)

    def _refresh_settings(self):
        window = getattr(self.app, "settings_window", None)
        if window is not None:
            try:
                window.refresh()
            except Exception:
                pass

    def show(self):
        version = self.available
        if version is None:
            return
        if self.dialog is not None:
            self.dialog.present()
            return
        parent = getattr(self.app, "window", None)
        dialog = Gtk.MessageDialog(transient_for=parent, modal=False, message_type=Gtk.MessageType.INFO,
                                   buttons=Gtk.ButtonsType.NONE, text=tf("upTitle", version))
        dialog.format_secondary_text(tf("upTextSite", VERSION))
        dialog.add_button(t("upLater"), Gtk.ResponseType.CANCEL)
        site = dialog.add_button(t("upSite"), Gtk.ResponseType.OK)
        site.get_style_context().add_class("suggested-action")

        def answered(widget, response):
            if response == Gtk.ResponseType.OK:
                from .dialogs import open_location
                open_location(SITE_DOWNLOAD)
            else:
                self.later = version
            self.dialog = None
            widget.destroy()
        dialog.connect("response", answered)
        self.dialog = dialog
        dialog.show_all()

