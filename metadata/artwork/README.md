# Google Play artwork

The default listing uses British English. Use the shared icon and feature graphic in `metadata/en-US/images` for all languages. Store copy is available for en-GB, en-US, fr-FR and pt-BR. The gallery also covers es-ES, it-IT and pt-PT. Screens use localized controls and a synthetic conversation in the listing language. No customer data is included.

## Screenshots

Upload files 1–5 in order from each folder in `metadata/<locale>/images`. They show playback with a transcript, recording, search, transcription models and backup choices. Keep all three foldable shapes together in one gallery.

| Play field | Directory | Captured pixels |
| --- | --- | --- |
| Phone | phoneScreenshots | 1080 × 1920 |
| 7-inch tablet | sevenInchScreenshots | 1206 × 2144 |
| 10-inch tablet | tenInchScreenshots | 2880 × 1620 |
| Foldable | foldableScreenshots | Square inner 1600 × 1600, cover 1200 × 1920, wide inner 1920 × 1440 |

The opt-in renderer uses the app's Android Compose screens with Roborazzi and a separate configuration for each display. From a clean disposable checkout with [Android setup](../../docs/development.md), JDK 17 and Python 3.10+, run:

```bash
python3 metadata/artwork/render.py
```

Check the output for clipping and legibility against the release build before submission. Verify the public Android privacy page matches the shipped policy. See [Google Play preview asset guidance](https://support.google.com/googleplay/android-developer/answer/9866151).

## Shared artwork

Use Inkscape with Lato Heavy installed. The launcher source includes the adaptive icon bleed. Export its central 72 dp on the approved warm background for the full square Play icon. Google applies the mask. The waveform in the banner is decorative.

```bash
inkscape scripts/launcher-mark.svg --export-area=18:18:90:90 --export-width=512 --export-height=512 --export-background='#110C08' --export-background-opacity=1 --export-filename=metadata/en-US/images/icon.png
inkscape metadata/artwork/featureGraphic.svg --export-png-color-mode=RGB_8 --export-filename=metadata/en-US/images/featureGraphic.png
```
