package pl.mati.caros.adas.core

/** Kolor sygnalizatora z wycinka klatki NV21 (ramka z detektora, klasa COCO 9). */
object TrafficLight {
    const val UNKNOWN = 0
    const val RED = 1
    const val YELLOW = 2
    const val GREEN = 3

    fun classify(nv21: ByteArray, w: Int, h: Int, d: Det): Int {
        val l = d.left.toInt().coerceIn(0, w - 1)
        val r = d.right.toInt().coerceIn(l + 1, w)
        val t = d.top.toInt().coerceIn(0, h - 1)
        val b = d.bottom.toInt().coerceIn(t + 1, h)
        val bw = r - l
        val bh = b - t
        if (bw < 3 || bh < 5) return UNKNOWN
        val step = maxOf(1, minOf(bw, bh) / 24)
        var red = 0; var yellow = 0; var green = 0; var total = 0
        var redY = 0f; var greenY = 0f
        val frame = w * h
        var y = t
        while (y < b) {
            val uvRow = frame + (y shr 1) * w
            var x = l
            while (x < r) {
                total++
                val yy = (nv21[y * w + x].toInt() and 0xFF) - 16
                val uvi = uvRow + (x and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val rr = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val gg = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val bb = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                val mx = maxOf(rr, gg, bb)
                val mn = minOf(rr, gg, bb)
                if (mx > 140 && mx - mn > 60) {
                    val rel = (y - t).toFloat() / bh
                    when {
                        rr > 170 && gg > 110 && bb < 120 && rr - gg < 90 && rr >= gg -> yellow++
                        rr > gg + 60 && rr > bb + 40 -> { red++; redY += rel }
                        gg > rr + 40 && gg + 30 >= bb -> { green++; greenY += rel }
                    }
                }
                x += step
            }
            y += step
        }
        val minPix = maxOf(2, total / 60)
        val best = maxOf(red, yellow, green)
        if (best < minPix) return UNKNOWN
        return when (best) {
            // czerwone u góry, zielone u dołu – dodatkowe potwierdzenie przy remisie
            red -> if (green == red && greenY / green > redY / red) GREEN else RED
            green -> GREEN
            else -> YELLOW
        }
    }
}

/** Noc: czy w dolnej części ramki auta świecą czerwone tylne światła (auto przed nami, nie odblask). */
object TailLights {
    fun hasRed(nv21: ByteArray, w: Int, h: Int, d: Det): Boolean {
        val l = d.left.toInt().coerceIn(0, w - 1)
        val r = d.right.toInt().coerceIn(l + 1, w)
        val t = (d.top + (d.bottom - d.top) * 0.25f).toInt().coerceIn(0, h - 1)
        val b = d.bottom.toInt().coerceIn(t + 1, h)
        val step = maxOf(1, (r - l) / 40)
        var red = 0; var total = 0
        val frame = w * h
        var y = t
        while (y < b) {
            val uvRow = frame + (y shr 1) * w
            var x = l
            while (x < r) {
                total++
                val yy = (nv21[y * w + x].toInt() and 0xFF) - 16
                val uvi = uvRow + (x and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val rr = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val gg = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val bb = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                if (rr > 140 && rr > gg + 50 && rr > bb + 40) red++
                x += step
            }
            y += step
        }
        return red >= maxOf(3, total / 300)
    }
}
