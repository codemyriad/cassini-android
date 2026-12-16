package io.codemyriad.zirmeto.core.llm

/** Stopwords, language markers and generic title vocabulary of `cassini-summary-llm` `bin/fast_title.py`, verbatim. */
internal object Stopwords {
    /** Per-language stopwords. */
    private val STOP_TEXT = mapOf(
        "en" to (
            "the a an and or but if of to in on at for with from by as is are was were be been being it its this " +
                "that these those i you he she we they me him her us them my your our their what which who whom when " +
                "where why how all any both each few more most other some such no nor not only own same so than too " +
                "very can will just do does did done have has had having would should could shall may might must " +
                "about above after again against below between into through during before under over up down out off " +
                "then once here there yeah yes okay ok right like know think mean really well um uh oh so just going " +
                "get got gonna wanna kind sort thing things actually also maybe sure thanks thank let lets let's one " +
                "two now see say said because still even much"
            ),
        "it" to (
            "il lo la i gli le un uno una e ed o ma se di a da in con su per tra fra del dello della dei degli " +
                "delle al allo alla ai agli alle dal dallo dalla dai dagli dalle nel nello nella nei negli nelle sul " +
                "sullo sulla sui sugli sulle che chi cui non più come anche ci si mi ti vi ne io tu lui lei noi voi " +
                "loro mio tuo suo nostro vostro è sono era erano essere ho hai ha abbiamo avete hanno questo questa " +
                "questi queste quello quella quelli quelle cosa perché quindi allora però poi già ancora molto tutto " +
                "tutti sì no ok okay bene va vabbè cioè tipo praticamente dunque comunque proprio fare fatto detto " +
                "dire c'è"
            ),
        "fr" to (
            "le la les un une des et ou mais si de du d à au aux en dans sur pour par avec sans sous chez que qui " +
                "quoi dont où ne pas plus ce cet cette ces il elle on nous vous ils elles je tu me te se mon ton son " +
                "notre votre leur est sont était être ai as a avons avez ont fait faire dit dire très bien donc alors " +
                "aussi encore tout tous toute toutes oui non voilà ça c'est d'accord euh ben bon enfin comme parce " +
                "quand même"
            ),
        "de" to (
            "der die das den dem des ein eine einer einem einen und oder aber wenn von zu in im an am auf für mit " +
                "aus bei nach über unter vor durch um ist sind war waren sein bin bist hat haben habe hast wird " +
                "werden wurde nicht kein keine auch noch schon nur sehr so wie was wer wo warum ich du er sie es wir " +
                "ihr mich mir dich dir uns euch sich mein dein unser euer dass ja nein okay also halt mal genau eben " +
                "doch denn dann jetzt hier da gut"
            ),
        "es" to (
            "el la los las un una unos unas y o pero si de del a al en con sin sobre para por entre que quien " +
                "cual cuando donde como no más muy también ya todo todos toda todas este esta estos estas ese esa " +
                "esos esas yo tú él ella nosotros vosotros ellos ellas me te se nos mi tu su nuestro es son era eran " +
                "ser estar está están hay he has ha hemos han hacer hecho decir dicho sí bueno vale pues entonces " +
                "porque aquí ahí eso esto"
            ),
        "pt" to (
            "o a os as um uma uns umas e ou mas se de do da dos das em no na nos nas ao aos à às com sem sobre " +
                "para por entre que quem qual quando onde como não mais muito também já tudo todos toda todas este " +
                "esta estes estas esse essa esses essas isso isto eu tu ele ela nós vós eles elas me te se nos meu " +
                "teu seu nosso é são era eram ser estar está estão há tenho tem temos têm fazer feito dizer dito sim " +
                "bom então porque aqui aí você vocês né tá"
            ),
    )

    /** Words that decide between languages; shared words ("de", "a", "que") do not. */
    private val MARKER_TEXT = mapOf(
        "en" to (
            "the and is are was with that this have you we they what which"
            ),
        "it" to (
            "il della che non sono gli delle anche perché questo abbiamo cioè allora però"
            ),
        "fr" to (
            "les des est une avec pour nous vous dans pas c'est être sont cette alors"
            ),
        "de" to (
            "der die das und ist nicht ich wir sie mit auch auf für eine dass haben"
            ),
        "es" to (
            "el los las y es una con para por pero está están hay también nosotros muy"
            ),
        "pt" to (
            "os não uma com para isso está você são também então muito nós já"
            ),
    )

    val BY_LANGUAGE: Map<String, Set<String>> = STOP_TEXT.mapValues { (_, words) -> words.split(' ').toSet() }
    val EVERY: Set<String> = BY_LANGUAGE.values.flatten().toSet()
    val MARKERS: Map<String, Set<String>> = MARKER_TEXT.mapValues { (_, words) -> words.split(' ').toSet() }
    val NAMES: Map<String, String> = mapOf(
        "en" to "English",
        "it" to "Italian",
        "fr" to "French",
        "de" to "German",
        "es" to "Spanish",
        "pt" to "Portuguese"
    )

    /** Words that carry no topic: a title made only of these, stopwords, numbers or speaker names is generic. */
    private const val GENERIC_TEXT =
        "meeting meetings meet call calls sync syncs synch catch catchup catch-up check check-in checkin " +
            "standup stand-up stand daily weekly biweekly bi-weekly monthly quarterly annual yearly morning " +
            "afternoon evening today tomorrow team teams summary recap notes minutes update updates status " +
            "discussion discussions review session sessions chat talk conversation briefing debrief kickoff " +
            "kick-off kick brainstorm brainstorming planning plan retro retrospective demo general various topics " +
            "topic misc miscellaneous agenda item items sprint sprints scrum grooming refinement backlog project " +
            "projects progress work internal business weekly-sync one on-one 1:1 1on1 alignment touchpoint touch " +
            "base huddle round roundtable overview introduction intro follow follow-up followup next steps open " +
            "questions point points title titles untitled candidate best transcript recording audio conference " +
            "group staff all-hands allhands hands town hall periodic regular quick short brief call-in new " +
            "important riunione riunioni incontro incontri chiamata chiamate settimanale settimanali giornaliero " +
            "giornaliera quotidiano quotidiana mensile squadra gruppo aggiornamento aggiornamenti discussione " +
            "riepilogo sintesi resoconto verbale note punto situazione stato avanzamento lavori progetto progetti " +
            "generale varie revisione sessione appuntamento confronto chiacchierata colloquio senza titolo titolo " +
            "registrazione reunion reunions appel appels hebdomadaire hebdo quotidien quotidienne mensuel " +
            "mensuelle equipe groupe point synthese resume compte rendu mise jour mises discussion revue seance " +
            "entretien echange echanges etat avancement projet general generale divers sans titre enregistrement " +
            "besprechung besprechungen meeting sitzung sitzungen treffen termin anruf telefonat wochentlich " +
            "wochentliche woechentliche taglich tagliche monatlich wochen woche wochentlich team teams gruppe " +
            "zusammenfassung protokoll abstimmung runde jour fixe statusmeeting statusupdate besprechungsnotizen " +
            "projekt projekte allgemein allgemeine diskussion uberblick ohne aufnahme unbenannt wochenmeeting " +
            "reunion reuniones llamada llamadas semanal semanales diaria diario mensual equipo grupo resumen " +
            "actualizacion actualizaciones discusion sesion notas acta estado avance proyecto proyectos general " +
            "varios sin titulo grabacion seguimiento reuniao reunioes chamada chamadas semanal diaria diario " +
            "mensal equipe equipa grupo resumo atualizacao atualizacoes discussao sessao notas ata estado " +
            "andamento projeto projetos geral varios sem titulo gravacao acompanhamento"
    val GENERIC_TEXT_WORDS: List<String> = GENERIC_TEXT.split(' ')

    /** Connectives that never make a title specific, beyond the stopwords. */
    val EXTRA_TITLE_STOPWORDS: List<String> =
        "w with mit con avec com sobre about regarding re su sul sur zum zur por dell all nell sull dall qu".split(' ')
}
