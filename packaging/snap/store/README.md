# Snap Store listing

Material for https://snapcraft.io/lighthouse-ce. None of it goes into the snap itself (`prepare-snap.sh` copies only what it names).

| What | Where | How it reaches the Store |
|---|---|---|
| Title, summary, description | `../snap/snapcraft.yaml` | first upload; later `snapcraft upload-metadata <file>.snap --force` |
| Icon (512 x 512) | `icon.png` (from `icon.svg`) | Listing page |
| Banner (1920 x 640) | `banner.png` (from `banner.svg`) | Listing page |
| Screenshots, in number order (at most 5) | `screenshots/` | Listing page |

Listing page settings:

- Category: Development
- Website, source code: https://github.com/alfu32/lighthouse
- Privacy policy: https://github.com/alfu32/lighthouse/blob/main/PRIVACY.md
- Contact, issues: https://github.com/alfu32/lighthouse/issues

Settings page: visibility public (the name was registered as private).

The screenshots are 1920x1080, the first five of `packaging/msstore/listing/` (rendered by `packaging/msstore/build-listing.py`); copy them again when those change.

To render `banner.png` after editing the SVG (same for the icon with `512,512`):

```
google-chrome --headless=new --hide-scrollbars --force-device-scale-factor=1 --default-background-color=00000000 \
  --window-size=1920,640 --screenshot="$PWD/banner.png" "file://$PWD/banner.svg"
```
