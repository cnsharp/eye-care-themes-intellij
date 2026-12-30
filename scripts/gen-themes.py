#!/usr/bin/env python3
"""Regenerate the 5 preset theme JSONs from EyeCareCustomTheme.kt's UI key lists.

The Kotlin key lists are the single source of truth shared with the runtime
custom theme, so preset and custom themes can never drift apart. Palette
derivation mirrors EyeCarePalette.kt.
"""

import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
KT = ROOT / "src/main/kotlin/com/cnsharp/intellij/EyeCareCustomTheme.kt"
RES = ROOT / "src/main/resources"

PRESETS = {
    "green": ("Light Green", "#C7EDCC"),
    "yellow": ("Almond Yellow", "#FAF9DE"),
    "pink": ("Pink Sand", "#FDE6E0"),
    "blue": ("Sky Blue", "#DCEAF5"),
    "lavender": ("Lavender", "#E6E6FA"),
}


def keylist(name: str) -> list[str]:
    match = re.search(rf"private val {name} = listOf\((.*?)\n    \)", KT.read_text(), re.S)
    if not match:
        raise RuntimeError(f"key list {name} not found")
    # Strip // comments BEFORE extracting quoted strings — comments contain
    # quoted prose (e.g. "拖影", "Changes") that are not UI keys.
    body = "\n".join(line.split("//")[0] for line in match.group(1).splitlines())
    keys = re.findall(r'"([^"]+)"', body)
    for key in keys:
        if "." not in key:
            raise RuntimeError(f"invalid UI key {key!r} in {name}")
    return keys


def hx(rgb: tuple[int, int, int]) -> str:
    return "#%02X%02X%02X" % rgb


def blend(a, b, ratio):
    return tuple(round(x * (1 - ratio) + y * ratio) for x, y in zip(a, b))


def darken(c, factor):
    return tuple(round(x * (1 - factor)) for x in c)


def main():
    shades = {
        "editorBackground": keylist("EDITOR_KEYS"),
        "basicBackground": keylist("CHROME_KEYS"),
        "chromeStrongBackground": keylist("STRONG_KEYS"),
    }
    ui = {}
    for ref, keys in shades.items():
        for key in keys:
            if key in ui:
                raise RuntimeError(f"duplicate UI key {key!r}")
            ui[key] = ref

    for name, (title, base_hex) in PRESETS.items():
        base = tuple(int(base_hex[i:i + 2], 16) for i in (1, 3, 5))
        colors = {
            "basicBackground": hx(darken(base, 0.10)),
            "editorBackground": hx(blend(base, (255, 255, 255), 0.35)),
            "chromeStrongBackground": hx(darken(base, 0.16)),
            "link.foreground": "#0055B3",
        }
        theme = {
            "name": title,
            "dark": False,
            "author": "cnsharp",
            "editorScheme": f"/eyecare_{name}.xml",
            "colors": colors,
            "ui": ui,
        }
        (RES / f"eyecare_{name}.theme.json").write_text(
            json.dumps(theme, indent=2, ensure_ascii=False) + "\n"
        )
        # Only CTRL_CLICKABLE and TEXT backgrounds in the editor scheme use the
        # lighter editor shade; other backgrounds (e.g. MATCHED_BRACE_ATTRIBUTES)
        # keep their own colors.
        xml_path = RES / f"eyecare_{name}.xml"
        editor_hex = colors["editorBackground"].lstrip("#").lower()
        xml = xml_path.read_text()
        for block in ("CTRL_CLICKABLE", "TEXT"):
            pattern = rf'(<option name="{block}">\s*<value>.*?<option name="BACKGROUND" value=")[0-9a-fA-F]{{6}}(")'
            xml, count = re.subn(pattern, rf"\g<1>{editor_hex}\g<2>", xml, flags=re.S)
            if count != 1:
                raise RuntimeError(f"expected 1 BACKGROUND in {block} of {xml_path.name}, got {count}")
        xml_path.write_text(xml)
        print(f"{name}: {len(ui)} ui keys, editor={colors['editorBackground']}, "
              f"chrome={colors['basicBackground']}, strong={colors['chromeStrongBackground']}")


if __name__ == "__main__":
    main()
