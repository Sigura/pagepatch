#!/usr/bin/env bash
# Downloads the bundled font families that don't come from the reference checkout into fonts/<family>/:
# the regular, italic, bold and bold italic TTFs and LICENSE_FONT of each pinned @expo-google-fonts package,
# checked against the registry's sha512. The files are committed; rerun only to change the set.
set -euo pipefail
cd "$(dirname "$0")/.."

PACKAGES=(
  inter@0.4.2 open-sans@0.4.2 montserrat@0.4.2 pt-sans@0.4.1 pt-serif@0.4.1 lora@0.4.2 fira-sans@0.4.1
  source-sans-3@0.4.2 source-serif-4@0.4.2 ibm-plex-sans@0.4.1 playfair-display@0.4.2 raleway@0.4.2
  rubik@0.4.2 jetbrains-mono@0.4.1
)
STYLES=(400Regular 400Regular_Italic 700Bold 700Bold_Italic)

for tool in curl tar python3 openssl; do
  command -v "$tool" >/dev/null || { echo "$tool is needed" >&2; exit 1; }
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

for spec in "${PACKAGES[@]}"; do
  name=${spec%@*}
  version=${spec#*@}
  echo "== $name $version"
  read -r url integrity < <(curl -fsS -m 30 "https://registry.npmjs.org/@expo-google-fonts%2f$name/$version" |
    python3 -I -c "import sys, json; d = json.load(sys.stdin)['dist']; print(d['tarball'], d['integrity'])")
  curl -fsS -m 300 -o "$work/$name.tgz" "$url"
  got="sha512-$(openssl dgst -sha512 -binary "$work/$name.tgz" | openssl base64 -A)"
  [ "$got" = "$integrity" ] || { echo "$name: checksum mismatch" >&2; exit 1; }
  mkdir -p "$work/$name"
  tar xzf "$work/$name.tgz" -C "$work/$name"
  rm -rf "fonts/$name"
  mkdir -p "fonts/$name"
  cp "$work/$name/package/LICENSE_FONT" "fonts/$name/"
  for style in "${STYLES[@]}"; do
    file=$(find "$work/$name/package/$style" -name "*_$style.ttf" | head -1)
    [ -n "$file" ] || { echo "$name: no $style TTF" >&2; exit 1; }
    cp "$file" "fonts/$name/"
  done
done
echo "== $(ls fonts | wc -l) families in fonts/, $(du -sh fonts | cut -f1)"
