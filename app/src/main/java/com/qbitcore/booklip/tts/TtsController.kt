package com.qbitcore.booklip.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.util.ULocale
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.ContextCompat
import com.qbitcore.booklip.parser.LanguageDetector
import com.qbitcore.booklip.parser.ParsedBook
import com.qbitcore.booklip.settings.SettingsRepository
import com.qbitcore.booklip.settings.TtsPrefs
import java.text.BreakIterator
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Half-open character range `[start, end)` in the book's text. */
data class CharRange(val start: Int, val end: Int) {
    val length: Int get() = end - start
    operator fun contains(index: Int) = index in start until end
}

data class TtsVoice(val name: String, val label: String)

data class TtsState(
    val isReady: Boolean = false,
    /** The device has no usable text-to-speech engine. */
    val unavailable: Boolean = false,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val rate: Float = 1f,
    val pitch: Float = 1f,
    val voices: List<TtsVoice> = emptyList(),
    /**
     * null = automatic: the best voice in the book's language, or — language
     * unknown — Korean for Korean text and English otherwise.
     */
    val selectedVoiceName: String? = null,
    /** The voice "Automatic" uses for the open book, when it is one voice. */
    val automaticVoice: TtsVoice? = null,
    val sleepMinutes: Int? = null,
    /** The book's language when no installed voice speaks it (the picker then offers others). */
    val missingVoiceLanguage: String? = null,
    /** Engine package whose voice download covers [missingVoiceLanguage], if any lists it. */
    val voiceInstaller: String? = null,
    /** The sentence being spoken, in the book's text. null when stopped. */
    val spokenRange: CharRange? = null,
    val title: String = "Booklip",
    val author: String = "",
) {
    val isActive: Boolean get() = isPlaying || isPaused
}

/**
 * App-wide text-to-speech player (the counterpart of the iOS TTSManager).
 *
 * Text is spoken in short chunks — whole sentences packed up to
 * [MAX_CHUNK_LENGTH] — so the highlight stays close to the audio and a rate or
 * voice change takes effect quickly. A sentence is never cut; only text with
 * no sentence punctuation for [MAX_SENTENCE_LENGTH] characters is split, at
 * whitespace. A couple of chunks are always queued ahead so playback is
 * gapless. [TtsPlaybackService] keeps the process alive and shows the media
 * notification while this is active.
 *
 * `TextToSpeech` cannot pause in place, so [pause] stops the engine and
 * [resume] restarts at the sentence that was being spoken.
 */
class TtsController(context: Context, private val settings: SettingsRepository) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _state = MutableStateFlow(TtsState())
    val state: StateFlow<TtsState> = _state

    /**
     * The device's default engine. Every other installed engine is bound
     * too ([extraEngines]): a default engine without a voice for the book's
     * language (Samsung TTS often has no Korean) shouldn't stop the book from
     * being read in its language by another engine (Google's).
     */
    private var engine: TextToSpeech? = null
    private val extraEngines = LinkedHashMap<String, TextToSpeech>()
    private val readyEngines = HashSet<TextToSpeech>()
    /** Which engine each listed voice belongs to, by voice name. */
    private var voiceOwners: Map<String, TextToSpeech> = emptyMap()
    /** The engine the queued speech went to. */
    private var speakingEngine: TextToSpeech? = null
    private var engineVoices: List<Voice> = emptyList()
    private var voiceRetries = 0
    /** What "Automatic" speaks the open book with; null = by the text's script. */
    private var automaticEngineVoice: Voice? = null
    /** The open book's language (`LanguageDetector` code), null when unknown. */
    private var bookLanguage: String? = null
    /** Voice picked for books of unknown language (the pre-detection preference). */
    private var globalVoice: String? = null
    /** Voice picked per book language, so one pick covers every book in it. */
    private var languageVoices: Map<String, String> = emptyMap()
    /**
     * Completes once the saved voice / speed / pitch are read. Until then the
     * selection is left alone and nothing is written back, so an early
     * refresh or change can't overwrite what was saved with the defaults.
     */
    private val prefsLoaded = CompletableDeferred<Unit>()
    private var prefsLoadStarted = false
    private var sleepJob: Job? = null

    private var text: String = ""
    /** Bumped on every (re)start so callbacks from a flushed queue are ignored. */
    private var generation = 0
    private val queue = ArrayDeque<Chunk>()
    /** Where the next chunk to enqueue starts. */
    private var cursor = 0
    /** Where [resume] restarts. */
    private var resumeOffset = 0
    private var resumeOnFocusGain = false
    private var noisyRegistered = false

    private class Chunk(val id: String, val range: CharRange, val sentences: List<CharRange>)

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AUDIO_ATTRIBUTES)
        .setOnAudioFocusChangeListener({ change -> main.post { onFocusChange(change) } }, main)
        .build()

    // Headphones unplugged: don't carry on through the speaker.
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (_state.value.isPlaying) pause()
        }
    }

    /** Starts the engine if needed. Cheap to call repeatedly. */
    fun prepare() {
        if (engine != null) return
        if (!prefsLoadStarted) {
            prefsLoadStarted = true
            scope.launch {
                val prefs = settings.ttsPrefs.first()
                globalVoice = prefs.voiceName
                // Keep a pick made while this was loading.
                languageVoices = settings.ttsLanguageVoices.first() + languageVoices
                _state.update { it.copy(rate = prefs.rate, pitch = prefs.pitch) }
                prefsLoaded.complete(Unit)
                refreshVoices()
            }
        }
        engine = TextToSpeech(appContext) { status ->
            main.post {
                val tts = engine ?: return@post
                if (status != TextToSpeech.SUCCESS) {
                    _state.update { it.copy(unavailable = true) }
                    return@post
                }
                setUp(tts)
                _state.update { it.copy(isReady = true, unavailable = false) }
                refreshVoices()
                bindOtherEngines(tts)
            }
        }
    }

    private fun setUp(tts: TextToSpeech) {
        tts.setOnUtteranceProgressListener(listener)
        tts.setAudioAttributes(AUDIO_ATTRIBUTES)
        readyEngines += tts
    }

    /** Binds every installed engine besides the default one, for its voices. */
    private fun bindOtherEngines(primary: TextToSpeech) {
        val default = runCatching { primary.defaultEngine }.getOrNull()
        val others = runCatching { primary.engines }.getOrNull().orEmpty().map { it.name }.filter { it != default }
        for (name in others) {
            if (name in extraEngines) continue
            var bound: TextToSpeech? = null
            bound = TextToSpeech(appContext, { status ->
                main.post {
                    val tts = bound ?: return@post
                    if (status == TextToSpeech.SUCCESS) {
                        setUp(tts)
                        refreshVoices()
                    } else {
                        extraEngines.remove(name)
                        runCatching { tts.shutdown() }
                    }
                }
            }, name)
            extraEngines[name] = bound
        }
    }

    /** Voices of every bound engine, default engine first, with their owners. */
    private fun allEngineVoices(): List<Pair<Voice, TextToSpeech>> =
        listOfNotNull(engine).plus(extraEngines.values).filter { it in readyEngines }.flatMap { tts ->
            runCatching { tts.voices }.getOrNull().orEmpty().map { it to tts }
        }

    private fun packageOf(tts: TextToSpeech): String? =
        extraEngines.entries.firstOrNull { it.value === tts }?.key ?: runCatching { tts.defaultEngine }.getOrNull()

    /** Reads the engines' voices again — e.g. back from installing one. */
    fun refreshVoiceList() {
        if (engine == null) return
        // An engine bound before its voice was installed may not report it; rebind the others.
        if (_state.value.missingVoiceLanguage != null) {
            extraEngines.values.forEach { tts -> readyEngines -= tts; runCatching { tts.shutdown() } }
            extraEngines.clear()
            engine?.let(::bindOtherEngines)
        }
        refreshVoices()
    }

    /** Stops every engine: the one speaking may not be the default. */
    private fun stopEngines() {
        engine?.stop()
        extraEngines.values.forEach { runCatching { it.stop() } }
    }

    /**
     * The open book's language: the picker lists only its voices, "Automatic"
     * speaks with the best of them, and the voice last picked for that
     * language is selected again.
     */
    fun setBookLanguage(code: String?) {
        bookLanguage = code?.takeIf { it != LanguageDetector.UNDETERMINED }
        refreshVoices()
    }

    /**
     * The open book's language became known only now (detected when speech
     * started). A voice picked a moment ago, under "unknown language", carries
     * over to that language unless the language already has its own pick.
     */
    private fun languageDetected(code: String) {
        val picked = _state.value.selectedVoiceName
        setBookLanguage(code)
        if (picked != null && prefsLoaded.isCompleted && code !in languageVoices &&
            _state.value.voices.any { it.name == picked }
        ) {
            setVoice(picked)
        }
    }

    private fun refreshVoices() {
        val everything = allEngineVoices()
        val owned = everything
            .filter { (voice, _) -> voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true }
            .distinctBy { (voice, _) -> voice.name }   // the default engine's voice wins a name clash
        val owners = owned.associate { (voice, tts) -> voice.name to tts }
        voiceOwners = owners
        val engineOrder = owned.map { it.second }.distinct()
        val installed = owned.map { it.first }
        // Some engines (Samsung's) report no voices right after binding:
        // ask again shortly instead of leaving the picker empty for good.
        if (installed.isEmpty() && engine != null && _state.value.isReady && voiceRetries < MAX_VOICE_RETRIES) {
            voiceRetries++
            main.postDelayed({ refreshVoices() }, 500)
        }
        // Offline voices, unless the engine has only network ones.
        val offline = installed.filter { !it.isNetworkConnectionRequired }
        var all = offline.ifEmpty { installed }
            .sortedWith(compareBy({ tagOf(it) }, { engineOrder.indexOf(owners[it.name]) }, { it.name }))
        // The engine's own entry for "the language's default voice" repeats one
        // of the others; list it only when it is all there is.
        val hasNamed = all.groupBy { voiceLanguage(it) }.mapValues { (_, list) -> list.any { !isLanguageDefault(it) } }
        all = all.filter { !(isLanguageDefault(it) && hasNamed[voiceLanguage(it)] == true) }
        // Named over every installed voice in this fixed order, so a voice keeps
        // its name whichever book is open.
        val used = HashSet<String>()
        val labels = all.associate { voice -> voice.name to "${personName(voice, used)}  (${tagOf(voice)})" }
        // Only the book's language in its main region, as on iOS; the fixed
        // languages until the language is known (or no voice speaks it).
        val book = bookVoices(all)
        engineVoices = book.ifEmpty {
            all.filter { voice -> tagOf(voice).lowercase().let { tag -> PICKER_LANGUAGES.any { tag.startsWith(it) } } }
                .ifEmpty { all }   // never an empty picker while voices are installed
        }
        val voices = engineVoices.map { TtsVoice(it.name, labels.getValue(it.name)) }
        // A known language nothing speaks: offer the engine that can download it.
        val missing = bookLanguage?.takeIf { book.isEmpty() && engine != null && engine in readyEngines }
        val installer = missing?.let { code ->
            val base = LanguageDetector.baseCode(code)
            everything.firstOrNull { (voice, _) -> voiceLanguage(voice) == base }?.second?.let(::packageOf)
        } ?: missing?.let { engine?.let(::packageOf) }
        // The engine's quality rating, then latency; the first (by name) among equals.
        automaticEngineVoice = book.minWithOrNull(compareBy({ -it.quality }, { engineOrder.indexOf(owners[it.name]) }, { it.latency }))
        val remembered = bookLanguage?.let { languageVoices[it] } ?: globalVoice.takeIf { bookLanguage == null }
        val loaded = prefsLoaded.isCompleted
        _state.update { s ->
            s.copy(
                voices = voices,
                // Before the saved picks are read, keep whatever is shown.
                selectedVoiceName = if (!loaded) s.selectedVoiceName else remembered?.takeIf { name -> voices.any { it.name == name } },
                automaticVoice = automaticEngineVoice?.let { auto -> voices.firstOrNull { it.name == auto.name } },
                missingVoiceLanguage = missing,
                voiceInstaller = installer,
            )
        }
    }

    /**
     * Installed voices for the open book's language, in one region: the
     * language's main region ("en" → US, "zh-Hant" → TW, "fr" → FR, from CLDR
     * likely subtags), else the region with the most voices. Empty when the
     * language is unknown or no voice speaks it.
     */
    private fun bookVoices(all: List<Voice>): List<Voice> {
        val code = bookLanguage ?: return emptyList()
        val base = LanguageDetector.baseCode(code)
        val region = runCatching { ULocale.addLikelySubtags(ULocale.forLanguageTag(code)).country }.getOrDefault("")
        if (region.isNotEmpty()) {
            val main = all.filter { voiceLanguage(it) == base && countryOf(it) == region }
            if (main.isNotEmpty()) return main
        }
        // Hong Kong voices speak Cantonese, not the Mandarin a zh book is written in.
        val sameLanguage = all.filter {
            voiceLanguage(it) == base && languageOf(it) != "yue" && !(base == "zh" && countryOf(it) == "HK")
        }
        return sameLanguage.groupBy { countryOf(it) }.maxByOrNull { it.value.size }?.value.orEmpty()
    }

    /** The voice's language, with Mandarin / Cantonese engine codes folded into "zh". */
    private fun voiceLanguage(voice: Voice): String = when (val language = languageOf(voice)) {
        "cmn", "yue" -> "zh"
        "nb", "nn" -> "no"
        else -> language
    }

    /**
     * The voice's language as a two-letter code. Some engines (Samsung's)
     * give voices ISO 639-2 / 3166 alpha-3 locales such as kor-KOR.
     */
    private fun languageOf(voice: Voice): String = voice.locale.language.let { ISO3_LANGUAGES[it] ?: it }
    private fun countryOf(voice: Voice): String = voice.locale.country.let { ISO3_COUNTRIES[it] ?: it }
    private fun tagOf(voice: Voice): String = listOf(languageOf(voice), countryOf(voice)).filter { it.isNotEmpty() }.joinToString("-")

    // Google: "ko-KR-language"; Samsung: "en-US-default".
    private fun isLanguageDefault(voice: Voice): Boolean =
        voice.name.endsWith("-language", ignoreCase = true) || voice.name.endsWith("-default", ignoreCase = true)

    /**
     * Android voices have no names, only engine ids such as
     * `ko-kr-x-ism-local`. The picker shows a person's name instead, the way
     * iOS lists Yuna or Flo: a fixed name for each Google voice id that is
     * known, and otherwise the next unused name for that language — the same
     * voice keeps the same name as long as the engine's voice list does.
     */
    private fun personName(voice: Voice, used: MutableSet<String>): String {
        val language = voiceLanguage(voice)
        val code = Regex("-x-([a-z0-9]+)-").find(voice.name.lowercase())?.groupValues?.get(1)
        val known = KNOWN_VOICE_NAMES[language]?.get(code)
        val pool = NAME_POOLS[language] ?: emptyList()
        val name = known?.takeIf { it !in used }
            ?: pool.firstOrNull { it !in used }
            ?: generateSequence(1) { it + 1 }.map { "${voice.locale.getDisplayLanguage(Locale.ENGLISH)} $it" }.first { it !in used }
        used += name
        return name
    }

    /** What the media notification / lock screen shows while speaking. */
    fun setNowPlaying(title: String, author: String) {
        _state.update { it.copy(title = title, author = author) }
    }

    fun togglePlayPause(text: String, currentOffset: Int) {
        val s = _state.value
        when {
            s.isPlaying -> pause()
            s.isPaused && this.text === text -> resume()
            else -> speak(text, currentOffset)
        }
    }

    fun speak(text: String, from: Int) {
        prepare()
        // Book opened before its language was detected: decide now.
        if (bookLanguage == null) LanguageDetector.detect(text).takeIf { it != LanguageDetector.UNDETERMINED }?.let(::languageDetected)
        this.text = text
        start(from.coerceIn(0, text.length))
    }

    private fun start(offset: Int) {
        engine ?: return
        if (!_state.value.isReady) {
            // Engine still binding: try again shortly.
            main.postDelayed({ if (text.isNotEmpty() && !_state.value.unavailable) start(offset) }, 200)
            return
        }
        generation++
        queue.clear()
        stopEngines()
        speakingEngine = engineFor(offset)
        cursor = offset
        resumeOffset = offset
        audioManager.requestAudioFocus(focusRequest)
        if (!noisyRegistered) {
            ContextCompat.registerReceiver(
                appContext, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyRegistered = true
        }
        fillQueue(flush = true)
        if (queue.isEmpty()) {
            stop()
            return
        }
        _state.update { it.copy(isPlaying = true, isPaused = false) }
        TtsPlaybackService.start(appContext)
    }

    fun pause() {
        if (!_state.value.isPlaying) return
        generation++
        queue.clear()
        stopEngines()
        _state.update { it.copy(isPlaying = false, isPaused = true) }
    }

    fun resume() {
        if (!_state.value.isPaused || text.isEmpty()) return
        start(resumeOffset)
    }

    fun stop() {
        generation++
        queue.clear()
        stopEngines()
        text = ""
        resumeOnFocusGain = false
        audioManager.abandonAudioFocusRequest(focusRequest)
        if (noisyRegistered) {
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
            noisyRegistered = false
        }
        _state.update { it.copy(isPlaying = false, isPaused = false, spokenRange = null) }
    }

    fun setRate(rate: Float) = applyVoiceChange { it.copy(rate = rate) }
    fun setPitch(pitch: Float) = applyVoiceChange { it.copy(pitch = pitch) }

    /**
     * A voice the user picked, remembered for the book's language — also a
     * fallback voice offered because none speaks the language, so the pick
     * survives reopening the book. Books of unknown language share one choice.
     */
    fun setVoice(name: String?) {
        val language = bookLanguage
        if (language == null) {
            globalVoice = name
        } else {
            languageVoices = if (name == null) languageVoices - language else languageVoices + (language to name)
            scope.launch {
                prefsLoaded.await()
                settings.setTtsVoiceFor(language, name)
            }
        }
        applyVoiceChange { it.copy(selectedVoiceName = name) }
    }

    private fun applyVoiceChange(change: (TtsState) -> TtsState) {
        _state.update(change)
        val s = _state.value
        scope.launch {
            // Don't write the unread defaults over the saved voice.
            prefsLoaded.await()
            val now = _state.value
            settings.setTtsPrefs(TtsPrefs(globalVoice, now.rate, now.pitch))
        }
        // Already-queued utterances carry the old parameters: requeue from the
        // sentence being spoken so the change is heard right away.
        if (s.isPlaying) start(resumeOffset)
    }

    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        _state.update { it.copy(sleepMinutes = minutes) }
        if (minutes == null) return
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            stop()
            _state.update { it.copy(sleepMinutes = null) }
        }
    }

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                if (_state.value.isPlaying) pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // A call or another app's prompt: pause, and pick up again after.
                if (_state.value.isPlaying) {
                    resumeOnFocusGain = true
                    pause()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocusGain) {
                resumeOnFocusGain = false
                resume()
            }
        }
    }

    // MARK: - Chunking

    /** The next chunk at or after [from], or null at the end of the text. */
    private fun nextChunkRange(from: Int): CharRange? {
        var start = from
        while (start < text.length && isSkippable(text[start])) start++
        if (start >= text.length) return null
        var paragraphEnd = text.indexOf('\n', start)
        if (paragraphEnd < 0) paragraphEnd = text.length
        if (paragraphEnd - start <= MAX_CHUNK_LENGTH) return CharRange(start, paragraphEnd)

        // Long paragraph: pack whole sentences, looking only as far ahead as needed.
        val windowEnd = minOf(paragraphEnd, start + MAX_SENTENCE_LENGTH)
        val sentences = sentenceRanges(text.substring(start, windowEnd), sentenceLocale(start))
        var end = start
        for ((i, sentence) in sentences.withIndex()) {
            val sentenceEnd = start + sentence.end
            // The window's last "sentence" may be cut by the window, not by punctuation.
            val truncated = i == sentences.lastIndex && windowEnd < paragraphEnd
            if (sentenceEnd - start > MAX_CHUNK_LENGTH && end > start) break
            if (truncated && end > start) break
            end = if (truncated) cutAtWhitespace(start, windowEnd) else sentenceEnd
            if (end - start >= MAX_CHUNK_LENGTH) break
        }
        return CharRange(start, if (end > start) end else windowEnd)
    }

    private fun isSkippable(c: Char) = c.isWhitespace() || c == ParsedBook.IMAGE_CHAR

    /** Last whitespace before [limit], so no word is split; [limit] itself for unspaced text. */
    private fun cutAtWhitespace(start: Int, limit: Int): Int {
        var i = limit
        while (i > start + 1 && !text[i - 1].isWhitespace()) i--
        if (i <= start + 1) return if (Character.isLowSurrogate(text[limit])) limit - 1 else limit
        return i
    }

    private fun sentenceLocale(offset: Int): Locale =
        if (containsHangul(text, offset, minOf(text.length, offset + 200))) Locale.KOREAN else Locale.ENGLISH

    private fun sentenceRanges(s: String, locale: Locale): List<CharRange> {
        val iterator = BreakIterator.getSentenceInstance(locale)
        iterator.setText(s)
        val result = ArrayList<CharRange>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end > start) result += CharRange(start, end)
            start = end
            end = iterator.next()
        }
        if (result.isEmpty() && s.isNotEmpty()) result += CharRange(0, s.length)
        return result
    }

    // MARK: - Playback

    /** Hands chunks to the engine until [QUEUE_DEPTH] are queued (or the text runs out). */
    private fun fillQueue(flush: Boolean = false) {
        val tts = speakingEngine ?: engine ?: return
        var first = flush
        while (queue.size < QUEUE_DEPTH) {
            val range = nextChunkRange(cursor) ?: break
            cursor = range.end
            val raw = text.substring(range.start, range.end)
            val locale = if (containsHangul(raw, 0, raw.length)) Locale.KOREAN else Locale.US
            val sentences = sentenceRanges(raw, locale).map { CharRange(range.start + it.start, range.start + it.end) }
            // Newlines and image placeholders become spaces 1:1 so the engine's
            // range callbacks stay aligned with the original offsets.
            val spoken = raw.replace('\n', ' ').replace(ParsedBook.IMAGE_CHAR, ' ')
            val chunk = Chunk("$generation:${range.start}", range, sentences)
            applyVoice(tts, locale)
            val result = tts.speak(spoken, if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), chunk.id)
            first = false
            if (result != TextToSpeech.SUCCESS) break
            queue.addLast(chunk)
        }
    }

    private fun chosenVoice(): Voice? =
        _state.value.selectedVoiceName?.let { name -> engineVoices.firstOrNull { it.name == name } } ?: automaticEngineVoice

    /**
     * The engine to speak with: the chosen voice's; with no voice (language
     * unknown), the first engine that can speak the text's script.
     */
    private fun engineFor(offset: Int): TextToSpeech? {
        chosenVoice()?.let { voice -> voiceOwners[voice.name]?.let { return it } }
        val locale = if (containsHangul(text, offset, minOf(text.length, offset + 200))) Locale.KOREAN else Locale.US
        return listOfNotNull(engine).plus(extraEngines.values).filter { it in readyEngines }
            .firstOrNull { runCatching { it.isLanguageAvailable(locale) }.getOrDefault(-2) >= TextToSpeech.LANG_AVAILABLE }
            ?: engine
    }

    private fun applyVoice(tts: TextToSpeech, locale: Locale) {
        val s = _state.value
        tts.setSpeechRate(s.rate)
        tts.setPitch(s.pitch)
        val voice = chosenVoice()?.takeIf { voiceOwners[it.name] === tts }
        runCatching {
            if (voice != null) tts.voice = voice
            else if (tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) tts.language = locale
        }
    }

    private fun chunkFor(utteranceId: String?): Chunk? {
        if (utteranceId == null || !utteranceId.startsWith("$generation:")) return null
        return queue.firstOrNull { it.id == utteranceId }
    }

    private fun onChunkStarted(utteranceId: String?) {
        val chunk = chunkFor(utteranceId) ?: return
        val sentence = chunk.sentences.firstOrNull() ?: chunk.range
        resumeOffset = sentence.start
        _state.update { it.copy(spokenRange = sentence) }
    }

    private fun onRange(utteranceId: String?, start: Int) {
        val chunk = chunkFor(utteranceId) ?: return
        val offset = chunk.range.start + start
        val sentence = chunk.sentences.firstOrNull { offset in it } ?: return
        if (sentence == _state.value.spokenRange) return
        resumeOffset = sentence.start
        _state.update { it.copy(spokenRange = sentence) }
    }

    private fun onChunkFinished(utteranceId: String?) {
        val chunk = chunkFor(utteranceId) ?: return
        queue.remove(chunk)
        resumeOffset = chunk.range.end
        fillQueue()
        if (queue.isEmpty()) stop()   // reached the end of the book
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post { onChunkStarted(utteranceId) }
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            main.post { onRange(utteranceId, start) }
        }

        override fun onDone(utteranceId: String?) {
            main.post { onChunkFinished(utteranceId) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            // Skip the chunk the engine could not speak rather than stalling.
            main.post { onChunkFinished(utteranceId) }
        }
    }

    companion object {
        private const val MAX_CHUNK_LENGTH = 240
        private const val MAX_SENTENCE_LENGTH = 2000
        private const val QUEUE_DEPTH = 3

        /** Language-tag prefixes offered until the book's language is known, as on iOS. */
        private const val MAX_VOICE_RETRIES = 10
        private val ISO3_LANGUAGES: Map<String, String> = Locale.getISOLanguages().mapNotNull { code ->
            runCatching { Locale(code).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() && it != code }?.let { it to code }
        }.toMap()
        private val ISO3_COUNTRIES: Map<String, String> = Locale.getISOCountries().mapNotNull { code ->
            runCatching { Locale("", code).isO3Country }.getOrNull()?.takeIf { it.isNotEmpty() && it != code }?.let { it to code }
        }.toMap()
        private val PICKER_LANGUAGES = listOf("en-us", "ko", "ja", "zh-cn", "zh-tw", "cmn-cn", "cmn-tw")

        // Google text-to-speech voice ids → display names.
        private val KNOWN_VOICE_NAMES = mapOf(
            "ko" to mapOf("ism" to "Yuna", "kob" to "Sora", "koc" to "Minsu", "kod" to "Jun"),
            "en" to mapOf(
                "sfg" to "Samantha", "iob" to "Flo", "iog" to "Ava", "tpc" to "Nicky", "tpf" to "Allison",
                "iol" to "Eddy", "iom" to "Reed", "tpd" to "Aaron",
            ),
        )
        private val NAME_POOLS = mapOf(
            "ko" to listOf("Yuna", "Sora", "Minsu", "Jun", "Jihu", "Suho"),
            "en" to listOf("Samantha", "Flo", "Ava", "Eddy", "Reed", "Nicky", "Aaron", "Allison", "Tom", "Zoe"),
            "ja" to listOf("Kyoko", "Otoya", "Hattori", "Sakura", "Haruka", "Ren"),
            "zh" to listOf("Tingting", "Lili", "Meijia", "Sinji", "Yu-shu", "Li-mu", "Shasha", "Han"),
        )

        private val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        fun containsHangul(s: CharSequence, start: Int, end: Int): Boolean {
            for (i in start until end) {
                val c = s[i]
                if (c in '가'..'힣' || c in 'ᄀ'..'ᇿ' || c in '㄰'..'㆏') return true
            }
            return false
        }
    }
}
