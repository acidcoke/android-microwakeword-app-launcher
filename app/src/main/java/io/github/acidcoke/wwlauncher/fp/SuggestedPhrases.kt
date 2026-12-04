package io.github.acidcoke.wwlauncher.fp

/**
 * Near-miss phrases for the bundled wake words (plan §4.4, §7.4), added once to the typed
 * false-positive list, switched off: the user turns on the ones that set their phone off.
 *
 * Source: OHF-Voice/voice-incubator (Apache-2.0) at commit 90fe2b6, `wake.yaml` and
 * `voice_incubator/wake_words.py`. See THIRD_PARTY.md.
 *
 * - okay_nabu: `RATIO_RIVALS`, not the whole confusable list. 11 of them have invented words
 *   ("okay dabu", "okay navu", …) that Vosk's English models do not know (checked against the
 *   lexicon of vosk-model-small-en-us-0.15). They are kept on purpose: the list marks them as
 *   unheard while the model lacks those words, and they work with a model or respelling that has
 *   them. `RATIO_RIVALS` leaves out the 25 ("okay now", "okay new", "okay maybe", …) a speech model
 *   prefers over many real "okay nabu"s. The rest were kept there for a *margin* test (a rival
 *   must beat the wake phrase by 0.3 per frame), while our check rejects whenever Vosk's best
 *   decode is the phrase: they can still win on some real wake words.
 * - hey_jarvis, hey_mycroft: their confusable lists, measured with the Voice Incubator's Kaldi
 *   verifier, not against a speech recognition model.
 *
 * So none is on by default, and the list says to test an entry before turning it on.
 */
object SuggestedPhrases {
    /** Raise when the lists change, so existing installs get the new entries once. */
    const val VERSION = 1

    const val LANGUAGE = "en"
    const val LABEL_SUFFIX = " (suggested)"

    /** An entry added from this list (it may have been switched on since). */
    fun isSuggested(label: String, text: String?): Boolean = text != null && label == text + LABEL_SUFFIX

    val BY_WAKE_WORD: Map<String, List<String>> = mapOf(
        "okay_nabu" to listOf(
            "bamboo", "dabu", "knobby", "labu", "mabu", "naba", "nabil", "nabo",
            "nadia", "nadu", "nagu", "nalu", "namu", "nancy", "nanu",
            "naomi", "napkin", "napu", "naru", "naruto", "nasu", "natalie",
            "natasha", "nature", "navu", "nebula", "neighbor", "nemo", "nina",
            "nolan", "noodle", "north", "nova", "nozzle", "nugget", "taboo",
        ).map { "okay $it" },
        "hey_jarvis" to listOf(
            "artist", "avis", "car keys", "carpet", "carver", "charles", "charlie", "chavez",
            "darkness", "davis", "drivers", "garlic", "garvey", "guys", "harvest", "harvey",
            "jackson", "janice", "jar", "jarred", "jars", "jasmine", "jasper", "java", "jaws",
            "jealous", "jersey", "jockey", "lavish", "marvel", "marvin", "mavis", "nervous",
            "parsley", "service", "starving", "travel", "travis",
        ).map { "hey $it" },
        "hey_mycroft" to listOf(
            "mickey", "microphone", "microsoft", "microwave", "mighty", "my aircraft", "my credit",
            "my crowd", "my draft", "my friend", "my gift", "my loft", "my shift", "my soft", "nike",
        ).map { "hey $it" },
    )

    /**
     * The (wake word, phrase) pairs still to add: those of [installedWakeWords] that no entry
     * already has, so a phrase the user typed themselves is not added twice.
     */
    fun missing(installedWakeWords: Set<String>, existing: Set<Pair<String, String>>): List<Pair<String, String>> =
        BY_WAKE_WORD.filterKeys { it in installedWakeWords }.flatMap { (id, phrases) ->
            phrases.filter { (id to it.lowercase()) !in existing }.map { id to it }
        }
}
