package io.codemyriad.zirmeto.core.models

enum class TranscriptStyle(val wire: String) {
    CLEAN("clean"),
    VERBATIM("verbatim"),
    ;

    // Only the queue row (including its Trash copy) carries this suffix. The model pin stays unchanged.
    val jobIdentity: String get() = "${SpeechModel.COHERE_NANO.identity};style=$wire"

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.wire == value }

        fun fromJob(identity: String): TranscriptStyle? = entries.firstOrNull { it.jobIdentity == identity }
    }
}
