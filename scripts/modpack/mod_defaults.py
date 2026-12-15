#!/usr/bin/env python3
"""Generate the default-value tables for mods whose recipe gates depend on their config.

A mod's shipped defaults live in its compiled code, not in a data file, so this reads them
from the jar with javap (ships with the JDK). Run it once per mod version and commit the
output; the tests read the committed JSON and need no JDK.

    python scripts/modpack/mod_defaults.py mcdw path/to/mcdw-9.1.0.jar 9.1.0 \
        --javap "C:/Program Files/Java/jdk-17/bin/javap.exe" \
        --out src/test/resources/mod-defaults/mcdw-9.1.0.json

Supported mods:
  mcdw  Minecraft Dungeons Weapons: each weapon enum constant's isEnabled literal, plus
        ItemsID constants (enabled by default).
  mcda  Minecraft Dungeons Armor: each ArmorSets constant with its item stems. Every set
        defaults to enabled (McdaEnableArmorsConfig puts true for every set).

Everything is read from the jar's own classes. Output is sorted so diffs stay readable.
"""
import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

MCDW_ENUM_PREFIX = "chronosacaria/mcdw/enums/"
MCDA_SET_CLASS = "chronosacaria/mcda/items/ArmorSets.class"

# <clinit> pattern for a constant with a name, an ordinal and an enabled literal
# (verified against MCDW: `ldc "BOW_BONEBOW"; iconst_1 (ordinal); iconst_1 (isEnabled)`).
MCDW_CONSTANT = re.compile(
    r'ldc(?:_w)?\s+#\d+\s+// String ([A-Z][A-Z0-9_]+)\n'
    r'\s+\d+: (iconst_\d|bipush\s+-?\d+)\n'
    r'\s+\d+: (iconst_[01])\b'
)
# ArmorSets: name, ordinal, lowercase name, then the plural item stem.
MCDA_CONSTANT = re.compile(
    r'ldc(?:_w)?\s+#\d+\s+// String ([A-Z][A-Z0-9_]+)\n'
    r'\s+\d+: (?:iconst_\d|bipush\s+-?\d+)\n'
    r'\s+\d+: ldc(?:_w)?\s+#\d+\s+// String ([a-z_]+)\n'
    r'\s+\d+: ldc(?:_w)?\s+#\d+\s+// String ([a-z_]+)'
)


def javap(javap_exe: str, class_file: Path) -> str:
    return subprocess.run(
        [javap_exe, "-c", "-p", str(class_file)],
        check=True, capture_output=True, text=True, encoding="utf-8",
    ).stdout


def static_init(text: str) -> str:
    """The <clinit> section of a javap -c dump."""
    i = text.find("static {};")
    return text[i:] if i >= 0 else ""


def extract(jar: Path, prefix_or_name: str, work: Path) -> list[Path]:
    """Extract matching classes into the work directory (never into the jar's own folder)."""
    out = []
    with zipfile.ZipFile(jar) as z:
        for name in z.namelist():
            if not name.endswith(".class"):
                continue
            if name == prefix_or_name or (prefix_or_name.endswith("/") and name.startswith(prefix_or_name)):
                target = work / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(z.read(name))
                out.append(target)
    return out


def mcdw_defaults(jar: Path, javap_exe: str, work: Path) -> dict:
    items = {}
    for cls in extract(jar, MCDW_ENUM_PREFIX, work):
        text = javap(javap_exe, cls)
        if "extends java.lang.Enum" not in text or not cls.stem.endswith("ID"):
            continue
        for m in MCDW_CONSTANT.finditer(static_init(text)):
            items[m.group(1)] = (m.group(3) == "iconst_1")
    # ItemsID constants are enabled unless the pack's config turns them off.
    for cls in extract(jar, "chronosacaria/mcdw/enums/ItemsID.class", work):
        for c in re.findall(r"public static final \S+ (ITEM_[A-Z0-9_]+);", javap(javap_exe, cls)):
            items[c] = True
    return {"mod": "mcdw", "items": dict(sorted(items.items()))}


def mcda_defaults(jar: Path, javap_exe: str, work: Path) -> dict:
    sets = []
    for cls in extract(jar, MCDA_SET_CLASS, work):
        for m in MCDA_CONSTANT.finditer(static_init(javap(javap_exe, cls))):
            name, lower, plural = m.group(1), m.group(2), m.group(3)
            stems = sorted({lower, plural, name.lower()})
            sets.append({"set": name, "stems": stems, "enabled": True})
    return {"mod": "mcda", "sets": sorted(sets, key=lambda s: s["set"])}


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("mod", choices=["mcdw", "mcda"])
    p.add_argument("jar", type=Path)
    p.add_argument("version")
    p.add_argument("--javap", default="javap", help="path to javap (JDK 17+)")
    p.add_argument("--out", type=Path, required=True)
    args = p.parse_args()

    if shutil.which(args.javap) is None and not Path(args.javap).exists():
        print(f"javap not found: {args.javap}", file=sys.stderr)
        return 2

    work = Path(tempfile.mkdtemp(prefix="fabricate-mod-defaults-"))
    try:
        data = mcdw_defaults(args.jar, args.javap, work) if args.mod == "mcdw" else mcda_defaults(args.jar, args.javap, work)
    finally:
        shutil.rmtree(work, ignore_errors=True)

    data["version"] = args.version
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    count = len(data.get("items", data.get("sets", [])))
    print(f"wrote {args.out} ({count} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
