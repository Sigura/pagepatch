#!/usr/bin/env bash
# Writes fixtures/, golden/ and core's reference data tables from the TypeScript reference engine (read-only checkout).
#   scripts/export-goldens.sh           regenerate in place
#   scripts/export-goldens.sh --check   regenerate into a temp dir and fail if anything differs
set -euo pipefail
cd "$(dirname "$0")/.."
REF="${PDF_TOOLKIT_REF:-$HOME/pdf_editor}"

command -v node >/dev/null || { echo "node 20+ is required" >&2; exit 1; }
[ -f "$REF/packages/pdf-core/src/index.ts" ] || { echo "Reference checkout not found at $REF (set PDF_TOOLKIT_REF)" >&2; exit 1; }
[ -x "$REF/node_modules/.bin/tsx" ] || { echo "Run 'corepack pnpm install' in $REF first" >&2; exit 1; }
[ -d fonts ] || { echo "fonts/ (the bundled font set) is missing" >&2; exit 1; }
ls "$REF"/node_modules/.pnpm | grep -q '^playwright@' || { echo "Playwright is missing from $REF (corepack pnpm install there)" >&2; exit 1; }

mode="${1:-}"
if [ "$mode" = "--check" ]; then
  out="$(mktemp -d)"
  trap 'rm -rf "$out"' EXIT
else
  out="$PWD"
  rm -rf fixtures golden core/src/main/resources/com/pagepatch/core/data
fi

echo "== Reference engine: fixtures, models, edits, merges"
# tsx runs from the reference checkout so its packages resolve; the script reads and writes only paths given here.
(cd "$REF" && ./node_modules/.bin/tsx "$OLDPWD/scripts/goldens/export.mts" "$REF" "$out")

echo "== Reference engine data: encodings and standard-14 metrics"
(cd "$REF" && ./node_modules/.bin/tsx "$OLDPWD/scripts/goldens/engine-data.mts" "$REF" "$out")

echo "== pdf.js renders"
read -ra renders <<< "$(node -e 'console.log(require(process.argv[1]).renders.join(" "))' "$PWD/scripts/golden-cases.json")"
node scripts/goldens/render.mjs "$REF" "$out" "${renders[@]}"

echo "== Web editor pixel algorithms on the renders"
(cd "$REF" && ./node_modules/.bin/tsx "$OLDPWD/scripts/goldens/pixels.mts" "$REF" "$out")

echo "== pdf.js viewer data: page labels, outline, links, text items"
node scripts/goldens/viewer.mjs "$REF" "$out"

echo "== pdf.js forms: fields of forms.pdf, filled and read back"
node scripts/goldens/forms.mjs "$REF" "$out"

echo "== pdf.js XFA layout in Chromium: boxes of the dynamic XFA fixtures, filled datasets"
node scripts/goldens/xfa-layout.mjs "$REF" "$out"

echo "== Signatures and flattening (pdf-lib, incremental save)"
(cd "$REF" && ./node_modules/.bin/tsx "$OLDPWD/scripts/goldens/sign.mts" "$REF" "$out")

if [ "$mode" = "--check" ]; then
  echo "== Comparing with the committed goldens"
  diff -r -q fixtures "$out/fixtures"
  diff -r -q golden "$out/golden"
  diff -r -q core/src/main/resources/com/pagepatch/core/data "$out/core/src/main/resources/com/pagepatch/core/data"
  echo "== Goldens are up to date"
else
  echo "== Wrote $(find fixtures golden -type f | wc -l) files ($(du -sh golden | cut -f1) in golden/)"
fi
