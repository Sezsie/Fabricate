#!/usr/bin/env python3
"""
Offline tests for fetch_modpack.py.

A local HTTP server stands in for the Modrinth API and CDN, and every archive is
built in memory, so no network access or real modpack is needed.

Run:  python -m unittest discover -s scripts/modpack -p "test_*.py" -v
"""

from __future__ import annotations

import contextlib
import hashlib
import io
import json
import os
import re
import shutil
import sys
import threading
import unittest
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import mkdtemp

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import fetch_modpack  # noqa: E402


def zip_bytes(entries: dict[str, bytes | str]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in entries.items():
            z.writestr(name, data)
    return buf.getvalue()


def sha512(b: bytes) -> str:
    return hashlib.sha512(b).hexdigest()


class FakeModrinth:
    """Serves the routes fetch_modpack.py uses. Records which paths were requested."""

    def __init__(self):
        self.routes: dict[str, tuple[int, bytes]] = {}
        self.requested: list[str] = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                outer.requested.append(self.path.split("?")[0])
                status, body = outer.routes.get(self.path.split("?")[0], (404, b"not found"))
                self.send_response(status)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):  # keep test output quiet
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


def build_fixture(api: FakeModrinth, *, bad_hash: bool = False):
    """A pack with: one server mod (with recipes, tags, and non-recipe junk), one client-only
    mod (must never be downloaded), one datapack zip, and a KubeJS script."""
    mod_jar = zip_bytes({
        "META-INF/mods.toml": 'modId = "testmod"\nversion = "1"\n',
        "data/testmod/recipes/widget.json": json.dumps({
            "type": "minecraft:crafting_shapeless",
            "ingredients": [{"item": "minecraft:oak_log"}],
            "result": {"item": "testmod:widget", "count": 2},
        }),
        "data/testmod/tags/items/widgets.json": json.dumps({"values": ["testmod:widget"]}),
        "assets/testmod/textures/item/widget.png": b"\x89PNG-not-really",
        "com/example/Secret.class": b"\xca\xfe\xba\xbe",
    })
    client_only = zip_bytes({"data/clientmod/recipes/nope.json": "{}"})
    datapack = zip_bytes({
        "pack.mcmeta": "{}",
        "data/extra/recipes/z.json": json.dumps({
            "type": "minecraft:crafting_shapeless",
            "ingredients": [{"item": "testmod:widget"}],
            "result": {"item": "extra:gizmo"},
        }),
        "../../escape/evil.json": "{}",  # traversal attempt; must be ignored
    })
    kubejs = b"ServerEvents.recipes(e => {});"

    index = {
        "formatVersion": 1,
        "game": "minecraft",
        "name": "Test Pack",
        "versionId": "v1",
        "files": [
            {"path": "mods/testmod.jar", "hashes": {"sha512": "0" * 128 if bad_hash else sha512(mod_jar)},
             "env": {"client": "required", "server": "required"},
             "downloads": [f"{api.base}/files/testmod.jar"], "fileSize": len(mod_jar)},
            {"path": "mods/clientmod.jar", "hashes": {"sha512": sha512(client_only)},
             "env": {"client": "required", "server": "unsupported"},
             "downloads": [f"{api.base}/files/clientmod.jar"], "fileSize": len(client_only)},
        ],
    }
    mrpack = zip_bytes({
        "modrinth.index.json": json.dumps(index),
        "overrides/datapacks/extra.zip": datapack,
        "overrides/kubejs/server_scripts/recipes.js": kubejs,
        "overrides/config/ignored.toml": "x=1",
    })

    api.routes["/v2/project/testpack/version"] = (200, json.dumps([{
        "id": "ver123",
        "version_number": "1.2.3",
        "files": [{"filename": "test-pack-1.2.3.mrpack", "primary": True,
                   "url": f"{api.base}/files/pack.mrpack",
                   "hashes": {"sha512": sha512(mrpack)}}],
    }]).encode())
    api.routes["/files/pack.mrpack"] = (200, mrpack)
    api.routes["/files/testmod.jar"] = (200, mod_jar)
    api.routes["/files/clientmod.jar"] = (200, client_only)
    return mrpack


class FetchModpackTest(unittest.TestCase):

    def setUp(self):
        self.api = FakeModrinth()
        self.out = Path(mkdtemp(prefix="fabricate-test-out-"))
        self._env = os.environ.get("FABRICATE_MODRINTH_API")
        os.environ["FABRICATE_MODRINTH_API"] = f"{self.api.base}/v2"
        # fetch_modpack reads the API base at import; re-read it for this test.
        fetch_modpack.API = f"{self.api.base}/v2"

    def tearDown(self):
        self.api.close()
        shutil.rmtree(self.out, ignore_errors=True)
        if self._env is None:
            os.environ.pop("FABRICATE_MODRINTH_API", None)
        else:
            os.environ["FABRICATE_MODRINTH_API"] = self._env

    def run_fetch(self, *extra: str):
        argv = ["fetch_modpack.py", "https://modrinth.com/modpack/testpack", "--out", str(self.out),
                "--game-version", "", *extra]
        buf = io.StringIO()
        old = sys.argv
        sys.argv = argv
        try:
            with contextlib.redirect_stdout(buf):
                code = fetch_modpack.main()
        finally:
            sys.argv = old
        return code, buf.getvalue()

    def test_keeps_only_recipe_data_and_discards_archive_and_jars(self):
        build_fixture(self.api)
        code, log = self.run_fetch()
        self.assertEqual(0, code, log)

        dataset = self.out / "testpack" / "1.2.3"
        self.assertTrue((dataset / "data/testmod/recipes/widget.json").is_file())
        self.assertTrue((dataset / "data/testmod/tags/items/widgets.json").is_file())
        self.assertTrue((dataset / "data/extra/recipes/z.json").is_file(), "datapack recipes missing")

        kept = sorted(str(p.relative_to(dataset)).replace("\\", "/") for p in dataset.rglob("*") if p.is_file())
        self.assertEqual(
            ["config/ignored.toml", "data/extra/recipes/z.json", "data/testmod/recipes/widget.json",
             "data/testmod/tags/items/widgets.json", "manifest.json"],
            kept, "only recipe/tag data and the manifest may remain")

        # The temp directory (mrpack, jars, datapack zip) must be gone.
        work = re.search(r"Working in (.+?) \(discarded", log).group(1)
        self.assertFalse(Path(work).exists(), "temp directory was not discarded")

    def test_manifest_records_mod_ids_and_counts(self):
        build_fixture(self.api)
        code, _ = self.run_fetch()
        self.assertEqual(0, code)
        manifest = json.loads((self.out / "testpack/1.2.3/manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(["testmod"], manifest["modIds"])
        self.assertEqual(1, manifest["mods"])
        self.assertEqual(1, manifest["datapacks"])
        self.assertEqual(3, manifest["recipeFiles"])
        self.assertEqual(1, manifest["unevaluatedKubeJsScripts"])
        self.assertEqual(1, manifest["configFiles"])

    def test_client_only_mods_are_never_downloaded(self):
        build_fixture(self.api)
        self.run_fetch()
        self.assertNotIn("/files/clientmod.jar", self.api.requested)
        self.assertIn("/files/testmod.jar", self.api.requested)

    def test_hash_mismatch_refuses_and_keeps_temp_dir_for_inspection(self):
        build_fixture(self.api, bad_hash=True)
        with self.assertRaises(RuntimeError):
            with contextlib.redirect_stdout(io.StringIO()) as buf:
                sys.argv = ["fetch_modpack.py", "testpack", "--out", str(self.out), "--game-version", ""]
                fetch_modpack.main()
        log = buf.getvalue()
        work = Path(re.search(r"Temp directory kept for inspection: (.+)", log).group(1).strip())
        self.addCleanup(shutil.rmtree, work, True)
        self.assertTrue(work.exists(), "failed run must keep its temp dir so it can be inspected")
        self.assertFalse((self.out / "testpack").exists(), "no dataset may be written from a bad download")

    def test_path_traversal_entries_are_ignored(self):
        build_fixture(self.api)
        self.run_fetch()
        dataset = self.out / "testpack/1.2.3"
        self.assertFalse(any(p.name == "evil.json" for p in dataset.rglob("*")))
        self.assertFalse((self.out.parent / "escape").exists())

    def test_extracted_dataset_is_readable_by_the_java_loader_layout(self):
        # The Java loader expects data/<ns>/recipes and data/<ns>/tags/items under the root.
        build_fixture(self.api)
        self.run_fetch()
        dataset = self.out / "testpack/1.2.3"
        self.assertTrue(any(dataset.glob("data/*/recipes")))
        self.assertTrue(any(dataset.glob("data/*/tags/items")))


if __name__ == "__main__":
    unittest.main()
