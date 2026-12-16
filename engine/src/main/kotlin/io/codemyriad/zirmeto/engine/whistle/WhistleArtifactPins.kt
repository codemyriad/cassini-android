package io.codemyriad.zirmeto.engine.whistle

/** Independent of the generated APK manifest. Refuse even a self-consistent replacement before neural load. */
internal object WhistleArtifactPins {
    const val WEIGHTS = "libzirmeto_whistle_weights.so"
    const val MODEL_OFFSET = 16384L
    const val VAD_OFFSET = 16941056L
    private val hashes = mapOf(
        "libzirmeto_needle.so" to setOf(
            "6ac60cc2e36df5c8845edc1aec4748edb7b59359cf5f8793a9670f60997dbc87",
            "3ce7ee0100d9bf8e824d3b0e05322ce9db3b69e5948ab901e8dd3610cd14b88d",
        ),
        "libzirmeto_whistle_ort.so" to setOf("e40f09d07dc53726b8bfbf48a7907673b8f86718a057655a62790a39874a7302"),
        WEIGHTS to setOf("9c7882f886dd1ddc1ff81424e8c0d83e9766aa721f623bc1586a49d5b28d94eb"),
    )

    fun requireHash(name: String, actual: String) {
        check(actual in hashes.getValue(name)) { "Whistle runtime pin mismatch" }
    }
}
