package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Automatyczne ustawienie horyzontu z linii pasa.
 *
 * Linie pasa na prostej drodze są równoległe, więc w obrazie przecinają się w punkcie zbiegu,
 * który leży na horyzoncie. Prosta w obrazie pozostaje prostą po przeliczeniu na ziemię przy dowolnym
 * (nawet złym) horyzoncie, więc punkt zbiegu liczony z obrazów wykrytych linii nie zależy od
 * aktualnego ustawienia. Zbieramy go z wielu klatek na prostej i bierzemy medianę.
 *
 * Wcześniejsza wersja przesuwała horyzont na bieżąco, aż linie na ziemi wyszły równoległe – w mieście
 * (poszerzenia, pasy do skrętu, krawężniki) potrafiła odjechać do 0,32 i ciągnąć za sobą wykrywanie pasa.
 * Teraz horyzont zmienia się w trakcie najwyżej zgrubnie (gdy pierwsze 60 próbek zgodnie pokazuje inne
 * miejsce), a próbki biorą się tylko z linii zmierzonych samodzielnie (nie „równoległych do drugiej”).
 */
class AutoCalib {

    var running = false
        private set
    /** 0..1 */
    var progress = 0f
        private set
    /** wynik po zakończeniu (ułamek wysokości obrazu) */
    var result: Float? = null
        private set
    var hint = ""
        private set

    private val samples = ArrayList<Float>()
    private var frames = 0
    private var lastT = 0L

    fun start(@Suppress("UNUSED_PARAMETER") currentHorizon: Float) {
        running = true
        progress = 0f
        result = null
        samples.clear()
        frames = 0
        lastT = 0L
        hint = "Jedź prosto środkiem pasa (od 60 km/h)"
    }

    fun cancel() { running = false; hint = "" }

    /**
     * Jedna klatka. Zwraca nowy horyzont: po zakończeniu wynik (wtedy też [result]), w trakcie –
     * rzadko – zgrubną poprawkę do zastosowania od razu (gdy [running] dalej true); zwykle null.
     * [speedKmh] null = nieznana (np. test z filmu) – wtedy nie blokujemy.
     */
    fun feed(lanes: LaneDetector.Result, cam: Cam, speedKmh: Float?, tMs: Long = 0L): Float? {
        if (!running) return null
        frames++
        if (frames > GIVE_UP && samples.size < NEED / 3) {
            running = false
            hint = ""
            return null
        }
        val l = lanes.left
        val r = lanes.right
        if (speedKmh != null && speedKmh < MIN_KMH) { hint = "Kalibracja od ${MIN_KMH.toInt()} km/h"; return null }
        if (l == null || r == null || l.derived || r.derived) { hint = "Szukam obu linii pasa…"; return null }
        // kształt obu linii musi być zmierzony samodzielnie od kilku klatek: linia „równoległa do drugiej”
        // zbiega się dokładnie na obecnym horyzoncie i utrwalałaby błędne ustawienie
        if (lanes.leftFresh < FRESH || lanes.rightFresh < FRESH) return null
        if (abs(l.c) > 0.0012f || abs(r.c) > 0.0012f) { hint = "Zakręt – czekam na prostą"; return null }
        val width = r.a - l.a
        if (width < 2.4f || width > 4.6f) { hint = "Jedź środkiem pasa"; return null }
        if (l.a > -0.5f || r.a < 0.5f) { hint = "Jedź środkiem pasa"; return null }
        hint = "Jedź prosto środkiem pasa"
        // co najmniej 80 ms między próbkami – kolejne klatki są prawie identyczne
        if (tMs != 0L && tMs - lastT < 80L) return null

        // punkt przecięcia obu prostych w obrazie
        val (x1, y1, x2, y2) = seg(l, cam) ?: return null
        val (x3, y3, x4, y4) = seg(r, cam) ?: return null
        val den = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        if (abs(den) < 1e-3f) return null
        val t = ((x1 - x3) * (y3 - y4) - (y1 - y3) * (x3 - x4)) / den
        val px = x1 + t * (x2 - x1)
        val py = y1 + t * (y2 - y1)
        // punkt zbiegu w rozsądnym miejscu: w środkowej części szerokości, w środkowej części wysokości
        if (px < cam.w * 0.2f || px > cam.w * 0.8f) return null
        val frac = py / cam.h
        if (frac < 0.2f || frac > 0.75f) return null
        lastT = tMs
        samples += frac
        progress = (samples.size / NEED.toFloat()).coerceAtMost(1f)
        // zgrubny krok: przy mocno złym horyzoncie wykrywanie pasa słabnie i próbek przybywa wolno –
        // gdy już pierwsze próbki zgodnie pokazują inne miejsce, ustawiamy je od razu i zbieramy od nowa
        if (samples.size == COARSE) {
            val (m, spread) = shorth(samples)
            val cur = cam.yh / cam.h
            if (abs(m - cur) > 0.015f && spread < 0.03f) {
                samples.clear()
                progress = 0f
                hint = "Poprawiam horyzont – jedź dalej prosto"
                return m
            }
        }
        if (samples.size < NEED) return null

        // najkrótszy przedział z połową próbek – odcina dołki i górki drogi (wiadukty, przejazdy),
        // gdzie punkt zbiegu naprawdę ucieka, i pary linii, które nie są równoległe (poszerzenia, pasy do skrętu)
        val (med, iqr) = shorth(samples)
        if (iqr > MAX_IQR) {
            // za duży rozrzut – wyrzuć starszą połowę i zbieraj dalej
            val keep = samples.takeLast(NEED / 2)
            samples.clear(); samples.addAll(keep)
            progress = samples.size / NEED.toFloat()
            hint = "Niestabilnie – jedź dalej prosto"
            return null
        }
        result = med
        running = false
        hint = ""
        return med
    }

    /** środek i szerokość najkrótszego przedziału z połową próbek */
    private fun shorth(v: List<Float>): Pair<Float, Float> {
        val s = v.sorted()
        val half = s.size / 2
        var best = 0
        for (k in 0 until s.size - half) if (s[k + half] - s[k] < s[best + half] - s[best]) best = k
        return s[best + half / 2] to (s[best + half] - s[best])
    }

    /** odcinek linii w obrazie w zakresie, gdzie była rzeczywiście wykryta */
    private fun seg(ln: LaneLine, cam: Cam): FloatArray? {
        val z1 = max(ln.zMin, 5f)
        val z2 = min(ln.zMax, 22f)
        if (z2 - z1 < 6f) return null
        val p = cam.toImage(ln.xAt(z1), z1)
        val q = cam.toImage(ln.xAt(z2), z2)
        return floatArrayOf(p.x, p.y, q.x, q.y)
    }

    companion object {
        const val NEED = 250
        const val FRESH = 8
        const val COARSE = 60
        const val MIN_KMH = 60f
        const val MAX_IQR = 0.025f
        /** po tylu klatkach bez wystarczającej liczby próbek kończymy bez zmiany */
        const val GIVE_UP = 20 * 60 * 5
    }
}
