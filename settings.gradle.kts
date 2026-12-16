pluginManagement {
    repositories {
        google()
        // Google's Maven Central mirror avoids HTTP 429 rate-limiting on shared GitHub-hosted runner IPs
        // (run 46897178436 failed resolving Robolectric nativeruntime-dist-compat from repo.maven.apache.org).
        // Keep mavenCentral() right after it as fallback for artifacts not yet synced to the mirror.
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        // The patched sherpa-onnx AAR. scripts/setup.sh installs it here; native/m2/README.md explains how.
        // exclusiveContent ensures Gradle never queries remote repositories (e.g. mavenCentral) for
        // org.zirmeto.native, avoiding transient HTTP 429 failures on local-only artifacts (D-1249).
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("native/m2")
                }
            }
            filter {
                includeGroup("org.zirmeto.native")
            }
        }
    }
}
rootProject.name = "ZirmetoAndroid"
// Static checks (:detekt) run on the root project over explicit source paths in build.gradle.kts;
// skipping subproject inclusion avoids configuring AGP or touching the Android SDK/NDK.
val staticChecksOnly = providers.gradleProperty("zirmetoStaticChecksOnly")
    .map { it.toBooleanStrict() }
    .getOrElse(false)
if (!staticChecksOnly) {
    include(":core")
    include(":app-logic")
    include(":data")
    include(":engine")
    include(":llama")
    include(":ui")
    include(":app")
    // Device experiments and calibration (com.android.test, instruments :app). Not part of ciTest.
    include(":bench")
    // Generates app/src/main/baseline-prof.txt on a device (com.android.test, scripts/baseline-profile.sh). Not part of ciTest.
    include(":baselineprofile")
}
