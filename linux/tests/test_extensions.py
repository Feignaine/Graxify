"""python3 linux/tests/test_extensions.py (needs neither GTK nor a connection)."""

import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from graxify import extensions  # noqa: E402


def manifest(url="https://api.example.com/find?t={title}&a={artist}&d={duration}", **changes):
    data = {"id": "example.lyrics", "name": "Example", "version": "1.0", "capabilities": ["lyrics"], "hosts": ["api.example.com"],
            "lyrics": {"url": url, "paths": ["data.0.synced", "data.0.plain"]}}
    data.update(changes)
    return json.dumps(data)


class ExtensionsTest(unittest.TestCase):
    def test_fills_in_the_song(self):
        self.assertEqual(extensions.address(extensions.parse(manifest()), "A&B {artist}/x", "C D", "", 200.4),
                         "https://api.example.com/find?t=A%26B%20%7Bartist%7D%2Fx&a=C%20D&d=200")

    def test_reads_the_reply(self):
        m = extensions.parse(manifest())
        self.assertEqual(extensions.texts(m, '{"data":[{"synced":null,"plain":"Hi"}]}'), ["Hi"])
        self.assertEqual(extensions.texts(m, '{"data":[]}'), [])

    def test_refuses(self):
        for raw in (manifest(hosts=["*.example.com"]), manifest("https://192.168.1.1/", hosts=["192.168.1.1"]),
                    manifest("https://router.local/", hosts=["router.local"]), manifest(hosts=[]), manifest("http://api.example.com/"),
                    manifest("https://api.example.com@evil.com/"), manifest("https://api.example.com:8443/"),
                    manifest("https://evil.com/"), manifest("https://api.example.com/{token}"),
                    manifest(capabilities=["lyrics", "download"]), "{}", "[]", "not json"):
            with self.assertRaises(ValueError, msg=raw):
                extensions.parse(raw)

    def test_registry(self):
        with tempfile.TemporaryDirectory() as folder:
            registry = extensions.ExtensionRegistry(folder)
            registry.install(extensions.parse(manifest()))
            registry.enable("example.lyrics", False)
            self.assertEqual([on for _m, on in registry.list()], [False])
            registry.remove("example.lyrics")
            self.assertEqual(registry.list(), [])


if __name__ == "__main__":
    unittest.main()
