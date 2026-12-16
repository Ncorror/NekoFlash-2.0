#!/usr/bin/env python3
"""Build a project-path version of the bilingual site. No network or Git writes."""
import argparse
import json
import re
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin, urlsplit
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs"
PREFIX = "/NekoFlash-2.0/"
SITE = "https://ncorror.github.io" + PREFIX
ORIGIN = "https://nekoflash.ncorror.chatgpt.site/"
RELEASES = "https://github.com/Ncorror/NekoFlash-2.0/releases"
VERSION = r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?"
STATIC = (".nojekyll", "404.html", "index.html", "site.webmanifest", "sitemap.xml", "robots.txt")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def release_info(data):
    tag = data["tag_name"]
    require(not data["draft"] and not data["prerelease"] and re.fullmatch("v" + VERSION, tag)
            and data["html_url"] == f"{RELEASES}/tag/{tag}", "Expected the latest public NekoFlash release")
    name = f"NekoFlash-{tag[1:]}.apk"
    assets = {x["name"]: x for x in data["assets"] if x["state"] == "uploaded"}
    for asset in (name, name + ".sha256"):
        require(asset in assets and assets[asset]["browser_download_url"] == f"{RELEASES}/download/{tag}/{asset}",
                f"Missing or unexpected asset: {asset}")
    digest = assets[name]["digest"]
    require(re.fullmatch("sha256:[0-9a-f]{64}", digest or ""), "No APK SHA-256 from GitHub")
    return tag[1:], digest.split(":")[1]


class Page(HTMLParser):
    def __init__(self, text):
        super().__init__()
        self.links, self.ids, self.canonicals, self.languages = [], set(), [], {}
        self.og = []
        self.feed(text)
        self.close()

    def handle_starttag(self, tag, attrs):
        d = dict(attrs)
        if "id" in d:
            self.ids.add(d["id"])
        for attr in ("href", "src", "data-image"):
            if d.get(attr):
                self.links.append(d[attr])
        if tag == "link" and d.get("rel") == "canonical":
            self.canonicals.append(d["href"])
        if tag == "link" and d.get("rel") == "alternate" and "hreflang" in d:
            self.languages[d["hreflang"]] = d["href"]
        if d.get("property") == "og:url":
            self.og.append(d["content"])
        if d.get("property") == "og:image":
            self.links.append(d["content"])
        if d.get("name") == "robots":
            require("noindex" not in d["content"].lower(), "Unexpected noindex")


def render(path, text, base_version, release):
    if path == "site.webmanifest":
        obj = json.loads(text)
        obj["scope"] = obj["start_url"] = PREFIX
        for icon in obj["icons"]:
            icon["src"] = PREFIX + icon["src"].lstrip("/")
        return json.dumps(obj, ensure_ascii=False, indent=2) + "\n"
    text = re.sub(r'((?:href|src|data-image)=")/(?!/)', lambda m: m[1]+PREFIX, text)
    text = text.replace(ORIGIN, SITE)
    text = text.replace('["NekoFlash", "' + urlsplit(ORIGIN).hostname + '"]', '["NekoFlash"]')
    if path.endswith("index.html"):
        url = SITE + path.removesuffix("index.html")
        if 'property="og:url"' not in text:
            text = text.replace("</head>", f'<meta property="og:url" content="{url}"></head>', 1)
        # Keep historical phone tests intact, including their original version names.
        if release and path in ("index.html", "ru/index.html", "help/index.html", "ru/help/index.html"):
            version, checksum = release
            text = text.replace(f"{RELEASES}/tag/v{base_version}", f"{RELEASES}/tag/v{version}")
            if path in ("index.html", "ru/index.html"):
                for old, new in ((f"/download/v{base_version}/NekoFlash-{base_version}.apk",
                                  f"/download/v{version}/NekoFlash-{version}.apk"),
                                 (f'"softwareVersion": "{base_version}"', f'"softwareVersion": "{version}"'),
                                 (f"</i>{base_version} <span>", f"</i>{version} <span>")):
                    require(old in text, f"{path}: missing release field {old}")
                    text = text.replace(old, new)
                text, count = re.subn(r'(<code id="apk-checksum">)[0-9a-f]{64}(?=</code>)',
                                      lambda m: m[1] + checksum, text)
                require(count == 1, f"{path}: missing APK digest")
    require("chatgpt.site" not in text.lower(), f"{path}: old host")
    return text


def validate(files, release):
    pages = {p: Page(b.decode()) for p, b in files.items() if p.endswith("index.html")}
    urls = {SITE + p.removesuffix("index.html") for p in pages}
    locs = [x.text for x in ElementTree.fromstring(files["sitemap.xml"]).findall(".//{*}loc")]
    require(len(pages) >= 18 and len(locs) == len(urls) and set(locs) == urls, "Sitemap mismatch")
    require(f"Sitemap: {SITE}sitemap.xml" in files["robots.txt"].decode(), "Wrong sitemap location")
    for p, page in pages.items():
        url = SITE + p.removesuffix("index.html")
        en = SITE + p.removeprefix("ru/").removesuffix("index.html")
        ru = SITE + "ru/" + en.removeprefix(SITE)
        require(page.canonicals == [url] and page.og == [url], f"{p}: canonical or og:url mismatch")
        require(page.languages == {"en": en, "ru": ru, "x-default": en}, f"{p}: hreflang mismatch")
        for block in re.findall(r'<script type="application/ld\+json">(.*?)</script>', files[p].decode(), re.S):
            json.loads(block)
    for p, page in {**pages, "404.html": Page(files["404.html"].decode())}.items():
        for link in page.links:
            target = urlsplit(urljoin(SITE + p, link))
            if target.hostname == urlsplit(SITE).hostname:
                dest = target.path.removeprefix(PREFIX)
                if target.path.endswith("/"):
                    dest += "index.html"
                require(target.scheme == "https" and target.path.startswith(PREFIX) and dest in files,
                        f"{p}: invalid project link {link}")
                if target.fragment and dest in pages:
                    require(target.fragment in pages[dest].ids, f"{p}: missing fragment {link}")
    version, digest = release
    apk = f"{RELEASES}/download/v{version}/NekoFlash-{version}.apk"
    for p in ("index.html", "ru/index.html"):
        require({apk, apk + ".sha256", f"{RELEASES}/tag/v{version}"} <= set(pages[p].links)
                and f'<code id="apk-checksum">{digest}</code>' in files[p].decode(), f"{p}: release mismatch")
    print(f"Checked {len(pages)} pages, {len(files)} files and both downloads for {version}")


def build(release=None):
    files = {}
    home = (DOCS / "index.html").read_text(encoding="utf-8")
    version = re.search(r'"softwareVersion": "(' + VERSION + ')"', home)[1]
    checksum = re.search(r'<code id="apk-checksum">([0-9a-f]{64})</code>', home)[1]
    paths = [DOCS / name for name in STATIC]
    for folder in ("guides", "help", "ru"):
        paths.extend((DOCS / folder).rglob("index.html"))
    paths.extend(p for p in (DOCS / "assets").rglob("*") if p.is_file()
                 and p.suffix.lower() in {".png", ".svg", ".webp", ".css", ".js"}
                 and "readme" not in p.relative_to(DOCS).parts)
    for file in sorted(paths):
        path = file.relative_to(DOCS).as_posix()
        require(file.resolve() == file, f"Unexpected symlink: {path}")
        if path.startswith("assets/"):
            files[path] = file.read_bytes()
        else:
            files[path] = render(path, file.read_text(encoding="utf-8"), version, release).encode()
    validate(files, release or (version, checksum))
    return files


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release", type=Path, help="GitHub releases/latest JSON")
    parser.add_argument("--output", type=Path, help="New directory for the static site")
    args = parser.parse_args()
    release = release_info(json.loads(args.release.read_bytes())) if args.release else None
    files = build(release)
    if args.output:
        args.output.mkdir()
        for path, data in files.items():
            dest = args.output / path
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
