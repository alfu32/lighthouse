# Microsoft Store listing (Store ID 9PJMGHPS7DM2, app name `lighthouse-ce`)

Upload the folder **`listing/`**: Partner Center > the app > Store listing > en-us > *Import listing* (the CSV and the images, which are flat in the same folder: Partner Center resolves bare file names, not sub-folders).

| In `listing/` | What |
|---|---|
| `listingData-9PJMGHPS7DM2.csv` | Partner Center's own dump, with the default and en-us columns filled (same values): title, description, release notes, 9 features, 7 search terms, requirements, copyright, 8 screenshot captions and the image paths |
| `01-..08-*.png` | Eight desktop screenshots, 1920 x 1080, the app window at its real size on a branded background |
| `StoreLogo300x300.png`, `1080x1080`, `720x1080` | Logos (square ones are the icon full-bleed; 720 x 1080 is the poster) |
| `PromoImage1920x1080.png` | Promotional art |
| `OptionalPromo1000x800.png` | Optional promotional image |

Other files: `listingData.template.csv` is the untouched dump from Partner Center (the input); `build-listing.py` regenerates `listing/` from it
(`python3 -I packaging/msstore/build-listing.py`, needs `google-chrome`). Edit the texts at the top of the script, not the CSV.

Not in the CSV, set in the submission itself: pricing and availability, age rating, properties (category *Developer tools*), the privacy policy URL
<https://github.com/alfu32/lighthouse/blob/main/PRIVACY.md>, support contact <https://github.com/alfu32/lighthouse/issues>, website
<https://github.com/alfu32/lighthouse>, certification notes, and the `.msixbundle` (from the GitHub release).

Left empty on purpose: Xbox, HoloLens, Surface Hub and mobile art, trailers, `AdditionalLicenseTerms` (the standard Store terms apply; the repository has no
licence file), and the Windows 10 logo overrides.

Check before submitting: the "4 GB of memory" recommended requirement is an estimate, not a measurement; the description ends with "preview software"
(drop that sentence if 0.1.x should not be presented that way); the screenshots show a `0.1.0-dev` version label in the app window.

The first import of the full file failed without a reason; the text-only CSV (`listing-text-only/`) imported fine, which pointed at the image paths, so the images are now
flat beside the CSV. If the full file is still refused, import the text-only CSV and add the images by hand from `listing/`.

The listing form has no slots for `PromoImage2400x1200`, `OptionalPromo358x358`, `OptionalPromo414x180` or the Xbox art, and the importer refused a file that filled them:
those fields stay empty.
