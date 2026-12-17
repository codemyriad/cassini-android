"""Generate opt-in Roborazzi tests for the Play galleries, then install the PNGs."""
from pathlib import Path
import shutil
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
ART = ROOT / "metadata/artwork"
UI = ROOT / "ui/src/test"
SOURCE = UI / "kotlin/io/codemyriad/zirmeto/ui/screens/PlayListingTest.kt"
LANGS = ("en-GB", "en-US", "es-ES", "fr-FR", "it-IT", "pt-BR", "pt-PT")
SCENES = ("transcript", "recording", "search", "transcription", "privacy")
PROFILES = {
    "phoneScreenshots": ["w468dp-h832dp-port-xxhdpi"] * 5,
    "sevenInchScreenshots": ["w603dp-h1072dp-port-xhdpi"] * 5,
    "tenInchScreenshots": ["w1440dp-h810dp-land-xhdpi"] * 5,
    "foldableScreenshots": [
        "w800dp-h800dp-port-xhdpi",
        "w400dp-h640dp-port-xxhdpi",
        "w960dp-h720dp-land-xhdpi",
        "w800dp-h800dp-port-xhdpi",
        "w960dp-h720dp-land-xhdpi",
    ],
}


def generate():
    yield (ART / "PlayListingTest.kt.template").read_text().rstrip()
    for lang in LANGS:
        qualifier = lang.replace("-", "-r")
        for gallery, profiles in PROFILES.items():
            name = lang.replace("-", "") + gallery
            yield f'\nclass {name}PlayListingTest : PlayListingTest("{lang}", "{gallery}") {{'
            for scene, profile in zip(SCENES, profiles, strict=True):
                yield f'    @Test @Config(qualifiers = "{qualifier}-{profile}")'
                yield f'    fun capture{scene.capitalize()}() = {scene}()'
            yield "}"


def main():
    xml = ET.parse(ROOT / "app/src/main/res/xml/locales_config.xml")
    locales = {e.attrib["{http://schemas.android.com/apk/res/android}name"] for e in xml.findall("locale")}
    if {lang if lang.startswith("pt-") else lang[:2] for lang in LANGS} != locales:
        raise ValueError("Update Play locales to match locales_config.xml")
    with SOURCE.open("x") as f:
        print(*generate(), sep="\n", file=f)
    try:
        subprocess.run(["scripts/heavy-lock.sh", "./gradlew", ":ui:recordRoborazziDebug",
                        "--tests", "*PlayListingTest"], cwd=ROOT, check=True)
    finally:
        SOURCE.unlink()
    for lang in LANGS:
        for gallery in PROFILES:
            dest = ROOT / "metadata" / lang / "images" / gallery
            dest.mkdir(parents=True, exist_ok=True)
            for i in range(1, len(SCENES) + 1):
                shutil.move(UI / f"screenshots/play-{lang}/{gallery}/{i}.png", dest / f"{i}.png")


if __name__ == "__main__":
    main()
