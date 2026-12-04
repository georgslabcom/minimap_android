package minimap.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** A language the texts of the map can be spoken in: its tag (BCP 47) and its name. */
class MapLanguage(val tag: String, val title: Int)

/** Every such language: a new one is a line here and its name in strings.xml. The first is
 *  the language of the instructions: with it, the voice does not change. */
val MAP_LANGUAGES = listOf(MapLanguage("en", R.string.language_en), MapLanguage("de", R.string.language_de))

/** the setting that is no language of its own: every map's names in the language of its country */
const val MAP_LANGUAGE_AUTO = "auto"

/**
 * The language (a tag of MAP_LANGUAGES) the road names of an announcement are spoken in.
 * setting: MAP_LANGUAGE_AUTO or a tag; country: that of the map the names come from, two
 * capital letters after ISO 3166-1, "" = the map file does not say. A country whose language
 * the app has no line for, or none, gets the language of the instructions: one voice. A new
 * language is a line in MAP_LANGUAGES and its countries here.
 */
internal fun nameLanguage(setting: String, country: String): String =
    if (setting != MAP_LANGUAGE_AUTO) setting
    else when (country) {
        "DE", "AT", "LI" -> "de"
        else -> MAP_LANGUAGES[0].tag
    }

/** a piece of an announcement: words of the core, or a text of the map (a road's name or number) */
class Spoken(val text: String, val fromMap: Boolean)

/**
 * An announcement in the pieces that are spoken one after the other. The core puts each text
 * of the map between two marks (Native.SAY_NAME, SAY_NAME_END); they are taken out here. The
 * full stop or comma after a map text stays with it, so that the sentence ends in its voice
 * and no piece begins with a sign. Marks out of order do no harm: a piece is then spoken in
 * the other voice.
 */
internal fun spokenPieces(say: String): List<Spoken> {
    val out = ArrayList<Spoken>()
    val piece = StringBuilder()
    var fromMap = false
    fun end() {
        var t = piece.toString()
        piece.setLength(0)
        if (!fromMap && out.isNotEmpty()) {
            // what stands before the first word belongs to the piece before
            val signs = t.takeWhile { !it.isLetterOrDigit() }
            val last = out.removeAt(out.size - 1)
            out.add(Spoken(last.text + signs.trimEnd(), last.fromMap))
            t = t.drop(signs.length)
        }
        if (t.any { it.isLetterOrDigit() }) out.add(Spoken(t, fromMap))
    }
    for (c in say) when (c.code) {
        Native.SAY_NAME -> { end(); fromMap = true }
        Native.SAY_NAME_END -> { end(); fromMap = false }
        else -> piece.append(c)
    }
    end()
    return out
}

/**
 * Spoken announcements (Android's text to speech). The core decides what is said and when
 * (AppState.say, counted by saySeq); here it is spoken: the instructions in English, the
 * texts of the map in the language chosen for them, each piece handed to the engine with its
 * own voice (the engine cannot change the language within one piece). What goes wrong is
 * told through 'notice', on the main thread, so that a silent voice is noticed.
 *
 * Other audio (music, a podcast) is asked to be quiet for an announcement, from LEAD_MS
 * before it to TAIL_MS after it (Android's audio focus, "may duck"). How it answers is the
 * system's and the playing app's: music usually gets quieter, spoken content usually pauses.
 * Everything here runs on the main thread; the engine's calls come back on another and are
 * handed over.
 *
 * The voice can be made louder than the engine delivers it (Settings.voiceBoostDb): the
 * engine plays in an audio session of ours, and Android's LoudnessEnhancer on that session
 * raises the level and holds the peaks back. An engine's own volume setting above normal
 * may crackle instead: SherpaTTS, for one, converts to 16 bit without a limit.
 */
class Speech(private val ctx: Context, private val notice: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var lastSeq = -1L
    private var english: Locale = Locale.UK     // the voice of the instructions
    private var voice: Locale? = null           // the one the engine is set to
    // per tag of MAP_LANGUAGES: its voice, null = the phone has none (said once)
    private val mapVoices = HashMap<String, Locale?>()

    // ---------------------------------------------------------------- other audio made quiet
    private val speechAudio = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val quiet = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAudio).build()
    private var quietAsked = false              // asked for, and not given back yet
    private var speakFrom = 0L                  // when the lead is over (uptime)
    private var waiting: Runnable? = null       // the announcement that waits for its lead
    private var lastId = ""                     // the last piece of the announcement being spoken
    private val giveBack = Runnable {
        if (quietAsked) audio.abandonAudioFocusRequest(quiet)
        quietAsked = false
    }

    // ---------------------------------------------------------------- the voice made louder
    // the session the engine plays in: null = the phone gave none, the voice stays as it is
    private val session: Int? = audio.generateAudioSessionId().takeIf { it > 0 }
    private val inSession = Bundle().apply { session?.let { putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, it) } }
    private var enhancer: LoudnessEnhancer? = null
    private var boostDb = 0                     // what the enhancer is set to
    private var boostFailed = false             // said once

    /** the voice from now on: louder by db decibels, 0 = as the engine delivers it */
    private fun boost(db: Int) {
        if (db == boostDb) return
        try {
            if (db <= 0) {
                enhancer?.release()
                enhancer = null
            } else {
                val e = enhancer ?: LoudnessEnhancer(session ?: throw IllegalStateException("no audio session"))
                enhancer = e
                e.setTargetGain(db * 100)       // in millibels
                e.enabled = true
            }
            boostDb = db
        } catch (e: RuntimeException) {         // no such effect on this phone, or it is refused
            enhancer = null
            boostDb = 0
            if (!boostFailed) notice(ctx.getString(R.string.voice_no_boost))
            boostFailed = true
        }
    }

    /** a piece of an announcement as the engine gets it */
    private class Piece(val text: String, val voice: Locale, val id: String)

    /**
     * Speaks the pieces, which cut off what is being said. Other audio is asked to be quiet
     * first and gets LEAD_MS for it; an announcement that follows another at once does not
     * wait again. A refused request (a phone call) changes nothing: it is spoken all the same.
     */
    private fun say(t: TextToSpeech, pieces: List<Piece>) {
        if (pieces.isEmpty()) return
        waiting?.let { main.removeCallbacks(it) }
        main.removeCallbacks(giveBack)
        if (!quietAsked) {
            audio.requestAudioFocus(quiet)
            quietAsked = true
            speakFrom = SystemClock.uptimeMillis() + LEAD_MS
        }
        val now = Runnable {
            waiting = null
            lastId = pieces.last().id
            var spoken = false
            pieces.forEachIndexed { i, p ->
                if (voice != p.voice) { t.language = p.voice; voice = p.voice }
                // the engine takes the voice that is set when a piece is handed over
                spoken = t.speak(p.text, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    inSession, p.id) == TextToSpeech.SUCCESS
            }
            // the end of the last piece gives the quiet back (ended); if the engine never
            // reports it, or did not take the piece, it is given back all the same
            main.postDelayed(giveBack, if (spoken) HOLD_MAX_MS else TAIL_MS)
        }
        waiting = now
        main.postDelayed(now, (speakFrom - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    /** a piece ended, in whatever way: after the last one of the announcement, other audio
     *  may come back, TAIL_MS later */
    private fun ended(id: String) {
        main.post {
            if (id != lastId) return@post       // not the last piece, or cut off by a new announcement
            lastId = ""
            main.removeCallbacks(giveBack)
            main.postDelayed(giveBack, TAIL_MS)
        }
    }

    /** nothing is said and nothing waits any more; other audio comes back at once */
    private fun silence() {
        waiting?.let { main.removeCallbacks(it) }
        waiting = null
        lastId = ""
        main.removeCallbacks(giveBack)
        giveBack.run()
    }

    /** the end of every piece is followed, and one that could not be spoken is reported */
    private val utterances = object : UtteranceProgressListener() {
        override fun onStart(id: String) {}
        override fun onDone(id: String) = ended(id)
        override fun onStop(id: String, interrupted: Boolean) = ended(id)
        @Deprecated("Deprecated in Java")
        override fun onError(id: String) = onError(id, -1)
        override fun onError(id: String, code: Int) {
            ended(id)
            val why = when (code) {
                TextToSpeech.ERROR_SYNTHESIS -> ctx.getString(R.string.voice_err_synthesis)
                TextToSpeech.ERROR_SERVICE -> ctx.getString(R.string.voice_err_service)
                TextToSpeech.ERROR_OUTPUT -> ctx.getString(R.string.voice_err_output)
                TextToSpeech.ERROR_NETWORK, TextToSpeech.ERROR_NETWORK_TIMEOUT -> ctx.getString(R.string.voice_err_network)
                TextToSpeech.ERROR_NOT_INSTALLED_YET -> ctx.getString(R.string.voice_err_not_installed)
                TextToSpeech.ERROR_INVALID_REQUEST -> ctx.getString(R.string.voice_err_request)
                else -> String.format(Locale.US, ctx.getString(R.string.voice_err_code), code)
            }
            main.post { notice(ctx.getString(R.string.voice_failed, why)) }
        }
    }

    init {
        tts = TextToSpeech(ctx) { st ->
            val t = tts ?: return@TextToSpeech
            if (st != TextToSpeech.SUCCESS) {
                notice(String.format(Locale.US, ctx.getString(R.string.tts_not_started), st))
                return@TextToSpeech
            }
            // British English first, then any English voice the phone has
            val lang = listOf(Locale.UK, Locale.US, Locale.ENGLISH).firstOrNull {
                t.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE
            }
            if (lang == null) { notice(ctx.getString(R.string.tts_no_voice)); return@TextToSpeech }
            english = lang
            t.language = lang
            voice = lang
            t.setAudioAttributes(speechAudio)
            t.setOnUtteranceProgressListener(utterances)
            ready = true
        }
    }

    /** a new announcement of the core is spoken once, if the voice is on; one that was there
     *  before the app started is not. mapLanguage: the tag of the language for the map's texts */
    fun announce(s: AppState, on: Boolean, mapLanguage: String, louderDb: Int) {   // the last two: settings
        if (s.saySeq == lastSeq) return
        val first = lastSeq < 0
        lastSeq = s.saySeq
        if (first || !on || s.say.isEmpty() || !ready) return
        val t = tts ?: return
        boost(louderDb)
        val mapVoice = mapVoice(t, nameLanguage(mapLanguage, s.sayCountry))
        if (mapVoice == null) {
            // one voice for all of it: the text without its marks in one piece, as the engine
            // speaks a sentence best
            val all = s.say.filter { it.code != Native.SAY_NAME && it.code != Native.SAY_NAME_END }
            say(t, listOf(Piece(all, english, "minimap-${s.saySeq}")).filter { it.text.isNotBlank() })
            return
        }
        // each piece in its voice: the first cuts off what is being said, the others wait for their turn
        say(t, spokenPieces(s.say).mapIndexed { i, p ->
            Piece(p.text, if (p.fromMap) mapVoice else english, "minimap-${s.saySeq}-$i")
        }.filter { it.text.isNotBlank() })
    }

    /** the voice for the map's texts; null = that of the instructions (the language is the
     *  same, or the phone has no voice for it, which is told once) */
    private fun mapVoice(t: TextToSpeech, tag: String): Locale? {
        if (tag == MAP_LANGUAGES[0].tag) return null
        return mapVoices.getOrPut(tag) {
            val l = Locale.forLanguageTag(tag)
            if (t.isLanguageAvailable(l) >= TextToSpeech.LANG_AVAILABLE) l
            else {
                val name = MAP_LANGUAGES.firstOrNull { it.tag == tag }?.let { ctx.getString(it.title) } ?: tag
                notice(ctx.getString(R.string.voice_no_map_language, name))
                null
            }
        }
    }

    /** what is being said is cut off */
    fun stop() {
        silence()
        tts?.stop()
    }

    fun shutdown() {
        silence()
        tts?.shutdown()
        tts = null
        boost(0)
    }

    private companion object {
        const val LEAD_MS = 500L            // other audio is quiet this long before the voice begins
        const val TAIL_MS = 500L            // and this long after it ended
        const val HOLD_MAX_MS = 60_000L     // an announcement whose end is never reported
    }
}
