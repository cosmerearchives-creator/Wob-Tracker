package com.cosmerearchives.wobtracker

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Review on the Go: one voice session per WoB, built for driving.
 *
 * 1. Reads the WoB header and transcript aloud while listening for fixed commands
 *    (see [VoiceCommands]). Hearing the start of a command pauses reading at once,
 *    so the rest of the command is heard clearly.
 * 2. Asks for tags, then notes, then section. Any command still works here.
 * 3. Saves from the section answer (or from "Mark as …") and the parent starts the
 *    next WoB, which begins reading immediately.
 *
 * No screen interaction is needed after the start tap.
 */
internal class HandsFreeReviewSession(
    private val context: Context,
    private val entry: SavedWob,
    private val library: WobLibrary,
    initialTags: String,
    initialNotes: String,
    private val intro: String,
    private val muter: BeepMuter,
    private val updateStatus: (String) -> Unit,
    private val onAdvance: (String, Boolean) -> Unit,
    private val onStop: () -> Unit
) : RecognitionListener {
    private enum class Phase { STARTING, READING, PAUSED, TAGS, NOTES, SECTION }
    private enum class ListenMode { NONE, COMMANDS, ANSWER }

    private val main = Handler(Looper.getMainLooper())
    private var stopped = false
    private var phase = Phase.STARTING
    private var listenMode = ListenMode.NONE
    private var lastQuestion = ""
    private var lastUtterance = ""
    private var readingEndUtterance = ""
    private var serial = 0
    private var tags = initialTags
    private var notes = initialNotes
    private var readIndex = 0
    private var listenStartIndex = 0
    private var retries = 0
    private var recognizerFailures = 0
    private val sentences: List<String> = buildSentences()
    private val tts: TextToSpeech
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false

    init {
        recognizer = createRecognizer(preferOnDevice = true)
        tts = TextToSpeech(context) { result ->
            main.post {
                if (stopped) return@post
                if (result != TextToSpeech.SUCCESS) {
                    fail("Text-to-speech isn't available on this device.")
                } else if (recognizer == null) {
                    fail("Android speech recognition is unavailable. Enable a speech recognition service to use Review on the Go.")
                } else {
                    startReading(0, intro)
                }
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val id = utteranceId ?: return
                val prefix = "read-$serial-"
                if (id.startsWith(prefix)) {
                    id.removePrefix(prefix).toIntOrNull()?.let { index -> main.post { if (!stopped) readIndex = index } }
                }
            }
            override fun onDone(utteranceId: String?) {
                main.post {
                    if (stopped) return@post
                    if (utteranceId == readingEndUtterance && phase == Phase.READING) {
                        retries = 0
                        askTags()
                    } else if (utteranceId == lastUtterance && phase != Phase.READING) {
                        listen(if (phase == Phase.PAUSED) ListenMode.COMMANDS else ListenMode.ANSWER)
                    }
                }
            }
            @Deprecated("Deprecated in Android API")
            override fun onError(utteranceId: String?) {
                main.post { if (!stopped && (utteranceId == lastUtterance || utteranceId == readingEndUtterance)) fail("Voice playback failed. Stop and retry.") }
            }
        })
    }

    /**
     * The on-device recognizer (Android 12+) doesn't play the "Google is listening"
     * chime, so it is preferred. If its language pack isn't installed, fall back to
     * the standard recognizer.
     */
    private fun createRecognizer(preferOnDevice: Boolean): SpeechRecognizer? {
        if (preferOnDevice && !onDeviceFailed && Build.VERSION.SDK_INT >= 31) {
            val available = Build.VERSION.SDK_INT < 33 || try { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) } catch (_: Exception) { false }
            if (available) {
                try {
                    return SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also {
                        it.setRecognitionListener(this)
                        onDevice = true
                    }
                } catch (_: Exception) {}
            }
        }
        onDevice = false
        return try {
            if (SpeechRecognizer.isRecognitionAvailable(context)) {
                SpeechRecognizer.createSpeechRecognizer(context).also { it.setRecognitionListener(this) }
            } else null
        } catch (_: Exception) { null }
    }

    private fun fallBackToStandardRecognizer(): Boolean {
        if (!onDevice) return false
        onDeviceFailed = true
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = createRecognizer(preferOnDevice = false)
        return recognizer != null
    }

    // ---- Text ---------------------------------------------------------------------------

    private fun buildSentences(): List<String> {
        val header = listOf("WoB ${entry.id}", entry.event).filter { it.isNotBlank() }.joinToString(", ") + "."
        val body = entry.transcript.trim()
        if (body.isEmpty()) return listOf(header, "This WoB has no transcript.")
        val parts = body.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .flatMap { line -> line.split(Regex("(?<=[.!?])\\s+")) }
            .flatMap { splitLong(it) }
        return listOf(header) + parts
    }

    private fun splitLong(text: String): List<String> {
        val chunks = mutableListOf<String>()
        var at = 0
        while (at < text.length) {
            if (text.length - at <= 2800) { chunks.add(text.substring(at)); break }
            val limit = at + 2800
            val space = text.lastIndexOf(' ', limit)
            val end = if (space > at + 1300) space else limit
            chunks.add(text.substring(at, end))
            at = end
            while (at < text.length && text[at] == ' ') at++
        }
        return chunks
    }

    // ---- Speaking -----------------------------------------------------------------------

    private fun silenceMic() {
        listenMode = ListenMode.NONE
        try { recognizer?.cancel() } catch (_: Exception) {}
    }

    private fun startReading(from: Int, prefix: String = "") {
        if (stopped) return
        silenceMic()
        phase = Phase.READING
        serial++
        muter.unmuteMedia()
        readIndex = from.coerceIn(0, sentences.lastIndex)
        updateStatus("Reading WoB #${entry.id}. Say a command at any time.")
        val start = readIndex
        if (prefix.isNotBlank() && !speak(prefix, TextToSpeech.QUEUE_FLUSH, "intro-$serial")) return
        for (index in start..sentences.lastIndex) {
            val mode = if (prefix.isBlank() && index == start) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            if (!speak(sentences[index], mode, "read-$serial-$index")) return
        }
        readingEndUtterance = "read-$serial-${sentences.lastIndex}"
        lastUtterance = ""
        listen(ListenMode.COMMANDS)
    }

    private fun speak(text: String, mode: Int, id: String): Boolean {
        if (tts.speak(text, mode, null, id) == TextToSpeech.ERROR) {
            fail("Could not speak this WoB. Check your text-to-speech settings.")
            return false
        }
        return true
    }

    /** Stops reading (keeping the place) and lets the microphone hear the command clearly. */
    private fun pauseReading() {
        serial++
        readingEndUtterance = ""
        try { tts.stop() } catch (_: Exception) {}
        phase = Phase.PAUSED
        updateStatus("Paused. Listening for a command…")
    }

    private fun ask(question: String, nextPhase: Phase, status: String = question) {
        if (stopped) return
        silenceMic()
        serial++
        readingEndUtterance = ""
        phase = nextPhase
        lastQuestion = question
        updateStatus(status)
        val id = "ask-$serial"
        lastUtterance = id
        muter.unmuteMedia()
        speak(question, TextToSpeech.QUEUE_FLUSH, id)
    }

    private fun askTags() = ask("Any tags? Say them with the word comma between them, or say none.", Phase.TAGS, "Question: tags")
    private fun askNotes() = ask("Any notes? Say your note, or say none.", Phase.NOTES, "Question: notes")
    private fun askSection() = ask("Which section? Cosmere, Extended Works, or Writing Excuses. Add junk if it's junk.", Phase.SECTION, "Question: section")
    private fun askForCommand(prefix: String = "") = ask("${prefix}Say a command, or say keep reading.", Phase.PAUSED, "Paused. Waiting for a command.")

    // ---- Listening ----------------------------------------------------------------------

    private fun listen(mode: ListenMode) {
        if (stopped) return
        val rec = recognizer ?: return fail("No speech recognition service is available.")
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, mode == ListenMode.COMMANDS)
            if (mode == ListenMode.COMMANDS && phase == Phase.READING) {
                // Fewer restarts while reading means fewer chimes.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 60000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
            }
            if (phase == Phase.NOTES) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(VoiceCommands.biasingPhrases))
            }
        }
        try {
            rec.cancel()
            // Nothing is being read aloud, so media can be muted to hide the chime.
            if (phase != Phase.READING && !tts.isSpeaking) muter.muteMedia()
            listenMode = mode
            listenStartIndex = readIndex
            if (mode == ListenMode.ANSWER) updateStatus("Listening: ${phaseLabel()}")
            rec.startListening(intent)
        } catch (e: Exception) {
            listenMode = ListenMode.NONE
            retryListening("Couldn't start the microphone: ${e.javaClass.simpleName}")
        }
    }

    private fun phaseLabel() = when (phase) {
        Phase.TAGS -> "tags, or none"
        Phase.NOTES -> "notes, or none"
        Phase.SECTION -> "section (add junk if junk)"
        Phase.PAUSED -> "a command"
        else -> "commands"
    }

    private fun retryListening(reason: String) {
        recognizerFailures++
        if (recognizerFailures == 3 && fallBackToStandardRecognizer()) recognizerFailures = 0
        if (recognizerFailures > 5) {
            fail("$reason. Speech recognition stopped responding.")
            return
        }
        val mode = if (phase == Phase.READING || phase == Phase.PAUSED) ListenMode.COMMANDS else ListenMode.ANSWER
        main.postDelayed({ if (!stopped && listenMode == ListenMode.NONE) listen(mode) }, 400L)
    }

    /** True when every command phrase in [heard] could just be the transcript being read aloud. */
    private fun onlyEchoOfTranscript(heard: String): Boolean {
        if (phase != Phase.READING) return false
        val value = " ${VoiceCommands.normalize(heard)} "
        val readAloud = " " + sentences.subList(minOf(listenStartIndex, readIndex).coerceIn(0, sentences.lastIndex), (readIndex + 2).coerceAtMost(sentences.size))
            .joinToString(" ") { VoiceCommands.normalize(it) } + " "
        return VoiceCommands.triggers.all { phrase ->
            count(value, " $phrase ") <= count(readAloud, " $phrase ")
        }
    }

    private fun count(haystack: String, needle: String): Int {
        var at = haystack.indexOf(needle)
        var n = 0
        while (at >= 0) { n++; at = haystack.indexOf(needle, at + 1) }
        return n
    }

    override fun onReadyForSpeech(params: Bundle?) { recognizerFailures = 0 }
    override fun onBeginningOfSpeech() { if (listenMode == ListenMode.ANSWER) updateStatus("Hearing you…") }
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() { if (listenMode == ListenMode.ANSWER) updateStatus("Processing…") }
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onPartialResults(partialResults: Bundle?) {
        if (stopped || listenMode != ListenMode.COMMANDS || phase != Phase.READING) return
        val heard = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (VoiceCommands.containsTrigger(heard) && !onlyEchoOfTranscript(heard)) pauseReading()
    }

    override fun onError(error: Int) {
        if (stopped || listenMode == ListenMode.NONE) return
        val mode = listenMode
        listenMode = ListenMode.NONE
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> fail("Microphone permission is required for Review on the Go.")
            // 11: the on-device service disconnected. 12 and 13: its language pack is missing.
            SpeechRecognizer.ERROR_SERVER, 11, 12, 13 -> if (fallBackToStandardRecognizer()) listen(mode) else retryListening("Speech recognition had a problem")
            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> retryListening("Speech recognition was busy")
            else -> when {
                // Keep listening for commands for as long as reading continues.
                // A short pause stops a fast restart loop (and its chimes) when nothing is heard.
                mode == ListenMode.COMMANDS && phase == Phase.READING ->
                    main.postDelayed({ if (!stopped && listenMode == ListenMode.NONE && phase == Phase.READING) listen(ListenMode.COMMANDS) }, 600L)
                else -> afterChime { noAnswer() }
            }
        }
    }

    /** The end-of-listening chime plays as results arrive; let it pass while media is muted. */
    private fun afterChime(next: () -> Unit) {
        if (!muter.mediaMuted) { next(); return }
        main.postDelayed({ if (!stopped) next() }, 350L)
    }

    override fun onResults(results: Bundle?) {
        if (stopped || listenMode == ListenMode.NONE) return
        val mode = listenMode
        listenMode = ListenMode.NONE
        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        if (mode == ListenMode.COMMANDS) {
            val command = if (onlyEchoOfTranscript(heard)) null else VoiceCommands.parse(heard)
            when {
                command != null -> afterChime { execute(command) }
                phase == Phase.READING -> listen(ListenMode.COMMANDS)
                else -> afterChime { noAnswer() }
            }
            return
        }
        afterChime {
            val command = VoiceCommands.parse(heard)
            when {
                heard.isBlank() -> noAnswer()
                command != null -> execute(command)
                else -> answer(heard)
            }
        }
    }

    /** Silence or an unrecognised reply. After a few tries, move on instead of nagging. */
    private fun noAnswer() {
        retries++
        when (phase) {
            Phase.PAUSED -> if (retries >= 3) { retries = 0; startReading(readIndex, "Continuing.") } else askForCommand("I didn't catch a command. ")
            Phase.TAGS -> if (retries >= 3) { retries = 0; askNotes() } else ask("I didn't catch that. $lastQuestion", Phase.TAGS, "Question: tags")
            Phase.NOTES -> if (retries >= 3) { retries = 0; askSection() } else ask("I didn't catch that. $lastQuestion", Phase.NOTES, "Question: notes")
            Phase.SECTION -> if (retries >= 3) advance("No section given. Skipped without saving.", false)
                else ask("I didn't catch that. $lastQuestion", Phase.SECTION, "Question: section")
            else -> listen(ListenMode.COMMANDS)
        }
    }

    // ---- Commands and answers -----------------------------------------------------------

    private fun execute(command: VoiceCommands.Command) {
        retries = 0
        when (command) {
            is VoiceCommands.Command.MarkAs ->
                if (command.sections.any) save(command.sections)
                else askForCommand("Say mark as, then Cosmere, Extended Works, or Writing Excuses. ")
            VoiceCommands.Command.Skip -> advance("Skipped without saving.", false)
            VoiceCommands.Command.HoldOn -> askForCommand("Paused. ")
            VoiceCommands.Command.KeepReading -> startReading(readIndex)
            VoiceCommands.Command.ReadAgain -> startReading(1)
            VoiceCommands.Command.GoToQuestions -> askTags()
            VoiceCommands.Command.RepeatQuestion -> when (phase) {
                Phase.TAGS, Phase.NOTES, Phase.SECTION, Phase.PAUSED -> ask(lastQuestion, phase)
                else -> startReading(readIndex)
            }
            VoiceCommands.Command.StopReview -> { stop(); onStop() }
        }
    }

    private fun answer(heard: String) {
        retries = 0
        when (phase) {
            Phase.TAGS -> {
                if (!VoiceCommands.isNone(heard)) VoiceCommands.parseTags(heard).forEach { tags = appendPersonalTag(tags, it) }
                askNotes()
            }
            Phase.NOTES -> {
                if (!VoiceCommands.isNone(heard)) {
                    val note = heard.trim().replaceFirstChar { it.uppercase() }
                    notes = if (notes.isBlank()) note else notes.trimEnd() + "\n" + note
                }
                askSection()
            }
            Phase.SECTION -> {
                val sections = VoiceCommands.parseSections(heard)
                if (sections.any) save(sections)
                else ask("I need Cosmere, Extended Works, or Writing Excuses. Add junk if it's junk.", Phase.SECTION, "Question: section")
            }
            else -> noAnswer()
        }
    }

    private fun save(sections: VoiceCommands.Sections) {
        try {
            if (library.completeReview(entry.id, tags, notes, !sections.junk, sections.cosmere, sections.extended, sections.junk, sections.writingExcuses)) {
                advance("Saved as ${sections.spoken()}.", true)
            } else fail("Review could not be saved; this WoB remains pending.")
        } catch (_: Exception) {
            fail("Review save failed; this WoB remains pending.")
        }
    }

    private fun advance(message: String, saved: Boolean) {
        stop()
        onAdvance(message, saved)
    }

    private fun fail(message: String) {
        updateStatus(message)
        stop()
        onStop()
    }

    // ---- Buttons (for a passenger) ------------------------------------------------------

    fun holdOn() { if (!stopped) execute(VoiceCommands.Command.HoldOn) }
    fun skip() { if (!stopped) execute(VoiceCommands.Command.Skip) }

    private companion object {
        /** Remembered for the rest of the app run, so each WoB doesn't retry a broken on-device recognizer. */
        var onDeviceFailed = false
    }

    fun stop() {
        if (stopped) return
        stopped = true
        listenMode = ListenMode.NONE
        main.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        try { tts.stop(); tts.shutdown() } catch (_: Exception) {}
        muter.unmuteMedia()
    }
}

/**
 * The parent keeps the mode on across WoBs, so a new session starts automatically
 * after a save or skip. Disposing a session always stops the mic and speech.
 */
@Composable
fun HandsFreeReview(
    library: WobLibrary,
    entry: SavedWob,
    initialTags: String,
    initialNotes: String,
    intro: String,
    onAdvance: (String, Boolean) -> Unit,
    onStop: () -> Unit
) {
    var status by remember(entry.id) { mutableStateOf("Starting Review on the Go…") }
    val updatedAdvance by rememberUpdatedState(onAdvance)
    val updatedStop by rememberUpdatedState(onStop)
    val context = LocalContext.current
    val view = LocalView.current
    val muter = remember { BeepMuter(context.applicationContext) }
    DisposableEffect(muter) {
        muter.muteForSession()
        onDispose { muter.restoreAll() }
    }
    val session = remember(entry.id) {
        HandsFreeReviewSession(
            context = context,
            entry = entry, library = library,
            initialTags = initialTags, initialNotes = initialNotes,
            intro = intro,
            muter = muter,
            updateStatus = { status = it },
            onAdvance = { message, saved -> updatedAdvance(message, saved) },
            onStop = { updatedStop() }
        )
    }
    DisposableEffect(session) {
        onDispose { session.stop() }
    }
    // A locked screen can end speech recognition, so keep it on while reviewing.
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Review on the Go", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { session.holdOn() }) { Text("Hold on") }
            OutlinedButton(onClick = { session.skip() }) { Text("Skip") }
            TextButton(onClick = { session.stop(); onStop() }) { Text("Stop") }
        }
        VoiceCommandList()
    }
}

/** The fixed command list, shown before starting and while running. */
@Composable
fun VoiceCommandList() {
    val ink = Color(0xFF37343C)
    val plum = Color(0xFF6B5C87)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
        Text("Voice commands (say them exactly, any time, even while it's reading)", color = plum, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        VoiceCommands.anytimeHelp.forEach { (say, does) ->
            Text("\"$say\" — $does", color = ink, style = MaterialTheme.typography.bodySmall)
        }
        Text("Answers to the questions", color = plum, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        VoiceCommands.answerHelp.forEach { (question, how) ->
            Text("$question: $how", color = ink, style = MaterialTheme.typography.bodySmall)
        }
        Text("Sections are Cosmere, Extended Works and Writing Excuses. Silence three times moves on: no tags, no notes, or for the section, skip without saving.", color = ink, style = MaterialTheme.typography.bodySmall)
    }
}
