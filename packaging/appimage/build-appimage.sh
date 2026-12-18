#!/bin/sh
# Assembles the AppDir from a jpackage app image and packs it with appimagetool.
# usage: build-appimage.sh --app-image DIR --metainfo FILE --version V --arch x86_64|aarch64 --out DIR --appimagetool FILE --icons DIR
# Output: <out>/Lighthouse-<version>-<arch>.AppImage (+ .zsync when zsyncmake is installed), <out>/AppDir.
set -eu
here="$(dirname "$(readlink -f "$0")")"
while [ $# -gt 0 ]; do
    case "$1" in
        --app-image) APP_IMAGE="$2" ;; --metainfo) METAINFO="$2" ;; --version) VERSION="$2" ;; --arch) ARCH="$2" ;;
        --out) OUT="$2" ;; --appimagetool) TOOL="$2" ;; --icons) ICONS="$2" ;;
        *) echo "unknown option $1" >&2; exit 2 ;;
    esac
    shift 2
done
: "${APP_IMAGE:?}" "${METAINFO:?}" "${VERSION:?}" "${ARCH:?}" "${OUT:?}" "${TOOL:?}" "${ICONS:?}"

APPDIR="$OUT/AppDir"
rm -rf "$APPDIR"
mkdir -p "$APPDIR/usr/lib" "$APPDIR/usr/share/metainfo" "$OUT"
cp -a "$APP_IMAGE" "$APPDIR/usr/lib/lighthouse"
cp "$here/AppRun" "$APPDIR/AppRun"; chmod 755 "$APPDIR/AppRun"
cp "$here/lighthouse-ce.desktop" "$APPDIR/lighthouse-ce.desktop"
cp "$METAINFO" "$APPDIR/usr/share/metainfo/io.github.alfu32.lighthouse.appdata.xml"
for n in 16 24 32 48 64 128 256 512; do
    mkdir -p "$APPDIR/usr/share/icons/hicolor/${n}x${n}/apps"
    cp "$ICONS/lighthouse-$n.png" "$APPDIR/usr/share/icons/hicolor/${n}x${n}/apps/lighthouse-ce.png"
done
cp "$ICONS/lighthouse-256.png" "$APPDIR/lighthouse-ce.png"
ln -sf lighthouse-ce.png "$APPDIR/.DirIcon"

echo "== validating metadata"
if command -v desktop-file-validate >/dev/null 2>&1; then desktop-file-validate "$APPDIR/lighthouse-ce.desktop"; echo "desktop-file-validate: ok"
else echo "desktop-file-validate not installed: skipped"; fi
if command -v appstreamcli >/dev/null 2>&1; then
    # --no-net: the screenshot URLs only exist online. The licence placeholder produces a pedantic note, not an error.
    appstreamcli validate --no-net "$APPDIR/usr/share/metainfo/io.github.alfu32.lighthouse.appdata.xml"
else echo "appstreamcli not installed: skipped"; fi

echo "== appimagetool"
# the type-2 runtime needs libfuse2 to run an AppImage; CI has no FUSE, so the tool is run extracted
UPDATE="gh-releases-zsync|alfu32|lighthouse|latest|Lighthouse-*-$ARCH.AppImage.zsync"
FILE="Lighthouse-$VERSION-$ARCH.AppImage"
RUNTIME="$(dirname "$TOOL")/runtime-$ARCH"
[ -f "$RUNTIME" ] || { echo "pinned runtime $RUNTIME missing (run fetch-appimagetool.sh)" >&2; exit 1; }
( cd "$OUT" && ARCH="$ARCH" "$TOOL" --appimage-extract-and-run --runtime-file "$RUNTIME" -u "$UPDATE" "AppDir" "$FILE" )
ls -l "$OUT"
