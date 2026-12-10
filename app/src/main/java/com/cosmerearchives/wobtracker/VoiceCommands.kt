package com.cosmerearchives.wobtracker

import java.util.Locale

/**
 * Fixed spoken commands for Review on the Go. Wording must match; there is no
 * free-form understanding. Matching ignores case and punctuation, and a command
 * may be surrounded by other words, because the microphone also hears the
 * transcript being read aloud.
 */
object VoiceCommands {
    data class Sections(val cosmere: Boolean, val extended: Boolean, val writingExcuses: Boolean, val junk: Boolean) {
        val any: Boolean get() = cosmere || extended || writingExcuses
        fun spoken(): String {
            val names = listOfNotNull(
                if (cosmere) "Cosmere" else null,
                if (extended) "Extended Works" else null,
                if (writingExcuses) "Writing Excuses" else null
            ).joinToString(" and ")
            return if (junk) "$names, junk" else "$names, needs export"
        }
    }

    sealed class Command {
        /** "Mark as …": save with these sections and go to the next WoB. */
        data class MarkAs(val sections: Sections) : Command()
        object Skip : Command()
        object HoldOn : Command()
        object KeepReading : Command()
        object ReadAgain : Command()
        object GoToQuestions : Command()
        object RepeatQuestion : Command()
        object StopReview : Command()
    }

    const val MARK_AS = "mark as"

    private val simple: List<Pair<String, Command>> = listOf(
        "skip this one" to Command.Skip,
        "hold on" to Command.HoldOn,
        "keep reading" to Command.KeepReading,
        "read again" to Command.ReadAgain,
        "go to questions" to Command.GoToQuestions,
        "repeat question" to Command.RepeatQuestion,
        "stop review" to Command.StopReview
    )

    /** Phrases that pause reading as soon as they are heard, before the full command is final. */
    val triggers: List<String> = listOf(MARK_AS) + simple.map { it.first }

    /** Sent to the recognizer as hints, where Android supports it. */
    val biasingPhrases: List<String> = triggers + listOf(
        "mark as writing excuses junk", "mark as cosmere", "mark as extended works",
        "Cosmere", "Extended Works", "Writing Excuses", "junk", "none", "comma"
    )

    /** Shown in the app. Pairs of (what to say, what it does). */
    val anytimeHelp: List<Pair<String, String>> = listOf(
        "Mark as <sections>" to "Saves with those sections (and any tags or notes already given), then starts reading the next WoB. Add \"junk\" to mark it as junk; otherwise it is marked Needs export. Example: \"Mark as Writing Excuses junk\".",
        "Skip this one" to "Leaves this WoB unsaved and starts the next one.",
        "Hold on" to "Pauses reading and waits for a command.",
        "Keep reading" to "Resumes reading after Hold on.",
        "Read again" to "Reads the transcript again from the start.",
        "Go to questions" to "Stops reading and asks about tags, notes and section.",
        "Repeat question" to "Asks the current question again.",
        "Stop review" to "Ends Review on the Go."
    )

    val answerHelp: List<Pair<String, String>> = listOf(
        "Tags" to "Say the tags with the word \"comma\" between them, e.g. \"allomancy comma aluminum\". Say \"none\" for no tags.",
        "Notes" to "Say your note, or \"none\".",
        "Section" to "Say Cosmere, Extended Works, Writing Excuses, or more than one. Add \"junk\" to mark it as junk. The WoB is then saved and the next one starts."
    )

    fun normalize(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9']+"), " ").replace("'", "").trim()

    private val cosmereWords = listOf("cosmere", "cosmir", "cosmear", "cosmeer", "kosmere", "cosmeres")

    /** Reads section words (and junk) from free text. */
    fun parseSections(text: String): Sections {
        val value = " ${normalize(text)} "
        return Sections(
            cosmere = cosmereWords.any { value.contains(" $it ") },
            extended = value.contains(" extended work"),
            writingExcuses = value.contains(" writing excuse"),
            junk = value.contains(" junk ")
        )
    }

    /** True when the text contains the start of any command. */
    fun containsTrigger(text: String): Boolean {
        val value = " ${normalize(text)} "
        return triggers.any { value.contains(" $it ") }
    }

    /**
     * Finds the last command in the text. "Mark as" with no recognised section
     * returns a MarkAs with no sections, so the caller can ask again.
     */
    fun parse(text: String): Command? {
        val value = " ${normalize(text)} "
        var best: Command? = null
        var bestAt = -1
        val markAt = value.lastIndexOf(" $MARK_AS ")
        if (markAt >= 0) {
            best = Command.MarkAs(parseSections(value.substring(markAt + MARK_AS.length + 1)))
            bestAt = markAt
        }
        for ((phrase, command) in simple) {
            val at = value.lastIndexOf(" $phrase ")
            if (at > bestAt) {
                best = command
                bestAt = at
            }
        }
        return best
    }

    fun isNone(text: String): Boolean = normalize(text) in setOf("none", "no", "nothing", "no tags", "no notes", "none thanks")

    /** "allomancy comma aluminum" → ["allomancy", "aluminum"]. */
    fun parseTags(text: String): List<String> =
        text.replace(Regex("\\s*\\bcomma\\b\\s*", RegexOption.IGNORE_CASE), ",")
            .split(',', ';')
            .map { it.trim().trimEnd('.', '!', '?') }
            .filter { it.isNotBlank() }
}
