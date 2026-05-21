#!/usr/bin/env python3
"""
Adds `spring.config.import: classpath:application-features-full.yml`
to every test YAML so each test inherits the platform-full venue
feature catalog (Feature 034). Idempotent — running twice is a no-op.

Test YAMLs live under:
  market-system-tests/src/test/resources/
  market-perf-tests/src/main/resources/
  market-container-tests/src/test/resources/

Production market-definition YAMLs (none currently exist in the
repository) must NOT import the baseline; they enumerate market.features
explicitly. The script identifies test YAMLs by their location under
`market-*-tests/`, never by content, so production YAMLs are safe.

Skipped:
  - application-features-full.yml itself
  - any YAML already importing it

Usage:
  python3 scripts/migrate-test-yamls-to-features-full.py [--dry-run]

The script does not depend on PyYAML; it manipulates the `spring:` block
textually. This keeps it stable in the absence of a Python runtime
toolchain on every developer machine.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent

TEST_RESOURCE_DIRS = [
    REPO_ROOT / "market-system-tests" / "src" / "test" / "resources",
    REPO_ROOT / "market-perf-tests"   / "src" / "main" / "resources",
    REPO_ROOT / "market-container-tests" / "src" / "test" / "resources",
]

IMPORT_LINE = "    import: classpath:application-features-full.yml"
IMPORT_VALUE = "classpath:application-features-full.yml"
BASELINE_NAME = "application-features-full.yml"


def is_already_migrated(text: str) -> bool:
    return IMPORT_VALUE in text


def insert_import(text: str) -> str:
    """Insert spring.config.import under an existing `spring:` block, or
    add a fresh `spring:` block at the top.

    The insertion preserves any existing `spring.config.*` siblings.
    """
    lines = text.splitlines(keepends=True)
    out: list[str] = []
    i = 0
    inserted = False

    # Case 1: file already has a `spring:` block. Find it and look for
    # `spring.config:` underneath. If present, append `import:`. If
    # absent, insert a `config:` sub-block.
    in_spring = False
    spring_indent = 0
    spring_inserted = False
    saw_config_key = False

    while i < len(lines):
        line = lines[i]
        stripped = line.lstrip()
        indent = len(line) - len(stripped)

        if not in_spring:
            if stripped.startswith("spring:") and indent == 0:
                in_spring = True
                spring_indent = 0
                out.append(line)
                i += 1
                continue
            out.append(line)
            i += 1
            continue

        # Inside spring: block. Look for first child with indent ==
        # spring_indent + 2 to determine indentation. Allow for
        # comments and blank lines.
        if stripped == "" or stripped.startswith("#"):
            out.append(line)
            i += 1
            continue

        if indent <= spring_indent and not stripped.startswith("- "):
            # Left the spring: block (back to top-level or sibling key).
            if not spring_inserted:
                out.append(f"  config:\n")
                out.append(f"{IMPORT_LINE}\n")
                spring_inserted = True
            in_spring = False
            out.append(line)
            i += 1
            continue

        # We are inside the spring block. Look for `config:` direct child.
        # Direct-child indent is spring_indent + 2 = 2.
        if indent == 2 and stripped.startswith("config:"):
            saw_config_key = True
            # Walk through config:'s body, capturing indent and looking
            # for an existing import: key.
            out.append(line)
            i += 1
            config_body_indent = None
            saw_import = False
            while i < len(lines):
                line2 = lines[i]
                stripped2 = line2.lstrip()
                indent2 = len(line2) - len(stripped2)
                if stripped2 == "" or stripped2.startswith("#"):
                    out.append(line2)
                    i += 1
                    continue
                if indent2 <= 2 and not stripped2.startswith("- "):
                    # back out of config:
                    break
                if config_body_indent is None:
                    config_body_indent = indent2
                if indent2 == config_body_indent and stripped2.startswith("import:"):
                    saw_import = True
                out.append(line2)
                i += 1
            if not saw_import:
                # Insert an import: line at the right indent.
                indent_str = " " * (config_body_indent if config_body_indent else 4)
                out.append(f"{indent_str}import: {IMPORT_VALUE}\n")
            spring_inserted = True
            continue

        out.append(line)
        i += 1

    # Drained the file. If we were still in spring at EOF, append.
    if in_spring and not spring_inserted:
        out.append(f"  config:\n")
        out.append(f"{IMPORT_LINE}\n")
        spring_inserted = True

    # Case 2: no `spring:` block at all. Add one at the top.
    if not in_spring and not spring_inserted and "\nspring:" not in text and not text.startswith("spring:"):
        new_block = (
            "spring:\n"
            "  config:\n"
            f"{IMPORT_LINE}\n"
            "\n"
        )
        return new_block + "".join(out)

    return "".join(out)


def collect_yamls() -> list[Path]:
    yamls: list[Path] = []
    for d in TEST_RESOURCE_DIRS:
        if not d.exists():
            continue
        for p in d.rglob("application*.yml"):
            if p.name == BASELINE_NAME:
                continue
            yamls.append(p)
    return sorted(yamls)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true", help="report changes without writing")
    args = ap.parse_args()

    yamls = collect_yamls()
    print(f"Found {len(yamls)} test YAML file(s).")
    modified = 0
    skipped = 0
    for p in yamls:
        text = p.read_text()
        if is_already_migrated(text):
            skipped += 1
            continue
        new_text = insert_import(text)
        if new_text == text:
            skipped += 1
            continue
        if args.dry_run:
            print(f"  WOULD MIGRATE: {p.relative_to(REPO_ROOT)}")
        else:
            p.write_text(new_text)
            print(f"  migrated: {p.relative_to(REPO_ROOT)}")
        modified += 1
    print(f"Done. Modified: {modified}, Skipped (already migrated): {skipped}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
