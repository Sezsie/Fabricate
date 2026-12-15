# Fabricate test suite

These tests check the crafting planner without starting Minecraft. Nothing opens a
window, a world, or a server. The Java tests only bootstrap the vanilla item
registries in-process.

The suite has two parts:

1. **Java (JUnit 5)** in `src/test/java`: planner logic, recipe loading, and checks
   against vanilla recipes or a modpack's recipes.
2. **Python** in `scripts/modpack`: downloads a Modrinth modpack, keeps only its
   recipe and tag data, and discards the rest.

## Requirements

- Windows with the Gradle wrapper in the repo (`gradlew.bat`). The wrapper provides
  Gradle; the JDK 17 toolchain is picked up automatically.
- The first run downloads Forge and Minecraft into the Gradle cache. This is slow
  once and fast afterwards.
- Python 3.10 or newer, for the modpack tool. Standard library only; nothing to install.
- Internet access only when you fetch a modpack.

## Running the Java tests

From the repo root:

```powershell
.\gradlew.bat test
```

Results print in the terminal. The full HTML report is at
`build\reports\tests\test\index.html`.

Two groups skip by design:

- **Vanilla checks** need the Minecraft server jar from the Forge cache. If it isn't
  found, they skip. To point at a jar yourself:
  ```powershell
  .\gradlew.bat test -PvanillaServerJar="C:\path\to\server.jar"
  ```
- **Modpack checks** need a dataset. They skip until you give one (see below).

## Mod config gates

Some recipes only exist when a mod setting is on. The fetcher copies the pack's
`overrides/config` and `overrides/defaultconfigs` into the dataset, and the test reads these
settings:

| Condition | Read from |
|---|---|
| `supplementaries:flag`, `amendments:flag` | the named boolean in the mod's common config |
| `mcda:item_enabled` | the item's armor set in `mcda/mcda_enable_armors.json5`, else the mod default (enabled) |
| `mcdw:item_enabled` | the weapon's `isEnabled` in `mcdw/mcdw_stats_config.json5`, or `ITEMS_ENABLED.ITEM_<NAME>` in `mcdw/mcdw_items_registry.json5`, else the mod default |
| `zenith:module` | `B:"Enable <Name> Module"` in `zenith/zenith.cfg` |
| `farmersdelight:vanilla_crates_enabled`, `things:agglomeration_enabled` | one named key each |
| `modern_industrialization:ae_compat_loaded` | `enableAe2Integration`, and the AE2 mod must be loaded |

An item the pack's config doesn't mention uses the mod's own default, which is
bundled in `src/test/resources/mod-defaults/` (MCDW 9.1.0, MCDA 5.0.2). An item that
doesn't exist in the mod at all is never registered, so its gate is false. To regenerate
a table for a different mod version (needs a JDK for `javap`):

    python scripts/modpack/mod_defaults.py mcdw <mod.jar> <version> --javap "<JDK>/bin/javap.exe" --out src/test/resources/mod-defaults/mcdw-<version>.json

If a pack changes config, run `fetch_modpack.py <link> --config-only` to refresh the
config files without downloading the mods again.

## Testing a Modrinth modpack

Paste a modpack link. The tool downloads the pack, extracts its recipe and tag
files, then deletes the download.

```powershell
python scripts\modpack\fetch_modpack.py https://modrinth.com/modpack/<slug> --test
```

This accepts a link to the pack page, a link to a specific version, or a bare slug.
By default it selects the 1.20.1 version. Use `--game-version ""` to turn that
filter off.

What happens:

- The `.mrpack` and each server-side mod jar are downloaded into a new folder in your
  temp directory (`%TEMP%\fabricate-modpack-*`).
- Each jar is deleted as soon as its recipe data is extracted.
- The extracted data and a `manifest.json` go to
  `build\modpack-data\<slug>\<version>\`.
- The temp folder is deleted only after extraction succeeds. If the run fails, it
  is kept and its path is printed.

Expect a large download. Some packs are over 1 GB.

You can also run the Java side on a dataset you already have:

```powershell
.\gradlew.bat test --tests com.sabbs.fabricate.dataset.ModpackDatasetTest -PrecipeData="build\modpack-data\<slug>\<version>"
```

Optional properties:

| Property | Effect |
|---|---|
| `-PrecipeData=<dir>` | Dataset folder to test (required for modpack checks). |
| `-Pscenarios=<file.json>` | Pack-specific expectations. Defaults to `src/test/resources/scenarios/vanilla.json`. |
| `-PcompareWith=<report.json>` | Diff this run's sweep against an earlier report. |

## How modded items are handled

Every item id a pack's recipes or tags mention gets an item. Vanilla ids use the real
registry item. Any other id gets a stand-in item, registered under its mod id, so
recipes that use or produce mod items can be planned. Nothing needs to be listed in
advance: the stand-ins come from whatever dataset is loaded.

This needs Forge's item registry to be opened for registration in the test JVM. The
harness clears two Forge locks by reflection (see `HeadlessMinecraft`). It is pinned to
Forge 47.3.0, the version in `build.gradle`. If that version changes and the suite fails
with a message about Forge internals, that is the place to look.

## Known limits

- **A few conditions are still undecided.** Fluid tags (`fabric:fluid_tags_populated`,
  6 recipes) aren't extracted yet, and one Aquaculture gate (`aquaculture:neptunium_items_enabled`)
  has no rule. Those recipes are skipped and counted.
- **Fabric ingredient types are partly supported.** `fabric:difference` and similar are
  skipped and counted as `skippedUnsupported` (about 35 for Prominence II).
- **Results are for the pack's data, not the game.** The sweep does not model mining,
  drops, trading, or whether a recipe is enabled in a given config.

## Reports

All reports go to `build\fabricate-reports\`:

- `<name>.json`: scenario results, stats, and the per-item sweep. Names are
  `vanilla-1.20.1` or `<slug>-<version>`.
- `<name>.diff.txt`: written when `-PcompareWith` is used. Lists items that became
  plannable, stopped being plannable, or changed base cost.

The sweep asks, for each item some recipe produces, whether the planner can make it
when every recipe ingredient is in stock. It is a check on the recipe graph. It does
not model mining, drops or trading.

## Python tests (the modpack tool)

These run offline against a local fake Modrinth server:

```powershell
python -m unittest discover -s scripts\modpack -p "test_*.py" -v
```

## Where things live

- `src/test/java/com/sabbs/fabricate/planner/`: planner tests.
- `src/test/java/com/sabbs/fabricate/testsupport/`: headless bootstrap, dataset loader,
  scenario runner, and report code.
- `src/test/java/com/sabbs/fabricate/dataset/`: vanilla and modpack checks.
- `src/test/resources/scenarios/vanilla.json`: shared scenarios. Add entries here to
  check new behaviour. The same file runs against vanilla and every pack.
- `scripts/modpack/`: the fetcher and its tests.
