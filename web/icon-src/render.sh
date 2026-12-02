#!/bin/sh
# Renders the PWA's PNG icons from the SVGs with headless Chrome. Run from web/.
set -e
chrome="${CHROME:-/Applications/Google Chrome.app/Contents/MacOS/Google Chrome}"
render() { # svg size out
  tmp=$(mktemp -d)
  printf '<html><body style="margin:0"><img src="file://%s" width="%s" height="%s"></body></html>' "$PWD/$1" "$2" "$2" > "$tmp/i.html"
  "$chrome" --headless=new --disable-gpu --hide-scrollbars --default-background-color=00000000 \
    --window-size="$2,$2" --screenshot="$3" "file://$tmp/i.html" >/dev/null 2>&1
  rm -r "$tmp"
}
render public/favicon.svg 192 public/icon-192.png
render public/favicon.svg 512 public/icon-512.png
render icon-src/maskable.svg 512 public/icon-maskable-512.png
render icon-src/square.svg 180 public/apple-touch-icon.png
