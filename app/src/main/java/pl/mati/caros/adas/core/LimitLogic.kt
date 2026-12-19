package pl.mati.caros.adas.core

import kotlin.math.abs

/**
 * Obowiązujące ograniczenie prędkości wg polskich przepisów, z tego co widzi kamera:
 *
 *  - teren: D-42 (obszar zabudowany) → 50 km/h, D-43 (koniec) → 90 km/h (zwykła droga poza miastem),
 *  - znak B-33 („40”, „70”…) ma pierwszeństwo przed terenem, ale obowiązuje tylko do najbliższego
 *    skrzyżowania – skrzyżowanie poznajemy po skręcie (kierunek z GPS zmienia się o ≥ 60° na ≤ 50 m drogi;
 *    to promień do ~50 m – skręt na skrzyżowaniu albo rondo, a nie zakręt drogi, przed którym często stoi „40”),
 *  - B-33 na jednym słupku z D-42 obowiązuje w całym obszarze zabudowanym (aż do D-43, skręty go nie kasują),
 *  - B-33 na jednym słupku z D-43 – zwykły znak (do skrzyżowania),
 *  - zabezpieczenie, gdy kamera przegapi skrzyżowanie albo znak: limit ze znaku wygasa po 5 km
 *    (bez prędkości – po 10 min), z D-42 po 15 km; potem zostaje limit terenu.
 *
 * Tablica D-42/D-43 zgłaszana jest dopiero po jej minięciu, a liczba ze znaku obok czytana jest wcześniej –
 * dlatego znak odczytany ≤ [SAME_POST_MS] przed tablicą traktujemy jak umieszczony na tym samym słupku.
 */
class LimitLogic {

    enum class Area(val kmh: Int) { TOWN(50), RURAL(90) }

    var area: Area? = null
        private set
    private var sign: Int? = null
    private var signAt = 0L
    private var signOdo = 0.0
    /** znak z D-42 – obowiązuje w całym obszarze */
    private var areaWide = false

    /** przejechane metry (z prędkości) */
    var odo = 0.0
        private set
    private var lastT = -1L
    private var speedSeen = false
    private val heads = ArrayDeque<Pair<Double, Float>>()

    fun reset() {
        area = null; sign = null; areaWide = false; heads.clear(); lastT = -1L
    }

    /** obowiązujący limit albo null, gdy nic nie wiadomo */
    fun current(): Int? = sign ?: area?.kmh

    /** skąd jest limit: "znak", "teren" albo null */
    fun source(): String? = when {
        sign != null -> "znak"
        area != null -> "teren"
        else -> null
    }

    /**
     * Co klatkę: licznik drogi, wykrycie skrętu, wygaszanie. [bearing] – kierunek z GPS (stopnie) albo null.
     * Zwraca true, gdy limit ze znaku właśnie skasowano (skręt albo wygaśnięcie).
     */
    fun tick(tMs: Long, kmh: Float?, bearing: Float?): Boolean {
        if (kmh != null) speedSeen = true
        if (lastT >= 0 && kmh != null) {
            val dt = (tMs - lastT).coerceIn(0L, 2000L) / 1000.0
            odo += kmh / 3.6 * dt
        }
        lastT = tMs
        var cleared = false
        // skręt na skrzyżowaniu
        if (bearing != null && kmh != null && kmh > 10f) {
            heads.addLast(odo to bearing)
            while (heads.size > 2 && odo - heads.first().first > TURN_M) heads.removeFirst()
            val turned = heads.any { abs(angle(it.second, bearing)) >= TURN_DEG }
            if (turned) {
                heads.clear()
                if (sign != null && !areaWide) { sign = null; cleared = true }
            }
        }
        // wygaszanie
        val s = sign
        if (s != null) {
            val limitM = if (areaWide) AREA_WIDE_M else SIGN_M
            val expired = if (speedSeen) odo - signOdo > limitM else tMs - signAt > SIGN_MS
            if (expired) { sign = null; areaWide = false; cleared = true }
        }
        return cleared
    }

    /** odczytany znak B-33; true, gdy limit się zmienił */
    fun onSign(tMs: Long, kmh: Int): Boolean {
        val before = current()
        // ten sam znak przeczytany ponownie – odśwież, nie zmieniaj zasięgu
        if (sign == kmh) { signAt = tMs; signOdo = odo; return false }
        sign = kmh; signAt = tMs; signOdo = odo; areaWide = false
        return current() != before
    }

    /** minięta tablica D-42 / D-43; true, gdy limit się zmienił */
    fun onArea(tMs: Long, s: AreaSign): Boolean {
        val before = current()
        val samePost = sign != null && tMs - signAt <= SAME_POST_MS
        when (s) {
            AreaSign.TOWN -> {
                area = Area.TOWN
                if (samePost) { areaWide = true; signOdo = odo } else { sign = null; areaWide = false }
            }
            AreaSign.TOWN_END -> {
                area = Area.RURAL
                if (samePost) { areaWide = false; signOdo = odo } else { sign = null; areaWide = false }
            }
        }
        heads.clear()
        return current() != before
    }

    private fun angle(a: Float, b: Float): Float {
        var d = b - a
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return d
    }

    companion object {
        const val TURN_DEG = 60f
        const val TURN_M = 50.0
        const val SIGN_M = 5000.0
        const val AREA_WIDE_M = 15000.0
        const val SIGN_MS = 10 * 60_000L
        const val SAME_POST_MS = 6000L
    }
}
