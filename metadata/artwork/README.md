# Google Play artwork

The default Play listing uses British English. Use the title, short description, full description and numbered phone screenshots from each locale. The shared icon and feature graphic are in `metadata/en-US/images` for all languages. The shots show a sample conversation in English with localized controls. Review them against the release build before submission. Verify that the public Android privacy page matches the shipped policy.

## Phone gallery

D-1322 calls for transcript, recording, search, speaker naming and export or privacy. The last image shows the actual backup choices. The gallery uses the app's Android Compose screens, Roborazzi and synthetic examples. It contains no customer recordings. The test template is opt-in so normal screenshot checks and release APKs stay unchanged.

From the repo root, after the [Android setup](../../docs/development.md), run this in a clean disposable checkout with JDK 17. Check the five 1080 × 1920 images per locale for clipping and legibility.

```bash
set -eu
src=ui/src/test/kotlin/io/codemyriad/zirmeto/ui/screens/PlayListingTest.kt
test ! -e "$src"
cp metadata/artwork/PlayListingTest.kt.template "$src"
trap 'unlink "$src"' EXIT
scripts/heavy-lock.sh ./gradlew :ui:recordRoborazziDebug --tests '*PlayListingTest'
for lang in en-GB en-US fr-FR pt-BR; do
    mv ui/src/test/screenshots/play-"$lang"/{1..5}.png metadata/"$lang"/images/phoneScreenshots/
done
```

## Shared artwork

Use Inkscape with Lato Heavy installed. The launcher source includes the adaptive icon bleed. Export its central 72 dp on the approved warm background for the full square Play icon. Google applies the mask. The waveform in the banner is decorative.

```bash
inkscape scripts/launcher-mark.svg --export-area=18:18:90:90 --export-width=512 --export-height=512 --export-background='#110C08' --export-background-opacity=1 --export-filename=metadata/en-US/images/icon.png
inkscape metadata/artwork/featureGraphic.svg --export-png-color-mode=RGB_8 --export-filename=metadata/en-US/images/featureGraphic.png
```
