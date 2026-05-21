#!/usr/bin/env bash
# Install the project's git hooks into .git/hooks.
#
# Symlinks each script under scripts/git-hooks/ into .git/hooks/ so updates to
# the committed hook source flow through automatically. Existing hook files
# at the destination are backed up to <name>.local before being replaced.
#
# Re-run after pulling new hooks.

set -euo pipefail

repo_root="$(git rev-parse --show-toplevel)"
src_dir="$repo_root/scripts/git-hooks"
dst_dir="$repo_root/.git/hooks"

if [[ ! -d "$src_dir" ]]; then
    echo "install-git-hooks: $src_dir not found" >&2
    exit 1
fi

mkdir -p "$dst_dir"

shopt -s nullglob
for src in "$src_dir"/*; do
    name="$(basename "$src")"
    dst="$dst_dir/$name"

    # Preserve user-local hooks that aren't symlinks already pointing at our source.
    if [[ -e "$dst" || -L "$dst" ]]; then
        if [[ -L "$dst" && "$(readlink "$dst")" == "$src" ]]; then
            echo "install-git-hooks: $name already linked, skipping"
            continue
        fi
        backup="$dst.local"
        echo "install-git-hooks: backing up existing $name -> $(basename "$backup")"
        mv "$dst" "$backup"
    fi

    ln -s "$src" "$dst"
    chmod +x "$src"
    echo "install-git-hooks: linked $name -> scripts/git-hooks/$name"
done

echo "install-git-hooks: done. Bypass any gate (rare!) with: git commit --no-verify"
