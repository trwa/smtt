#!/usr/bin/env bash
# Render every docs/diagrams/*.lini to docs/img/diagrams/<name>-light.svg and <name>-dark.svg with
# lini (pinned in mise.toml). The background is transparent (the sources set fill: none); --static
# outlines the text, so the SVG looks the same in any viewer, with or without the font.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
out="$root/docs/img/diagrams"
mkdir -p "$out"
cd "$root/docs/diagrams"
for src in *.lini; do
  name=${src%.lini}
  for theme in light dark; do
    lini --strict --static --theme "$theme" "$src" -o "$out/$name-$theme.svg"
  done
  echo "rendered $name"
done
