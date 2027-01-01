# LAMI official logo
The user-approved geometric LAMI wordmark is the single source of truth: `lami.svg`.
Theme lavender is `#D0BCFF`, the background is `#000000`. Preserve its paths and
proportions; do not substitute a separate small-size design. The monochrome SVG
reuses the same paths for system-controlled tinting; it has no filled background.

Android resource mappings:
- `drawable/logo.xml`: full master, including black background.
- `ic_launcher_foreground_inset70.xml` and legacy foreground: same paths on a
  transparent layer, centered at 60% scale in the Android 108dp adaptive layer.
  The maximum corner distance is below the 33dp safe radius, preserving all
  glyphs under the standard adaptive mask. The system clips the black background.
- API 33+ themed launcher icon: the same inset paths in white for system tinting.
- Notification small icon: the same paths without adaptive padding, color
  controlled by Android. This is not a separate logo.
- Legacy 48/72/96/144/192px WebP icons: lossless rasterizations. Round variants
  change only the background mask. The 512px Play Store PNG is a direct render.
- Existing mascot/sprite assets and app theme colors are unchanged.

SVG path geometry and adaptive resource contracts are checked by
`python3 scripts/tests/test_lami_brand_assets.py`. When changing the master,
render SVG at the exact density sizes (do not scale a previous WebP), encode
WebP losslessly, and synchronize the vector paths before running the checks.
