# Launcher icon

`gen.py` draws the icon (retro CRT with a green-phosphor "BBS" screen) once and
writes it as Android vector drawables plus an SVG preview:

    python3 tools/icon/gen.py /tmp/icon
    cp /tmp/icon/ic_launcher_*.xml app/src/main/res/drawable/

`icon_full.svg` can be turned into a PNG (e.g. `rsvg-convert -w 512 icon_full.svg -o icon.png`)
for the Play Store or the README (`docs/icon.png`).
