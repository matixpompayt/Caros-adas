package pl.mati.caros.adas.core

/**
 * Automatyczne znalezienie krawędzi maski.
 * W czasie jazdy droga w obrazie ciągle się zmienia, a maska (i wszystko przyklejone do auta) stoi.
 * Liczymy dla każdego rzędu średnią zmianę jasności między klatkami; od dołu w górę idą rzędy
 * „nieruchome” – ich górna granica to początek maski. Brak takiego pasa = maski nie widać.
 */
class BonnetCalib {

    var running = false
        private set
    var progress = 0f
        private set
    /** wynik: ułamek wysokości obrazu (1.0 = maski nie widać) */
    var result: Float? = null
        private set

    private var prev = ByteArray(0)
    private var diff = DoubleArray(0)
    private var frames = 0
    private var w = 0
    private var h = 0

    fun start() {
        running = true
        progress = 0f
        result = null
        frames = 0
        prev = ByteArray(0)
    }

    fun cancel() { running = false }

    /** [speedKmh] null = nieznana (test z filmu) */
    fun feed(yPlane: ByteArray, width: Int, height: Int, speedKmh: Float?): Float? {
        if (!running) return null
        if (speedKmh != null && speedKmh < 15f) return null
        val cols = width / STEP
        if (width != w || height != h || prev.size != cols * height) {
            w = width; h = height
            prev = ByteArray(cols * height)
            diff = DoubleArray(height)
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

    private fun sample(y: ByteArray, out: ByteArray) {
        val cols = w / STEP
        for (r in 0 until h) for (c in 0 until cols) out[r * cols + c] = y[r * w + c * STEP]
    }

    private fun edge(y0: Int): Float {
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
        const val NEED = 45
    }
}
