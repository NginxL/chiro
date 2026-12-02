#!/bin/sh
# Renders the PNG icons from the SVGs with resvg (https://github.com/linebender/resvg;
# `brew install resvg` or `cargo install resvg`). Run from web/: icon-src/render.sh
# resvg warns that it skips favicon.svg's dark-mode rule: favicon-32.png is the light version, as intended.
set -e
render() { # svg size out
  resvg -w "$2" -h "$2" "$1" "$3"
}
render public/favicon.svg 32 public/favicon-32.png
render icon-src/any.svg 192 public/icon-192.png
render icon-src/any.svg 512 public/icon-512.png
render icon-src/maskable.svg 512 public/icon-maskable-512.png
render icon-src/square.svg 180 public/apple-touch-icon.png
