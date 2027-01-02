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

## LAMI Origin (heritage logo)

The preceding logo is preserved without redrawing as `lami-origin.svg`,
`lami-origin-monochrome.svg`, and `lami-origin-playstore.png` from commit
`c3375b40e9eca14d041afc120d4138fc429798aa`. Its original Android foreground,
legacy rasters, lavender background and themed variant are stored under
`ic_launcher_origin*`. The API 26 resource omits the API 33 monochrome element.
The official SVG, Play Store graphic and fixed application identity remain unchanged.
Settings → 表示設定 → アプリアイコン selects LAMI (default) or LAMI Origin.
The two stable launcher aliases target the same always-enabled MainActivity.
Android's API 33+ atomic component update persists the exclusive selection;
there is no second app preference. Existing home-screen shortcuts may need to
be re-added after migration or switching, depending on the launcher.

## Notification branding

The currently selected launcher alias also determines all LAMI-authored notification
small icons, including voice standby, Bluetooth/USB, DSP pairing, timers/reminders,
screen sharing and HTML execution, and the debug-only diagnostic/benchmark services. Android applies the system tint to the selected
24dp transparent monochrome vector. The official asset is `ic_notification_lami.xml`;
Origin reuses the exact archived monochrome paths in `ic_notification_lami_origin.xml`
without the adaptive inset. The selection does not modify notification action
symbols, Android system-generated notifications, or the manifest application icon
that Android may show in app information or other system-owned surfaces.

Already posted LAMI notifications are updated in place (same tag/id, channel,
content, intents and actions) without replaying an alert or extending the original
expiry. An actively ringing (FLAG_INSISTENT) timer is deliberately left alone
until its normal completion; subsequent notifications immediately use the selected
logo. The app does not start/stop foreground services to refresh their icons.
