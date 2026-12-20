package pl.mati.caros.adas

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import pl.mati.caros.adas.core.Alert
import java.util.Locale

class AlertPlayer(ctx: Context) {

    private val tone: ToneGenerator? = try { ToneGenerator(AudioManager.STREAM_MUSIC, 100) } catch (_: Exception) { null }
    private val main = Handler(Looper.getMainLooper())
    private var ttsReady = false
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(ctx.applicationContext) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) tts.language = Locale("pl", "PL")
        }
    }

    var voice = true
    /** ostrzeżenia wyłączone (kafelek w CAR OS) – cisza, kamera i nagrywanie działają dalej */
    @Volatile var muted = false

    /** gra najważniejszy z alertów */
    fun play(fired: Set<Alert>) {
        if (muted) return
        val a = fired.maxByOrNull { it.priority } ?: return
        main.post {
            when (a) {
                Alert.FCW, Alert.PEDESTRIAN, Alert.CUT_IN -> {
                    // 3 szybkie, głośne piknięcia
                    for (k in 0 until 3) main.postDelayed({ tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 180) }, k * 220L)
                }
                Alert.LDW_LEFT, Alert.LDW_RIGHT -> {
                    tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                }
                Alert.HEADWAY -> tone?.startTone(ToneGenerator.TONE_PROP_ACK, 250)
                Alert.LEAD_MOVED, Alert.GREEN_LIGHT -> tone?.startTone(ToneGenerator.TONE_PROP_PROMPT, 400)
                Alert.SPEEDING, Alert.STOP_SIGN, Alert.CURVE_LEFT, Alert.CURVE_RIGHT -> tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                Alert.ISLAND, Alert.ROUNDABOUT, Alert.CROSSWALK -> tone?.startTone(ToneGenerator.TONE_PROP_ACK, 180)
            }
            if (voice && ttsReady) {
                val text = when (a) {
                    Alert.FCW -> "Uwaga, hamuj"
                    Alert.PEDESTRIAN -> "Uwaga, pieszy"
                    Alert.CUT_IN -> "Uwaga, wjeżdża"
                    Alert.LDW_LEFT, Alert.LDW_RIGHT -> null   // przy pasie sam dźwięk, mowa by męczyła
                    Alert.HEADWAY -> "Zachowaj odstęp"
                    Alert.LEAD_MOVED -> "Ruszaj"
                    Alert.GREEN_LIGHT -> "Zielone"
                    Alert.SPEEDING -> "Za szybko"
                    Alert.STOP_SIGN -> "Znak stop"
                    Alert.CURVE_LEFT -> "Zakręt w lewo, zwolnij"
                    Alert.CURVE_RIGHT -> "Zakręt w prawo, zwolnij"
                    Alert.ISLAND -> "Uwaga, wysepka"
                    Alert.ROUNDABOUT -> "Rondo"
                    Alert.CROSSWALK -> "Przejście dla pieszych"
                }
                if (text != null) main.postDelayed({ tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "adas") }, 450)
            }
        }
    }

    /** sam komunikat głosowy (np. nowe ograniczenie) */
    fun say(text: String) {
        if (muted) return
        main.post {
            tone?.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            if (voice && ttsReady) main.postDelayed({ tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "adas-say") }, 250)
        }
    }

    fun release() {
        tone?.release()
        tts.shutdown()
    }
}
