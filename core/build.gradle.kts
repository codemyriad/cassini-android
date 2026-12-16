import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The verbatim engine as plain Kotlin/JVM: no android.*, no sherpa-onnx, no coroutines.
// `./gradlew --configure-on-demand :core:test` needs only a JDK and the third_party/zirmeto-format submodule: no
// Android SDK, NDK, native AAR, libopus source or device. Without --configure-on-demand Gradle also configures :app
// and :engine, which needs the Android SDK and its NDK (docs/development.md).
plugins {
    // FakeRecorder and CwxReader (src/testFixtures) serve the :core tests and the recorder sync tests of :app.
    `java-test-fixtures`
    alias(libs.plugins.kotlin.jvm)
    // Lets :app's lint (checkDependencies) analyze this module too.
    alias(libs.plugins.android.lint)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

lint {
    warningsAsErrors = true
    abortOnError = true
    lintConfig = file("lint.xml")
}

dependencies {
    // Android provides org.json at runtime and :app packages the zstd-jni AAR; the JVM tests add the jars.
    compileOnly(libs.org.json)
    compileOnly(libs.zstd.jni)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.zstd.jni)
}

// The published conformance vectors come from the third_party/zirmeto-format submodule and are required:
// a missing checkout fails the tests instead of skipping them. -PzirmetoConformanceDir overrides the location.
val conformanceDirectory: String = providers.gradleProperty("zirmetoConformanceDir")
    .getOrElse(rootDir.resolve("third_party/zirmeto-format/spec/conformance").absolutePath)
// DefaultLabelsTest compares the placeholder prefixes with the :ui string resources (ui_speaker_label).
val appResources: File = rootDir.resolve("ui/src/main/res")
// SpeakerBudgetTest compares the diarizer state cap with the bound the pinned JNI patch enforces.
val diarizationPatch: File = rootDir.resolve("scripts/streaming-diarization.patch")
// ModelCatalogTest compares the model list of the CI models workflow with the catalog.
val ciModels: File = rootDir.resolve("scripts/ci-models.json")
// ImportTypesTest compares ImportTypes with the vendored zirmeto-ux import-types contract and its pin.
val uxVendor: File = rootDir.resolve("third_party/zirmeto-ux")
val importTypes: File = uxVendor.resolve("contract/import-types.json")
val headStartModeVectors: File = uxVendor.resolve("vectors/head-start/transcription-mode-vectors.json")
val headStartPrefixVectors: File = uxVendor.resolve("vectors/head-start/mobile-prefix-checkpoint-vectors.json")
val uxPin: File = uxVendor.resolve("UPSTREAM.json")
// TranscriptionParityVectorTest and CohereFinalTest read the D-1353 cross-app transcription parity vectors (D-1357).
val transcriptionParityVectors: File = uxVendor.resolve("vectors/transcription-parity")
// SemanticSearchVectorTest reads the D119 semantic passage search vectors (D-1382).
val semanticSearchVectors: File = uxVendor.resolve("vectors/semantic-search/cases.json")
// LocalLlmTiersTest checks the D-1461 local LLM tier catalog and contract against their pins; the catalog itself is
// bundled verbatim as a resource for LocalLlmTiers.bundled() (never edited here: update zirmeto-ux and re-pin).
val localLlmTiers: File = uxVendor.resolve("contract/local-llm-tiers.json")
val localLlmContract: File = uxVendor.resolve("contract/LOCAL-LLM-TIERS.md")
tasks.processResources {
    from(localLlmTiers) { into("io/codemyriad/zirmeto/core/llm") }
}
// StartedAtVectorsTest reads the D112 Set date and time round-trip vectors (D-1171).
val roundTripVectors: List<File> = listOf("identity-legacy", "identity-zirmeto", "identity-edited").map { name ->
    uxVendor.resolve("vectors/library-vectors/round-trip/$name.opus")
} + listOf("user-started-at", "legacy-import-time-date").flatMap { name ->
    listOf("opus", "expected.json").map { uxVendor.resolve("vectors/library-vectors/round-trip/$name.$it") }
}

tasks.test {
    jvmArgumentProviders.add(
        CoreTestData(
            conformance = fileTree(conformanceDirectory),
            resources = fileTree(appResources) { include("values*/strings.xml") },
            scripts = files(
                diarizationPatch,
                ciModels,
                importTypes,
                headStartModeVectors,
                headStartPrefixVectors,
                uxPin,
                roundTripVectors,
                fileTree(transcriptionParityVectors),
                semanticSearchVectors,
                localLlmTiers,
                localLlmContract,
            ),
            properties = mapOf(
                "zirmeto.conformance" to conformanceDirectory,
                "zirmeto.appResources" to appResources.absolutePath,
                "zirmeto.diarizationPatch" to diarizationPatch.absolutePath,
                "zirmeto.ciModels" to ciModels.absolutePath,
                "zirmeto.uxVendor" to uxVendor.absolutePath,
            ),
        ),
    )
}

/**
 * Passes the test data directories as system properties and declares their files as task inputs, relative to each
 * directory, so a changed submodule pin or a missing checkout re-runs (and fails) the tests instead of leaving them
 * up to date, and absolute paths stay out of the build cache key.
 */
class CoreTestData(
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) val conformance: FileTree,
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) val resources: FileTree,
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) val scripts: FileCollection,
    @get:Internal val properties: Map<String, String>,
) : CommandLineArgumentProvider {
    override fun asArguments() = properties.map { (name, value) -> "-D$name=$value" }
}

// External public speech stays out of commits. This explicit task fails on missing/corrupt fixtures.
tasks.test { exclude("**/WhistleFirConformanceTest.class") }
tasks.register<Test>("whistleFirConformance") {
    group = "verification"
    description = "Verify Whistle FIR and VAD-input hashes against the frozen desktop vectors."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("**/WhistleFirConformanceTest.class")
    val directory = providers.gradleProperty("zirmetoWhistleVectorsDir").getOrElse("")
    val vectors = if (directory.isEmpty()) {
        files()
    } else {
        files(
            fileTree(directory) {
                include("whistle/pipeline-input-48k.wav", "dc/dc-quiet-jfk-v1.wav", "dc/dc-quiet-jfk-v1-control.wav")
            },
        )
    }
    jvmArgumentProviders.add(WhistleFirData(vectors, directory))
}

class WhistleFirData(
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) val vectors: FileCollection,
    @get:Input val directory: String,
) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-Dzirmeto.whistleVectors=$directory")
}
