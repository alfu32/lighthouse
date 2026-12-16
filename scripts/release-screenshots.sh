#!/usr/bin/env bash
# Prints a "Screenshots" section for a release's notes: one embedded image per file in
# docs/releases/screenshots/<tag>/, served from the tagged tree. Prints nothing when there are none.
# usage: release-screenshots.sh <owner/repo> <tag>
set -euo pipefail
repo="$1"; tag="$2"; dir="docs/releases/screenshots/$tag"
shopt -s nullglob
files=("$dir"/*.png "$dir"/*.jpg "$dir"/*.gif)
[ ${#files[@]} -eq 0 ] && exit 0
printf '\n### Screenshots\n'
for f in "${files[@]}"; do
  name=$(basename "$f"); title=${name%.*}; title=${title//-/ }
  printf '\n**%s**\n\n![%s](https://raw.githubusercontent.com/%s/%s/%s)\n' "$title" "$title" "$repo" "$tag" "$f"
done
