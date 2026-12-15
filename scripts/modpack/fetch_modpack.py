#!/usr/bin/env python3
"""
Fetch a Modrinth modpack, keep only the crafting-recipe data, and discard the rest.

Usage:
    python scripts/modpack/fetch_modpack.py https://modrinth.com/modpack/<slug>
    python scripts/modpack/fetch_modpack.py https://modrinth.com/modpack/<slug>/version/<id-or-number>
    python scripts/modpack/fetch_modpack.py <slug> --test        # then run the Gradle suite on it

What it does:
  1. Resolves the link to one modpack version via the public Modrinth API.
  2. Downloads the .mrpack into a new, empty temp directory and checks its hash.
  3. For every server-side mod jar and every datapack zip in the pack, extracts only
     data/<namespace>/recipes/**.json, data/<namespace>/tags/items/**.json and the mod ids
     (mods.toml / fabric.mod.json). Each jar is deleted as soon as its files are pulled.
  4. Writes the extracted data plus manifest.json to build/modpack-data/<slug>/<version>/.
  5. Deletes the temp directory (the .mrpack included) ONLY after step 4 succeeded.
     If anything fails, the temp directory is kept and its path is printed so you can
     inspect it or re-run.

Nothing is installed, nothing is executed from the pack, and only Python's standard
library is used. Archive entries are read with zipfile and written only under the
output directory, with path traversal rejected.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

# FABRICATE_MODRINTH_API lets the offline tests point at a local fake server.
API = os.environ.get("FABRICATE_MODRINTH_API", "https://api.modrinth.com/v2").rstrip("/")
# Generic client name on purpose: no personal details are sent to the service.
USER_AGENT = "fabricate-test-suite/1.0 (modpack recipe fetcher)"

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OUT = REPO_ROOT / "build" / "modpack-data"

LINK_RE = re.compile(
    r"modrinth\.com/(?:modpack|project)/(?P<slug>[A-Za-z0-9_.-]+)"
    r"(?:/version/(?P<version>[A-Za-z0-9_.+-]+))?",
    re.IGNORECASE,
)


def log(msg: str) -> None:
    print(msg, flush=True)


def http_json(url: str):
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


def download(url: str, dest: Path) -> None:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    dest.parent.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(req, timeout=300) as r, open(dest, "wb") as out:
        shutil.copyfileobj(r, out, length=1 << 20)


def sha_file(path: Path, algo: str) -> str:
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def verify(path: Path, hashes: dict) -> None:
    for algo in ("sha512", "sha1"):
        if algo in hashes:
            if sha_file(path, algo) != hashes[algo]:
                raise RuntimeError(f"{path.name}: {algo} mismatch, refusing to use it")
            return


def safe_relative(name: str) -> PurePosixPath | None:
    """Return a normalised relative path, or None if the entry escapes its root."""
    p = PurePosixPath(name)
    if p.is_absolute() or ".." in p.parts or not p.parts:
        return None
    return p


# ---------------------------------------------------------------------------
# Resolving the link
# ---------------------------------------------------------------------------

def resolve_version(target: str, game_version: str | None) -> tuple[str, dict]:
    m = LINK_RE.search(target)
    slug, wanted = (m.group("slug"), m.group("version")) if m else (target.strip().strip("/"), None)

    params = {}
    if game_version:
        params["game_versions"] = json.dumps([game_version])
    query = ("?" + urllib.parse.urlencode(params)) if params else ""
    versions = http_json(f"{API}/project/{urllib.parse.quote(slug)}/version{query}")
    if not versions:
        raise SystemExit(f"No versions found for '{slug}' (check the link or --game-version).")

    if wanted:
        match = next((v for v in versions if v["id"] == wanted or v["version_number"] == wanted), None)
        if match is None:
            raise SystemExit(f"Version '{wanted}' not found for '{slug}'.")
        return slug, match
    # Modrinth returns newest first.
    return slug, versions[0]


def pick_mrpack(version: dict) -> dict:
    files = version.get("files", [])
    mrpacks = [f for f in files if f["filename"].lower().endswith(".mrpack")]
    if not mrpacks:
        raise SystemExit(f"Version {version.get('version_number')} has no .mrpack file.")
    return next((f for f in mrpacks if f.get("primary")), mrpacks[0])


# ---------------------------------------------------------------------------
# Extraction
# ---------------------------------------------------------------------------

RECIPE_RE = re.compile(r"^data/[^/]+/recipes/.+\.json$")
TAG_RE = re.compile(r"^data/[^/]+/tags/items/.+\.json$")


def wanted_entry(name: str) -> bool:
    return bool(RECIPE_RE.match(name) or TAG_RE.match(name))


def mod_ids_from_jar(zf: zipfile.ZipFile) -> set[str]:
    ids: set[str] = set()
    names = set(zf.namelist())
    for candidate in ("META-INF/mods.toml", "META-INF/neoforge.mods.toml"):
        if candidate in names:
            text = zf.read(candidate).decode("utf-8", errors="replace")
            ids.update(re.findall(r'modId\s*=\s*"([^"]+)"', text))
    if "fabric.mod.json" in names:
        try:
            ids.add(json.loads(zf.read("fabric.mod.json"))["id"])
        except (ValueError, KeyError):
            pass
    if "quilt.mod.json" in names:
        try:
            ids.add(json.loads(zf.read("quilt.mod.json"))["quilt_loader"]["id"])
        except (ValueError, KeyError):
            pass
    return ids


def extract_recipe_data(zf: zipfile.ZipFile, out: Path) -> tuple[int, int]:
    """Copy recipe and item-tag JSON from an open archive. Returns (files, bytes)."""
    files = size = 0
    for info in zf.infolist():
        if info.is_dir() or not wanted_entry(info.filename):
            continue
        rel = safe_relative(info.filename)
        if rel is None:
            continue
        dest = out.joinpath(*rel.parts)
        dest.parent.mkdir(parents=True, exist_ok=True)
        with zf.open(info) as src, open(dest, "wb") as dst:
            shutil.copyfileobj(src, dst)
        files += 1
        size += info.file_size
    return files, size


CONFIG_PREFIXES = ("overrides/config/", "overrides/defaultconfigs/",
                   "server-overrides/config/", "server-overrides/defaultconfigs/")
MAX_CONFIG_BYTES = 2 * 1024 * 1024


def extract_configs(pack: zipfile.ZipFile, out: Path) -> int:
    """Copy the pack's own config files (the values that decide config-gated recipes),
    keeping their path below the overrides/ prefix."""
    count = 0
    for info in pack.infolist():
        name = info.filename
        if info.is_dir() or not name.startswith(CONFIG_PREFIXES) or info.file_size > MAX_CONFIG_BYTES:
            continue
        # overrides/config/x -> config/x ; overrides/defaultconfigs/x -> defaultconfigs/x
        rel = safe_relative(name.split("/", 1)[1])
        if rel is None:
            continue
        dest = out / Path(*rel.parts)
        dest.parent.mkdir(parents=True, exist_ok=True)
        with pack.open(info) as src, open(dest, "wb") as dst:
            shutil.copyfileobj(src, dst)
        count += 1
    return count


def extract_from_mrpack(mrpack: Path, work: Path, out: Path) -> dict:
    stats = {"mods": 0, "datapacks": 0, "recipeFiles": 0, "bytes": 0,
             "kubejsScripts": 0, "modIds": set(), "pack": {}}

    with zipfile.ZipFile(mrpack) as pack:
        index = json.loads(pack.read("modrinth.index.json"))
        stats["pack"] = {"name": index.get("name", ""), "versionId": index.get("versionId", "")}

        jobs = []
        for f in index.get("files", []):
            rel = safe_relative(f["path"])
            if rel is None or not rel.parts or rel.parts[0] != "mods" or not rel.name.endswith(".jar"):
                continue
            if f.get("env", {}).get("server") == "unsupported":
                continue  # client-only mod: no server-side recipes
            jobs.append(f)

        # Mods first, datapacks after, so datapacks override mod data as they do in game.
        for f in jobs:
            name = PurePosixPath(f["path"]).name
            jar = work / "jar" / name
            url = next((u for u in f.get("downloads", []) if u.startswith(("https://", "http://"))), None)
            if not url:
                log(f"  skip {name}: no download URL")
                continue
            log(f"  mod  {name}")
            download(url, jar)
            try:
                verify(jar, f.get("hashes", {}))
                with zipfile.ZipFile(jar) as zf:
                    stats["modIds"] |= mod_ids_from_jar(zf)
                    n, b = extract_recipe_data(zf, out)
                stats["recipeFiles"] += n
                stats["bytes"] += b
                stats["mods"] += 1
            finally:
                jar.unlink(missing_ok=True)  # discard the jar once its data is pulled

        # Datapacks shipped in overrides/.
        for name in pack.namelist():
            if name.startswith(("overrides/datapacks/", "server-overrides/datapacks/")) and name.lower().endswith(".zip"):
                dp = work / "datapack.zip"
                with pack.open(name) as src, open(dp, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                try:
                    with zipfile.ZipFile(dp) as zf:
                        n, b = extract_recipe_data(zf, out)
                    stats["recipeFiles"] += n
                    stats["bytes"] += b
                    stats["datapacks"] += 1
                finally:
                    dp.unlink(missing_ok=True)

        # KubeJS scripts can't be evaluated without running the game, so only count them.
        stats["kubejsScripts"] = sum(
            1 for n in pack.namelist()
            if "kubejs/" in n and n.endswith(".js") and ("recipe" in n.lower() or "server_scripts" in n)
        )

    return stats


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def refresh_configs(target: Path, version: dict) -> int:
    """Download the .mrpack once, copy its config files into the existing dataset, discard it."""
    if not (target / "manifest.json").is_file():
        raise SystemExit(f"No dataset at {target}; run without --config-only first.")
    info = pick_mrpack(version)
    work = Path(tempfile.mkdtemp(prefix="fabricate-modpack-"))
    log(f"Working in {work} (discarded on success)")
    try:
        mrpack = work / "pack.mrpack"
        log(f"Downloading {info['filename']} for config files only ...")
        download(info["url"], mrpack)
        verify(mrpack, info.get("hashes", {}))
        config_dir = target / "config"
        if config_dir.exists():
            shutil.rmtree(config_dir)
        with zipfile.ZipFile(mrpack) as pack:
            count = extract_configs(pack, target)
        manifest_path = target / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["configFiles"] = count
        manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    except Exception:
        log(f"FAILED. Temp directory kept for inspection: {work}")
        raise
    shutil.rmtree(work, ignore_errors=True)
    log(f"Copied {count} config file(s) into {config_dir}. Modpack archive discarded.")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("link", help="Modrinth modpack link or slug")
    ap.add_argument("--game-version", default="1.20.1", help="Minecraft version filter (default 1.20.1; '' to disable)")
    ap.add_argument("--out", type=Path, default=DEFAULT_OUT, help="Output root (default build/modpack-data)")
    ap.add_argument("--test", action="store_true", help="Run the Gradle test suite against the result")
    ap.add_argument("--config-only", action="store_true",
                    help="Only copy the pack's config files into an existing dataset (no mod jars downloaded)")
    args = ap.parse_args()

    slug, version = resolve_version(args.link, args.game_version or None)
    vnum = re.sub(r"[^A-Za-z0-9._+-]+", "_", version.get("version_number", version["id"]))
    log(f"Modpack: {slug} {version.get('version_number')} ({version['id']})")

    target = args.out / slug / vnum
    if args.config_only:
        return refresh_configs(target, version)
    mrpack_info = pick_mrpack(version)
    work = Path(tempfile.mkdtemp(prefix="fabricate-modpack-"))  # new, empty directory
    log(f"Working in {work} (discarded on success)")

    try:
        mrpack = work / "pack.mrpack"
        log(f"Downloading {mrpack_info['filename']} ...")
        download(mrpack_info["url"], mrpack)
        verify(mrpack, mrpack_info.get("hashes", {}))

        data_out = work / "data-out"
        data_out.mkdir()
        stats = extract_from_mrpack(mrpack, work, data_out)
        with zipfile.ZipFile(mrpack) as pack:
            stats["configFiles"] = extract_configs(pack, data_out)

        # Only the recipe/tag data and a manifest are kept.
        if target.exists():
            shutil.rmtree(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(data_out), str(target))
        manifest = {
            "name": stats["pack"]["name"] or slug,
            "slug": slug,
            "versionNumber": version.get("version_number"),
            "versionId": version["id"],
            "modIds": sorted(stats["modIds"]),
            "mods": stats["mods"],
            "datapacks": stats["datapacks"],
            "recipeFiles": stats["recipeFiles"],
            "unevaluatedKubeJsScripts": stats["kubejsScripts"],
            "configFiles": stats["configFiles"],
        }
        (target / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    except Exception:
        log(f"FAILED. Temp directory kept for inspection: {work}")
        raise

    # Only now, after the needed files are safely extracted, discard the download.
    shutil.rmtree(work, ignore_errors=True)
    log(f"Extracted {stats['recipeFiles']} recipe/tag file(s) from {stats['mods']} mod(s) "
        f"and {stats['datapacks']} datapack(s); {stats['kubejsScripts']} KubeJS script(s) not evaluated.")
    log(f"Dataset: {target}")
    log("Downloaded modpack and mod jars discarded.")

    if args.test:
        gradlew = "gradlew.bat" if sys.platform.startswith("win") else "./gradlew"
        cmd = [gradlew, "test", f"-PrecipeData={target.resolve()}", "--tests",
               "com.sabbs.fabricate.dataset.ModpackDatasetTest"]
        log("Running: " + " ".join(cmd))
        return subprocess.call(cmd, cwd=REPO_ROOT, shell=sys.platform.startswith("win"))
    log(f"Run tests with:  gradlew test -PrecipeData=\"{target}\" --tests com.sabbs.fabricate.dataset.ModpackDatasetTest")
    return 0


if __name__ == "__main__":
    sys.exit(main())
