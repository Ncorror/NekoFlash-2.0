#!/usr/bin/env python3
"""Exercise Pages release substitution offline, without publishing any files."""
from pathlib import Path
import sys
import re
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import build_pages as pages


def fixture():
    tag = "v9.8.7-beta1"
    files = ("NekoFlash-9.8.7-beta1.apk", "NekoFlash-9.8.7-beta1.apk.sha256")
    return dict(tag_name=tag, prerelease=False, draft=False, html_url=f"{pages.RELEASES}/tag/{tag}",
                assets=[dict(name=f, state="uploaded", digest="sha256:" + "a" * 64,
                             browser_download_url=f"{pages.RELEASES}/download/{tag}/{f}") for f in files])


class TestPages(unittest.TestCase):
    def test_public_files(self):
        site = pages.build()
        self.assertIn(".nojekyll", site)
        for path in site:
            self.assertFalse(path.endswith((".md", ".bbcode")) or path.startswith(("google", "assets/readme/")))
        for f in ("README.md", "README_ru.md", "docs/4PDA_POST_RU.bbcode"):
            text = (pages.ROOT / f).read_text(encoding="utf-8")
            self.assertIn(pages.SITE, text)
            self.assertNotIn("chatgpt.site", text)

    def test_gallery(self):
        site = pages.build()
        images = {f"assets/beta1/en-dark-{name}.png" for name in
                  ("home", "flash", "mass", "tools", "terminal", "sideload", "wifi", "unlock")}
        for lang in ("", "ru/"):
            html = site[lang + "index.html"].decode()
            tabs = re.findall(r'data-image="([^"]+)"', html)
            self.assertEqual(len(tabs), len(images))
            self.assertEqual(set(tabs), {pages.PREFIX + path for path in images})
            self.assertIn('01 — 08', html)
            self.assertIn('1046', site[lang + "help/index.html"].decode())
        for name, data in site.items():
            if name.endswith('index.html'):
                self.assertIn(b'nekoflash-beta1-en-dark.webp', data)
                self.assertNotIn(b'Russian interface', data)
                if '/guides/' in '/' + name and not name.endswith('guides/index.html'):
                    self.assertIn(b'class="guide-screen"', data)
        self.assertEqual({path for path in site if path.startswith("assets/beta1/")}, images)
        for path in images:
            self.assertTrue(site[path].startswith(b"\x89PNG\r\n\x1a\n"))
            self.assertEqual(int.from_bytes(site[path][16:20], "big"), 320)
            self.assertEqual(int.from_bytes(site[path][20:24], "big"), 640)

    def test_signed_downloads_in_both_languages(self):
        release = pages.release_info(fixture())
        site = pages.build(release)
        for lang in ("", "ru/"):
            page = site[lang + "index.html"].decode()
            self.assertIn('"softwareVersion": "9.8.7-beta1"', page)
            self.assertIn('NekoFlash-9.8.7-beta1.apk.sha256', page)
            self.assertIn("a" * 64, page)
            self.assertIn("/releases/tag/v9.8.7-beta1", site[lang + "help/index.html"].decode())
            self.assertNotIn("/releases/download/v6.0.0-alpha15/", page)
        self.assertIn("Alpha15", site["ru/help/index.html"].decode())

    def test_incomplete_or_unpublished_release(self):
        for changes in ({"draft": True}, {"prerelease": True}, {"assets": []},
                        {"tag_name": "debug"}, {"html_url": "https://example.org/"}):
            with self.assertRaises(ValueError):
                pages.release_info({**fixture(), **changes})
        for changes in ({"state": "new"}, {"digest": None}, {"browser_download_url": "https://example.org/"}):
            data = fixture()
            data["assets"][0].update(changes)
            with self.assertRaises(ValueError):
                pages.release_info(data)

    def test_broken_metadata(self):
        site = pages.build(pages.release_info(fixture()))
        for path in ("sitemap.xml", "index.html", "ru/help/index.html"):
            broken = site[path].replace(pages.SITE.encode(), b"https://example.org/", 1)
            with self.assertRaises(ValueError):
                pages.validate({**site, path: broken}, ("9.8.7-beta1", "a" * 64))


if __name__ == "__main__":
    unittest.main()
