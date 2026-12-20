#!/bin/sh
# Builds the snapcraft project directory: a copy of packaging/snap with the jpackage app image as payload/lighthouse, snap-run, the
# icon, and the version. Then run `snapcraft pack` in <out> (CI: snapcore/action-build with path: <out>).
# usage: prepare-snap.sh --app-image DIR --icons DIR --version V --out DIR
set -eu
here="$(dirname "$(readlink -f "$0")")"
while [ $# -gt 0 ]; do
    case "$1" in
        --app-image) APP_IMAGE="$2" ;; --icons) ICONS="$2" ;; --version) VERSION="$2" ;; --out) OUT="$2" ;;
        *) echo "unknown option $1" >&2; exit 2 ;;
    esac
    shift 2
done
: "${APP_IMAGE:?}" "${ICONS:?}" "${VERSION:?}" "${OUT:?}"
rm -rf "$OUT"
mkdir -p "$OUT/snap/gui" "$OUT/payload/bin"
cp "$here/snap/snapcraft.yaml" "$OUT/snap/snapcraft.yaml"
cp "$here/snap/gui/lighthouse-ce.desktop" "$OUT/snap/gui/"
cp "$ICONS/lighthouse-256.png" "$OUT/snap/gui/lighthouse-ce.png"
cp -a "$APP_IMAGE" "$OUT/payload/lighthouse"
cp "$here/snap-run" "$OUT/payload/bin/snap-run"; chmod 755 "$OUT/payload/bin/snap-run"
sed -i "s/^version: .*/version: '$VERSION'/" "$OUT/snap/snapcraft.yaml"
# The Store takes `devel` snaps only in edge and beta: a plain version (no -alpha/-rc/-dev suffix) is `stable`.
case "$VERSION" in *-*) GRADE=devel ;; *) GRADE=stable ;; esac
sed -i "s/^grade: .*/grade: $GRADE/" "$OUT/snap/snapcraft.yaml"
grep -nE '^(version|grade):' "$OUT/snap/snapcraft.yaml"
