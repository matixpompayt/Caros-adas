package pl.mati.caros.adas.core

/**
 * B-34 (koniec ograniczenia prędkości) i B-42 (koniec zakazów): biała okrągła tarcza z czarnym obwodem
 * (bez czerwonej obwódki), przekreślona czarną ukośną linią od prawej góry do lewego dołu
 * (na B-34 pod nią szara liczba).
 *
 * Tak jak D-42: okno w kształcie znaku przesuwane po prawej górnej części obrazu, cechy z obrazów całkowych:
 * jasne ćwiartki poza pasem (lewa góra, prawa dół), ciemno na pasie (prawa góra, środek, lewy dół),
 * rogi okna poza tarczą i otoczenie nie są białe (to tarcza, nie biała tablica ani niebo), zero czerwieni.
 * Potwierdzenie: ślad – kilka trafień kolejno blisko siebie, z rosnącym rozmiarem; zgłoszenie po minięciu.
 */
class EndSigns {

    private var rw = 0; private var rh = 0; private var rx0 = 0; private var ry0 = 0
    private var ib = IntArray(0)   // jasne
    private var id = IntArray(0)   // ciemne
    private var ir = IntArray(0)   // czerwone
    private var maxBottom = Int.MAX_VALUE

    data class Hit(val left: Int, val top: Int, val size: Int, val score: Float)

    private val track = ArrayList<Hit>()
    private var lastT = 0L
    private var lastFired = Long.MIN_VALUE / 2

    val tracking get() = track.isNotEmpty()

    fun reset() { track.clear(); lastFired = Long.MIN_VALUE / 2 }

    /** zwraca znak raz – gdy jego ślad się skończy (minęliśmy go) i był pewny */
    fun process(nv21: ByteArray, w: Int, h: Int, tMs: Long, horizonY: Int = h): Hit? {
        val raw = find(nv21, w, h, horizonY).maxByOrNull { it.score }
        var out: Hit? = null
        if (raw != null) {
            val last = track.lastOrNull()
            if (last != null && !near(last, raw)) { out = finish(); track.clear() }
            track += raw
            lastT = tMs
        } else if (track.isNotEmpty() && tMs - lastT > GONE_MS) {
            out = finish(); track.clear()
        }
        if (out != null && tMs - lastFired < 10_000L) return null
        if (out != null) lastFired = tMs
        return out
    }

    private fun finish(): Hit? {
        if (track.size < CONFIRM) return null
        val big = track.maxByOrNull { it.size } ?: return null
        val small = track.minOf { it.size }
        // znak przy drodze rośnie, gdy się zbliżamy, i to równo (gałęzie na niebie – skaczą)
        if (big.size < 22 || big.size < small * 1.5f) return null
        var up = 0
        for (k in 1 until track.size) if (track[k].size >= track[k - 1].size) up++
        if (up < (track.size - 1) * 0.75f) return null
        if (track.maxOf { it.score } < MIN_SCORE + 0.05f) return null
        return big
    }

    private fun near(a: Hit, b: Hit): Boolean {
        val d = kotlin.math.hypot((a.left + a.size / 2 - b.left - b.size / 2).toDouble(), (a.top + a.size / 2 - b.top - b.size / 2).toDouble())
        val sz = maxOf(a.size, b.size)
        return d < sz * 1.2 + 12 && b.size < a.size * 2.2f && a.size < b.size * 2.2f
    }

    fun find(nv21: ByteArray, w: Int, h: Int, horizonY: Int = h): List<Hit> {
        integrals(nv21, w, h)
        maxBottom = horizonY + h / 50 - ry0
        val out = ArrayList<Hit>()
        var sf = MIN_S.toFloat()
        while (sf <= MAX_S * w / 640f) {
            val s = sf.toInt()
            val step = maxOf(1, s / 8)
            var y = 1
            while (y + s < rh - 1) {
                var x = 1
                while (x + s < rw - 1) {
                    score(x, y, s)?.let { out += it }
                    x += step
                }
                y += step
            }
            sf *= 1.18f
        }
        out.sortByDescending { it.score }
        val keep = ArrayList<Hit>()
        for (a in out) {
            if (keep.none { kotlin.math.abs(it.left - a.left) < maxOf(it.size, a.size) / 2 && kotlin.math.abs(it.top - a.top) < maxOf(it.size, a.size) / 2 }) keep += a
            if (keep.size >= 3) break
        }
        return keep
    }

    private fun sum(ii: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Int {
        val s = rw + 1
        return ii[y1 * s + x1] - ii[y0 * s + x1] - ii[y1 * s + x0] + ii[y0 * s + x0]
    }

    private fun frac(ii: IntArray, x: Int, y: Int, s: Int, fx0: Float, fy0: Float, fx1: Float, fy1: Float): Float {
        val a = (x + s * fx0).toInt().coerceIn(0, rw); val b = (x + s * fx1).toInt().coerceIn(0, rw)
        val c = (y + s * fy0).toInt().coerceIn(0, rh); val d = (y + s * fy1).toInt().coerceIn(0, rh)
        val n = (b - a) * (d - c)
        return if (n <= 0) 0f else sum(ii, a, c, b, d).toFloat() / n
    }

    private fun score(x: Int, y: Int, s: Int): Hit? {
        if (y + s > maxBottom) return null
        // ćwiartki poza pasem – jasne
        val tl = frac(ib, x, y, s, 0.22f, 0.22f, 0.44f, 0.44f)
        if (tl < 0.6f) return null
        val br = frac(ib, x, y, s, 0.56f, 0.56f, 0.78f, 0.78f)
        if (br < 0.45f) return null
        // pas: prawa góra → środek → lewy dół – ciemno
        val tr = frac(id, x, y, s, 0.6f, 0.2f, 0.76f, 0.36f)
        val mid = frac(id, x, y, s, 0.42f, 0.42f, 0.58f, 0.58f)
        val bl = frac(id, x, y, s, 0.24f, 0.64f, 0.4f, 0.8f)
        if (tr < 0.25f || mid < 0.2f || bl < 0.25f) return null
        // druga przekątna (lewa góra / prawa dół blisko brzegu tarczy) – jasna
        val tlEdge = frac(id, x, y, s, 0.2f, 0.2f, 0.34f, 0.34f)
        val brEdge = frac(id, x, y, s, 0.66f, 0.66f, 0.8f, 0.8f)
        if (tlEdge > 0.15f || brEdge > 0.25f) return null
        // rogi okna (poza tarczą) – nie białe; otoczenie – nie białe
        val corners = (frac(ib, x, y, s, 0f, 0f, 0.1f, 0.1f) + frac(ib, x, y, s, 0.9f, 0f, 1f, 0.1f) +
            frac(ib, x, y, s, 0f, 0.9f, 0.1f, 1f) + frac(ib, x, y, s, 0.9f, 0.9f, 1f, 1f)) / 4f
        if (corners > 0.5f) return null
        val ring = (frac(ib, x, y, s, -0.3f, 0.2f, -0.05f, 0.8f) + frac(ib, x, y, s, 1.05f, 0.2f, 1.3f, 0.8f) +
            frac(ib, x, y, s, 0.2f, -0.3f, 0.8f, -0.05f)) / 3f
        if (ring > 0.45f) return null
        // brzegi tarczy na osiach – jasne (biała tarcza, nie ciemny pierścień)
        val edges = (frac(ib, x, y, s, 0.4f, 0.04f, 0.6f, 0.14f) + frac(ib, x, y, s, 0.04f, 0.4f, 0.14f, 0.6f) +
            frac(ib, x, y, s, 0.86f, 0.4f, 0.96f, 0.6f) + frac(ib, x, y, s, 0.4f, 0.86f, 0.6f, 0.96f)) / 4f
        if (edges < 0.45f) return null
        // bez czerwieni (to nie B-33, nie D-43)
        if (frac(ir, x, y, s, -0.1f, -0.1f, 1.1f, 1.1f) > 0.02f) return null
        // czyste ćwiartki poza pasem (gałęzie na niebie mają tu ciemne kreski)
        if (frac(id, x, y, s, 0.22f, 0.22f, 0.44f, 0.44f) > 0.05f || frac(id, x, y, s, 0.56f, 0.56f, 0.78f, 0.78f) > 0.08f) return null
        val sc = (tl + br + minOf(1f, tr * 1.5f) + minOf(1f, bl * 1.5f) + (1f - corners) + (1f - ring) + edges) / 7f
        if (sc < MIN_SCORE) return null
        if (!geometry(x, y, s)) return null
        return Hit(x + rx0, y + ry0, s, sc)
    }

    /** do testów: cechy okna w pikselach klatki */
    fun debugAt(nv21: ByteArray, w: Int, h: Int, fx: Int, fy: Int, s: Int): String {
        integrals(nv21, w, h)
        val x = fx - rx0; val y = fy - ry0
        fun f(ii: IntArray, a: Float, b: Float, c: Float, d: Float) = "%.2f".format(frac(ii, x, y, s, a, b, c, d))
        return "tl=${f(ib, 0.22f, 0.22f, 0.44f, 0.44f)} br=${f(ib, 0.56f, 0.56f, 0.78f, 0.78f)} tr=${f(id, 0.6f, 0.2f, 0.76f, 0.36f)} mid=${f(id, 0.42f, 0.42f, 0.58f, 0.58f)} bl=${f(id, 0.24f, 0.64f, 0.4f, 0.8f)} tlE=${f(id, 0.2f, 0.2f, 0.34f, 0.34f)} brE=${f(id, 0.66f, 0.66f, 0.8f, 0.8f)} edgeTop=${f(ib, 0.4f, 0.04f, 0.6f, 0.14f)} ring=${f(ib, -0.3f, 0.2f, -0.05f, 0.8f)}"
    }

    private var yPlane = ByteArray(0)
    private var fw = 0

    /**
     * Kształt z pikseli: wzdłuż przekątnej prawa góra → lewy dół ciemno (pasy), na drugiej przekątnej
     * (poza środkiem) jasno, na obwodzie tarczy (r = 0,78) jasno poza miejscami, gdzie przechodzi pas.
     */
    private fun geometry(x: Int, y: Int, s: Int): Boolean {
        fun yAt(fx: Float, fy: Float): Int {
            val px = (x + rx0 + fx * s).toInt().coerceIn(0, fw - 1); val py = (y + ry0 + fy * s).toInt()
            return yPlane[py * fw + px].toInt() and 0xFF
        }
        // jasność tarczy – mediana z punktów kontrolnych
        val bright = intArrayOf(yAt(0.32f, 0.32f), yAt(0.68f, 0.68f), yAt(0.25f, 0.4f), yAt(0.4f, 0.25f), yAt(0.75f, 0.6f), yAt(0.6f, 0.75f)).sorted()[2]
        if (bright < 140) return false
        // przekątna z pasami: ciemne (min z 3 sąsiednich punktów w poprzek pasa)
        var dark = 0
        for (k in 0 until 6) {
            val q = 0.15f + k * 0.14f
            val cx = 0.78f - 0.56f * q; val cy = 0.22f + 0.56f * q
            val d = 0.03f
            val m = minOf(yAt(cx, cy), yAt(cx - d, cy - d), yAt(cx + d, cy + d))
            if (m < bright - 55) dark++
        }
        if (DBG) System.err.println("geo s=$s bright=$bright dark=$dark")
        if (dark < 5) return false
        // linia jest cienka: obok niej (w poprzek, ±0,16 okna) znowu jasna tarcza – pień drzewa / masa gałęzi nie
        var side = 0; var sn = 0
        for (q in floatArrayOf(0.12f, 0.24f, 0.76f, 0.88f)) {
            val cx = 0.78f - 0.56f * q; val cy = 0.22f + 0.56f * q
            for (o in floatArrayOf(-0.16f, 0.16f)) {
                sn++
                if (yAt(cx + o * 0.707f, cy + o * 0.707f) > bright - 35) side++
            }
        }
        if (DBG) System.err.println("   side=$side/$sn")
        if (side < sn - 1) return false
        // obwód tarczy poza pasem – jasny
        var ok = 0; var n = 0
        for (deg in listOf(100, 130, 160, 190, 280, 310, 340, 10)) {
            val a = Math.toRadians(deg.toDouble())
            val fx = 0.5f + 0.36f * kotlin.math.cos(a).toFloat(); val fy = 0.5f - 0.36f * kotlin.math.sin(a).toFloat()
            n++
            if (yAt(fx, fy) > bright - 35) ok++
        }
        if (DBG) System.err.println("   ok=$ok/$n")
        if (ok < n - 2) return false
        // brzeg tarczy: B-34/B-42 mają czarny obwód – na promieniu 0,47–0,58 okna ciemniej niż tarcza
        // w większości kierunków (także na tle nieba; gałęzie na niebie takiego pierścienia nie dają)
        var edge = 0
        for (deg in listOf(0, 45, 90, 135, 180, 225, 270, 315)) {
            val a = Math.toRadians(deg.toDouble())
            var m = 255
            for (r in floatArrayOf(0.47f, 0.52f, 0.58f)) {
                val fx = 0.5f + r * kotlin.math.cos(a).toFloat(); val fy = 0.5f - r * kotlin.math.sin(a).toFloat()
                if (y + fy * s < 0 || y + fy * s >= rh) continue
                m = minOf(m, yAt(fx, fy))
            }
            if (m < bright - 40) edge++
        }
        if (DBG) System.err.println("   edge=$edge")
        return edge >= 5
    }

    private fun integrals(nv21: ByteArray, w: Int, h: Int) {
        rx0 = (w * X0).toInt(); ry0 = (h * Y0).toInt()
        val nrw = w - rx0; val nrh = (h * Y1).toInt() - ry0
        if (nrw != rw || nrh != rh) {
            rw = nrw; rh = nrh
            ib = IntArray((rw + 1) * (rh + 1)); id = IntArray(ib.size); ir = IntArray(ib.size)
        }
        yPlane = nv21; fw = w
        val frame = w * h
        val s = rw + 1
        for (yy in 0 until rh) {
            var rowB = 0; var rowD = 0; var rowR = 0
            val fy = yy + ry0
            val uvRow = frame + (fy shr 1) * w
            for (xx in 0 until rw) {
                val fx = xx + rx0
                val yv = nv21[fy * w + fx].toInt() and 0xFF
                val uvi = uvRow + (fx and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                if (yv > 145 && u in -20..18 && v in -18..20) rowB++
                if (yv < 115 && u in -25..25 && v in -25..25) rowD++
                if (v > 22 && v > u + 30 && yv in 40..200) rowR++
                val o = (yy + 1) * s + xx + 1
                ib[o] = ib[o - s] + rowB
                id[o] = id[o - s] + rowD
                ir[o] = ir[o - s] + rowR
            }
        }
    }

    companion object {
        const val X0 = 0.3f
        const val Y0 = 0.08f
        const val Y1 = 0.62f
        const val MIN_S = 16
        const val MAX_S = 80
        const val MIN_SCORE = 0.75f
        const val CONFIRM = 5
        val DBG = System.getenv("EDBG") != null
        const val GONE_MS = 400L
    }
}
