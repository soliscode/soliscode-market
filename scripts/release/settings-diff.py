#!/usr/bin/env python3
"""T-0277: the "Settings" section of a release's notes.

Compares the venue's settings catalog (market-settings.json, written by SettingsCatalogGenerator)
with the previous release's, and prints, as Markdown, the settings added, removed, probably
renamed, and those whose default, type or allowed values changed.

Usage: settings-diff.py <previous release's catalog, may be missing> <this release's catalog>
"""
import json
import os
import sys


def load(path):
    with open(path, encoding="utf-8") as f:
        return {s["key"]: s for s in json.load(f)["settings"]}


def shown(value):
    return "none" if value is None else f"`{value}`"


def main(old_path, new_path):
    new = load(new_path)
    if not os.path.exists(old_path):
        print(f"The first release with a published settings catalog: {len(new)} settings, in "
              "`market-settings.json` (`META-INF/` in the venue's jar, and "
              "`com.soliscode:market-app:<version>:json:settings`). "
              "See docs/tech-design/reference/settings.md.")
        return
    old = load(old_path)
    added = sorted(set(new) - set(old))
    removed = sorted(set(old) - set(new))

    # A removed and an added setting with the same description, or the same last segment, type
    # and default, are reported as a rename.
    renamed = []
    for r in list(removed):
        for a in added:
            o, n = old[r], new[a]
            same_text = o["description"] and o["description"] == n["description"]
            same_shape = (r.rsplit(".", 1)[-1] == a.rsplit(".", 1)[-1] and o["type"] == n["type"]
                          and o.get("default") == n.get("default"))
            if same_text or same_shape:
                renamed.append((r, a))
                removed.remove(r)
                added.remove(a)
                break

    changed = []
    for key in sorted(set(old) & set(new)):
        o, n = old[key], new[key]
        notes = []
        if o.get("default") != n.get("default"):
            notes.append(f"default {shown(o.get('default'))} → {shown(n.get('default'))}")
        if o["type"] != n["type"]:
            notes.append(f"type {o['type']} → {n['type']}")
        if o.get("allowedValues") != n.get("allowedValues"):
            notes.append(f"allowed values {o.get('allowedValues')} → {n.get('allowedValues')}")
        if o.get("runtimeChangeable") != n.get("runtimeChangeable"):
            notes.append("now changeable at runtime" if n.get("runtimeChangeable") else "no longer changeable at runtime")
        if notes:
            changed.append((key, notes))

    if not (added or removed or renamed or changed):
        print("No setting added, removed, renamed, or changed in its default.")
        return
    for key in added:
        print(f"- **Added** `{key}` ({new[key]['type']}, default {shown(new[key].get('default'))}): "
              f"{new[key]['description']}")
    for key in removed:
        print(f"- **Removed** `{key}`.")
    for r, a in renamed:
        print(f"- **Renamed** `{r}` → `{a}`.")
    for key, notes in changed:
        print(f"- **Changed** `{key}`: {'; '.join(notes)}.")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
