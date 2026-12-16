package io.codemyriad.zirmeto.core.llm

import io.codemyriad.zirmeto.core.format.Word
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale

/** D-1528 cold start. Structured words exclude synthetic labels and timestamps by construction. */
object RecurringTitle {
    private const val MAX_WORD = 40
    private const val MIN_WORD = 3
    private const val PERCENT = 100L
    private const val MIN_STOP_PERCENT = 40L
    private const val SEGMENT = """(?:\p{L}\p{M}*+)++"""
    private val tokens = Regex("""$SEGMENT(?:[-'’]$SEGMENT)*+|[^\p{Zs}\t]""")
    private val article =
        Regex("""^(?:l|d|all|dall|dell|nell|sull|c|un|quest|quell|anch|cos|com)['’]""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("""[\s\p{Z}]+""")

    // Combined EN and IT lists from zirmeto-ux 1f37546 vectors/titles/stop.json.
    private val filler = """
        a an the and or but so for on of in at to by from with it this that these those about i we they he she you our
        your my their us is was were be are am have has had do did can may could will would should need want not now
        just today yes no yeah okay ok hello hi thanks thank um uh like really going discuss discussed talking talk
        meeting call sync agreed agree decide decided approve approved reject rejected confirm confirmed cancel
        cancelled canceled chose voted signed committed me mine myself yours yourself yourselves him his himself her
        hers herself its itself ours ourselves them theirs themselves who whom whose which what when where why how
        here there then if as than because while though although until unless since whether nor either neither both
        each every any some all more most much many few other another only same such too very also even still already
        again ever never always sometimes into out up down over under off through before after between during around
        against without across above below beyond near away back further once yet well quite rather been being having
        does doing done might must shall cannot ought let lets think thinking thought know knows mean means see saw
        say says said saying tell told guess suppose feel believe understand remember sorry please sure right actually
        basically probably maybe perhaps exactly obviously definitely simply pretty kind sort something anything
        nothing everything someone anyone everyone somebody anybody everybody nobody else go goes gone went get gets
        got getting make makes made making take taking look looking come coming give put try trying use using way
        thing things good great fine cool nice alright yep yup oh ah hmm mhm umm uhm er hey bye gonna wanna one two
        own don doesn isn won didn wasn wouldn shouldn couldn aren haven hasn weren hadn ain il la lo gli le un una
        uno e o ma per su di da con tra fra che al alla del della dei delle degli nel nella sul sulla questo questa io
        noi voi loro nostro nostra è sono era siamo abbiamo hanno ha si sì non anche quindi allora oggi ciao grazie
        bene cioè facciamo possiamo dobbiamo parliamo parlare riunione chiamata deciso decisa decidiamo approvato
        approvata approviamo confermato confermata scelto scelta rifiutato annullato allo ai agli alle dal dallo dalla
        dai dagli dalle dello nei negli nelle nello sullo sui sugli sulle col coi ed od oppure però perché perchè
        perche se quando mentre dove chi cui cosa quale quali quanto quanta quanti quante mai senza ancora già gia poi
        prima dopo sempre solo più piu meno molto molta molti molte tanto tanta tanti tante poco poca pochi poche
        tutto tutti tutta tutte ogni qualche qualcosa qualcuno niente nessuno nulla altro altra altri altre stesso
        stessa stessi stesse questi queste quello quella quelli quelle quel quei quegli qui qua lì là ci ne mi ti vi
        te tu lui lei mio mia miei mie tuo tua tuoi tue suo sua suoi sue nostri nostre vostro vostra vostri vostre
        così cosi pure proprio infatti invece comunque sei siete ero erano stato stata stati state essere sia siano
        sarà sarebbe ho hai avete avere aveva fare fa fai fanno fatto posso può puoi potete possono devo deve dire
        dico dici dice detto diciamo penso credo sembra sai sa sappiamo vedere vediamo visto andare va vai andiamo
        voglio vuole vogliamo serve bisogna capire capito tipo magari insomma ecco praticamente veramente certo giusto
        esatto beh eh boh mh dunque vabbè vabbé vabbene adesso sto stai sta stiamo stanno vado faccio dell nell dall
        sull
    """.trimIndent().split(spaces).toSet()

    private data class Topic(val first: String, val second: String, val spelling: String, var count: Int = 0)

    fun topics(words: List<Word>, language: String, background: Set<String> = emptySet()): String? {
        val primary = language.trim().substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)
        val unknown = primary.isEmpty() || primary == "und"
        if (!unknown && primary != "en" && primary != "it") return null
        val counter = Counter()
        var speaker: String? = null
        for (word in words) {
            if (speaker != word.speaker) counter.boundary()
            speaker = word.speaker
            if (speaker in background || word.endMs <= word.startMs) {
                counter.boundary()
            } else {
                counter.scan(word.text)
            }
        }
        return if (unknown && !counter.hasEnoughStopWords()) null else counter.title()
    }

    fun fallback(room: String?, day: LocalDate?): String? =
        listOfNotNull(room?.trim()?.replace(spaces, " ")?.ifEmpty { null }, day?.toString())
            .joinToString(" · ").ifEmpty { null }

    private class Counter {
        private val counts = linkedMapOf<Pair<String, String>, Topic>()
        private var previous: String? = null

        private var total = 0L
        private var hits = 0L

        fun boundary() {
            previous = null
        }

        fun hasEnoughStopWords() = total > 0 && PERCENT * hits >= MIN_STOP_PERCENT * total

        fun scan(text: String) {
            for (match in tokens.findAll(Normalizer.normalize(text, Normalizer.Form.NFC))) {
                val token = match.value
                if (Character.isLetter(token.codePointAt(0))) accept(token) else boundary()
            }
        }

        private fun accept(token: String) {
            // Language evidence counts spoken words before elision and eligibility filtering.
            total++
            val rawKey = token.lowercase(Locale.ROOT)
            if (token != "AI" && rawKey in filler) hits++
            val word = article.replaceFirst(token, "")
            if (word != token) boundary()
            val key = if (word == token) rawKey else word.lowercase(Locale.ROOT)
            if (!eligible(word, key)) return boundary()
            previous?.let { last ->
                val first = last.lowercase(Locale.ROOT)
                if (first != key) counts.getOrPut(first to key) { Topic(first, key, "$last $word") }.count++
            }
            previous = word
        }

        private fun eligible(word: String, key: String): Boolean {
            val length = word.codePointCount(0, word.length)
            return length <= MAX_WORD && '\'' !in word && '’' !in word &&
                (length >= MIN_WORD || word.all { it.isUpperCase() }) && (word == "AI" || key !in filler)
        }

        fun title(): String? {
            // Linked iteration breaks equal-frequency ties by first occurrence, without sorting.
            val recurring = counts.values.asSequence().filter { it.count >= 2 }
            val best = recurring.maxByOrNull { it.count } ?: return null
            val used = setOf(best.first, best.second)
            val second = recurring.filter { it.first !in used && it.second !in used }.maxByOrNull { it.count }
            return listOfNotNull(best.spelling, second?.spelling).joinToString(" · ")
        }
    }
}
