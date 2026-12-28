#!/usr/bin/env bash
# Regenera web/media/ desde web/media-src/. Solo hace falta si cambian las imágenes de origen.
# Requiere macOS (sips) y cwebp (brew install webp). Después: npm run build.
#
# media-src/social-preview-masked.png es docs/media/social-preview.png con la línea
# «github.com/kalt2212/shareon» tapada (el repositorio es privado y el enlace daría 404).
# Se obtuvo renderizando media-src/mask.html (con sp.png = docs/media/social-preview.png
# en la misma carpeta) en Chrome sin interfaz a 1280x640:
#   chrome-headless-shell --hide-scrollbars --window-size=1280,640 \
#     --screenshot=social-preview-masked.png file://$PWD/mask.html
# media-src/ic_launcher-192.png es app/src/main/res/mipmap-xxxhdpi/ic_launcher.png.
set -euo pipefail
cd "$(dirname "$0")/.."
src=media-src
out=media
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$out"

# Imagen Open Graph 1200x630: escalar a 630 de alto y recortar al centro.
sips -s format png --resampleHeight 630 "$src/social-preview-masked.png" --out "$tmp/og1.png" >/dev/null
sips -c 630 1200 "$tmp/og1.png" --out "$tmp/og2.png" >/dev/null
sips -s format jpeg -s formatOptions 82 "$tmp/og2.png" --out "$out/og.jpg" >/dev/null

# Imagen de la portada en WebP, 1280 y 640 de ancho.
cwebp -quiet -q 80 "$src/social-preview-masked.png" -o "$out/social-preview-1280.webp"
cwebp -quiet -q 80 -resize 640 320 "$src/social-preview-masked.png" -o "$out/social-preview-640.webp"

# Logo de la cabecera (32 px a 2x) e iconos.
cwebp -quiet -q 85 -resize 64 64 "$src/ic_launcher-192.png" -o "$out/logo-64.webp"
for s in 16 32 180 192; do
  sips -s format png -z "$s" "$s" "$src/ic_launcher-192.png" --out "$out/icon-$s.png" >/dev/null
done
ls -l "$out"
