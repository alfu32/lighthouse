#!/bin/sh
# Downloads the PINNED appimagetool release and type2 runtime into <dir> and checks it against appimagetool.sha256; prints the path of the executable.
# usage: fetch-appimagetool.sh <dir> [x86_64|aarch64]
set -eu
VERSION=1.9.1
RUNTIME_VERSION=20251108
dir="$1"; arch="${2:-$(uname -m)}"
here="$(dirname "$(readlink -f "$0")")"
fetch() {  # <file name> <url>
    if [ ! -f "$dir/$1" ]; then
        curl -fsSL -o "$dir/$1.part" "$2"
        mv "$dir/$1.part" "$dir/$1"
    fi
    want="$(grep -v '^#' "$here/appimagetool.sha256" | grep " $1\$" | cut -d' ' -f1)"
    have="$(sha256sum "$dir/$1" | cut -d' ' -f1)"
    if [ -z "$want" ] || [ "$want" != "$have" ]; then
        echo "checksum mismatch for $1: expected '$want', got '$have'" >&2
        rm -f "$dir/$1"
        exit 1
    fi
}
fetch "appimagetool-$arch.AppImage" "https://github.com/AppImage/appimagetool/releases/download/$VERSION/appimagetool-$arch.AppImage"
fetch "runtime-$arch" "https://github.com/AppImage/type2-runtime/releases/download/$RUNTIME_VERSION/runtime-$arch"
chmod +x "$dir/appimagetool-$arch.AppImage"
# the runtime file sits next to the tool as runtime-<arch>
echo "$dir/appimagetool-$arch.AppImage"
