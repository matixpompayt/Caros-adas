package pl.mati.caros.adas.core

/**
 * Automatyczne znalezienie krawędzi maski.
 * W czasie jazdy droga w obrazie ciągle się zmienia, a maska (i wszystko przyklejone do auta) stoi.
 * Krawędź maski to ostra, nieruchoma krawędź w obrazie uśrednionym z wielu klatek (droga się rozmywa),
 * nad którą obraz się rusza, a pod którą mniej. Lśniąca maska odbija otoczenie i też „się rusza”, więc samo
 * kryterium ruchu łapało za nisko (np. 0,93 zamiast 0,86) – ruch jest tylko kryterium pomocniczym.
 * Brak takiej krawędzi: gdy stara metoda (pas nieruchomych rzędów od dołu) też nic nie widzi – maski nie widać,
 * w przeciwnym razie zostaje poprzednie ustawienie.
 */
class BonnetCalib {

    var running = false
        private set
    var progress = 0f
        private set
    /** wynik: ułamek wysokości obrazu (1.0 = maski nie widać) */
    var result: Float? = null
        private set
    /** zakończono bez wyniku, bo było za ciemno (zostaje poprzednie ustawienie) */
    var tooDark = false
        private set
    private var dark = 0

    private var prev = ByteArray(0)
    private var diff = DoubleArray(0)
    private var sum = LongArray(0)
    private var frames = 0
    private var w = 0
    private var h = 0

    fun start() {
        running = true
        progress = 0f
        result = null
        frames = 0
        dark = 0
        tooDark = false
        prev = ByteArray(0)
    }

    fun cancel() { running = false }

    /** [speedKmh] null = nieznana (test z filmu) */
    fun feed(yPlane: ByteArray, width: Int, height: Int, speedKmh: Float?): Float? {
        if (!running) return null
        if (speedKmh != null && speedKmh < 30f) return null
        if (skyLuma(yPlane, width, height) < DARK) {
            if (++dark > NEED * 2) { running = false; tooDark = true; progress = 1f }
            return null
        }
        val cols = width / STEP
        if (width != w || height != h || prev.size != cols * height) {
            w = width; h = height
            prev = ByteArray(cols * height)
            diff = DoubleArray(height)
            sum = LongArray(cols * height)
            sample(yPlane, prev)
            frames = 0
            return null
        }
        val y0 = (h * 0.4f).toInt()
        for (y in y0 until h) {
            var s = 0
            val row = y * w
            val pr = y * cols
            for (c in 0 until cols) {
                val v = yPlane[row + c * STEP].toInt() and 0xFF
                val p = prev[pr + c].toInt() and 0xFF
                s += if (v > p) v - p else p - v
                prev[pr + c] = v.toByte()
                sum[pr + c] += v.toLong()
            }
            diff[y] += s.toDouble() / cols
        }
        frames++
        progress = (frames / NEED.toFloat()).coerceAtMost(1f)
        if (frames < NEED) return null

        running = false
        result = edge(y0)
        return result
    }

    private fun skyLuma(y: ByteArray, width: Int, height: Int): Int {
        var s = 0L; var n = 0
        var r = (height * 0.05f).toInt()
        while (r < (height * 0.3f).toInt()) {
            var c = width / 6
            while (c < width * 5 / 6) { s += y[r * width + c].toInt() and 0xFF; n++; c += 8 }
            r += 4
        }
        return if (n == 0) 255 else (s / n).toInt()
    }

    private fun sample(y: ByteArray, out: ByteArray) {
        val cols = w / STEP
        for (r in 0 until h) for (c in 0 until cols) out[r * cols + c] = y[r * w + c * STEP]
    }

    /** null = krawędzi nie znaleziono pewnie – zostaje poprzednie ustawienie (stara metoda z samego ruchu
     *  łapała tu deskę rozdzielczą ~0,93, dlatego zostaje tylko jako ostateczność, gdy maski w ogóle nie widać) */
    private fun edge(y0: Int): Float? {
        staticEdge(y0)?.let { return it }
        val m = motionEdge(y0)
        return if (m >= 0.99f) m else null
    }

    /** najwyższa ostra krawędź w obrazie średnim (środkowa połowa szerokości) ze spadkiem ruchu pod nią */
    private fun staticEdge(y0: Int): Float? {
        val cols = w / STEP
        val c0 = cols / 4; val c1 = cols * 3 / 4
        val from = maxOf(y0, (h * 0.7f).toInt()) + 3
        val to = h - 9
        if (to <= from) return null
        val e = DoubleArray(h)
        for (y in from until to) {
            var s = 0.0
            for (c in c0 until c1) s += kotlin.math.abs((sum[(y + 2) * cols + c] - sum[(y - 2) * cols + c]).toDouble())
            e[y] = s / ((c1 - c0) * frames.coerceAtLeast(1))
        }
        val med = (from until to).map { e[it] }.sorted().let { it[it.size / 2] }
        val roadMed = (((h * 0.5f).toInt()) until ((h * 0.7f).toInt())).map { diff[it] }.sorted().let { it[it.size / 2] }
        if (med <= 0.0) return null
        for (y in from + 1 until to - 1) {
            if (e[y] < 1.5 * med || e[y] < 2.5) continue
            // lokalne maksimum
            if (e[y] < e[y - 1] || e[y] < e[y + 1]) continue
            val above = (y - 8..y - 3).map { diff[it] }.average()
            val below = (y + 3..minOf(h - 1, y + 8)).map { diff[it] }.average()
            // pod krawędzią maski obraz rusza się dużo mniej niż droga (na nagraniach ≤ 0,31 ruchu drogi);
            // odbicie deski rozdzielczej w szybie (stała ciemna smuga w ~0,71) ma pod sobą jeszcze drogę (≥ 0,36)
            if (below < roadMed * 0.33 && above > below * 1.1) return (y.toFloat() / h).coerceIn(0.55f, 1f)
        }
        return null
    }

    private fun motionEdge(y0: Int): Float {
        // ruch drogi: mediana rzędów w środkowym pasie obrazu
        val road = (((h * 0.5f).toInt()) until ((h * 0.7f).toInt())).map { diff[it] }.sorted()
        val med = road[road.size / 2]
        if (med <= 0.0) return 1f
        val thr = med * 0.3
        var top = h
        var miss = 0
        var y = h - 1
        while (y >= y0) {
            if (diff[y] < thr) { top = y; miss = 0 }
            else if (++miss > 3) break
            y--
        }
        if (h - top < h * 0.02f) return 1f                // pas za cienki – maski nie widać
        return (top.toFloat() / h).coerceIn(0.55f, 1f)
    }

    companion object {
        const val STEP = 4
        const val NEED = 90
        /** jasność nieba (rzędy 5–30%) poniżej tej wartości = noc, maski nie widać wyraźnie */
        const val DARK = 80
    }
}
