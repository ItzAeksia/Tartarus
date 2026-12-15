#!/usr/bin/env bash
# Downloads every list in filters/sources.txt into the given directory.
# A failed download is reported but doesn't stop the run; the compiler
# refuses to ship if too little arrives.
set -uo pipefail
out="${1:-lists}"
mkdir -p "$out"
root="$(cd "$(dirname "$0")/.." && pwd)"
grep -vE '^\s*(#|$)' "$root/filters/sources.txt" | while read -r _tier name url; do
  if curl -fsSL --retry 3 --max-time 120 -A "Tartarus filter compiler" -o "$out/$name.txt" "$url"; then
    echo "ok    $name ($(wc -l < "$out/$name.txt") lines)"
  else
    echo "FAIL  $name ($url)"
    rm -f "$out/$name.txt"
  fi
done
