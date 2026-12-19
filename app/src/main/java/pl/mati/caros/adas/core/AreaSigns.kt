package pl.mati.caros.adas.core

/** Tablice obszaru zabudowanego. */
enum class AreaSign(val label: String) {
    TOWN("Obszar zabudowany"),          // D-42
    TOWN_END("Koniec obszaru zabudowanego"), // D-43
}

data class AreaHit(val sign: AreaSign, val left: Int, val top: Int, val right: Int, val bottom: Int, val score: Float) {
    val width get() = right - left
}

/**
 * D-42 / D-43: biała prostokątna tablica, w dolnej części czarna sylwetka miasta, na D-43 czerwony pas
 * ukośnie od lewego dołu do prawego góry.
 *
 * Kolorowe wycinanie białego obszaru nie działa (biała tablica zlewa się z niebem, czerwony pas dzieli ją
 * na kawałki), więc przesuwamy okno w kształcie tablicy po prawej górnej części obrazu, w kilku rozmiarach,
 * i liczymy z obrazów całkowych: ile bieli u góry, ile czerni u dołu, ile czerwieni na przekątnej i czy
 * wokół okna nie jest tak samo (tablica odcina się od tła). Potwierdzenie: ten sam znak w kilku klatkach.
 */
class AreaSigns {

    private var rw = 0; private var rh = 0; private var rx0 = 0; private var ry0 = 0
    private var iw = IntArray(0)   // biel
    private var id = IntArray(0)   // czerń
    private var ir = IntArray(0)   // czerwień
    private var iy = IntArray(0)   // jasność (do dopasowania wzorca)
    private var red = ByteArray(0)
    private var lastFired = -1L
    private var lastSign: AreaSign? = null
    private var maxBottom = Int.MAX_VALUE

    fun reset() { track.clear(); done = false; lastFired = -1L; lastSign = null }

    /** jedno trafienie śladu: surowe okno + dopasowanie do wzorca tablicy (dokładne położenie i korelacja) */
    private class Tr(val hit: AreaHit, val ncc: Float, val end: Boolean)

    private val track = ArrayList<Tr>()
    /** trwa ślad tablicy – wtedy warto analizować każdą klatkę (największe, najbliższe ujęcia rozstrzygają o D-43) */
    val tracking get() = track.isNotEmpty()
    private var lastT = 0L
    private var done = false

    /**
     * Zwraca tablicę raz. Ślad tablicy (kolejne trafienia blisko siebie) kończy się, gdy ją minęliśmy –
     * wtedy decydujemy: wzorzec D-42/D-43 musi pasować (korelacja ≥ [MIN_NCC]) przynajmniej raz z bliska,
     * a rodzaj mówi czerwony pas widoczny na największych ujęciach. D-43 pewne wcześniej – od razu.
     * Same proste cechy (biel u góry, czerń u dołu) łapały ściany domów, rynny i gałęzie na niebie;
     * dopiero dopasowanie do sylwetki z prawdziwych tablic je odsiewa (na nagraniach: tablice ≥ 0,85, reszta ≤ 0,77).
     */
    fun process(nv21: ByteArray, w: Int, h: Int, tMs: Long, horizonY: Int = h): AreaHit? {
        val raw = find(nv21, w, h, horizonY).filter { it.score >= MIN_SCORE }.maxByOrNull { it.score }
        var out: AreaHit? = null
        if (raw != null) {
            val last = track.lastOrNull()
            if (last != null && !near(last.hit, raw)) { out = finish(); track.clear(); done = false }
            val tr = refine(nv21, w, raw)
            track += tr
            lastT = tMs
            if (!done && track.size >= CONFIRM && track.count { it.end && it.ncc >= MIN_NCC } >= 2) {
                done = true
                out = tr.hit.copy(sign = AreaSign.TOWN_END, score = tr.ncc)
            }
        } else if (track.isNotEmpty() && tMs - lastT > GONE_MS) {
            out = finish()
            track.clear(); done = false
        }
        return out?.let { emit(it, tMs) }
    }

    private fun finish(): AreaHit? {
        if (done || track.size < CONFIRM) return null
        val best = track.maxByOrNull { it.ncc } ?: return null
        if (best.ncc < MIN_NCC) return null
        val big = track.filter { it.ncc >= MIN_NCC - 0.1f }.sortedByDescending { it.hit.width }.take(3)
        val sign = if (big.any { it.end }) AreaSign.TOWN_END else AreaSign.TOWN
        return best.hit.copy(sign = sign, score = best.ncc)
    }

    private fun emit(h: AreaHit, tMs: Long): AreaHit? {
        if (h.sign == lastSign && tMs - lastFired < 20_000L) return null
        lastSign = h.sign; lastFired = tMs
        return h
    }

    private val patch = FloatArray(GW * GH)

    /** dokładne dopasowanie okna do wzorców wokół surowego trafienia; zwraca najlepszą korelację i położenie */
    private fun refine(nv21: ByteArray, w: Int, raw: AreaHit): Tr {
        val w0 = raw.width; val h0 = raw.bottom - raw.top
        val lx = raw.left - rx0; val ly = raw.top - ry0
        var best = -1f; var bx = 0; var by = 0; var bw = 0; var bh = 0
        if (w0 >= MIN_REFINE_W) {
            for (sc in SCALES) for (ar in REF_ASPECTS) {
                val ww = (w0 * sc).toInt(); val hh = (ww / ar).toInt()
                if (hh < 8) continue
                val dxr = ww / 4; val dyr = maxOf(1, hh / 4)
                val sx = maxOf(1, ww / 16); val sy = maxOf(1, hh / 12)
                var dy = -dyr
                while (dy <= dyr) {
                    var dx = -dxr
                    while (dx <= dxr) {
                        val x = lx + dx + (w0 - ww) / 2; val y = ly + dy + (h0 - hh) / 2
                        if (x >= 0 && y >= 0 && x + ww <= rw && y + hh <= rh) {
                            val s = match(x, y, ww, hh)
                            if (s > best) { best = s; bx = x; by = y; bw = ww; bh = hh }
                        }
                        dx += sx
                    }
                    dy += sy
                }
            }
        }
        if (best < 0f) return Tr(raw, 0f, raw.sign == AreaSign.TOWN_END)
        // czerwony pas D-43: na przekątnej albo choć trochę czerwieni w środku tablicy (D-42 nie ma jej wcale)
        val redIn = frac(ir, bx, by, bw, bh, 0.05f, 0.08f, 0.95f, 0.92f)
        val end = diagRed(bx, by, bw, bh) > 0.2f || redIn > 0.03f
        val hit = AreaHit(if (end) AreaSign.TOWN_END else AreaSign.TOWN, bx + rx0, by + ry0, bx + bw + rx0, by + bh + ry0, best)
        return Tr(hit, best, end)
    }

    /** korelacja okna (średnie jasności w siatce GW×GH) z lepszym z dwóch wzorców */
    private fun match(x: Int, y: Int, ww: Int, hh: Int): Float {
        var m = 0f
        for (gy in 0 until GH) {
            val y0 = y + gy * hh / GH; val y1 = maxOf(y0 + 1, y + (gy + 1) * hh / GH)
            for (gx in 0 until GW) {
                val x0 = x + gx * ww / GW; val x1 = maxOf(x0 + 1, x + (gx + 1) * ww / GW)
                val v = sum(iy, x0, y0, x1, y1).toFloat() / ((x1 - x0) * (y1 - y0))
                patch[gy * GW + gx] = v; m += v
            }
        }
        m /= patch.size
        var nn = 0f; var a = 0f; var b = 0f
        for (k in patch.indices) { val v = patch[k] - m; nn += v * v; a += v * TPL_TOWN[k]; b += v * TPL_END[k] }
        if (nn <= 1e-3f) return 0f
        return maxOf(a, b) / kotlin.math.sqrt(nn)
    }

    private fun near(a: AreaHit, b: AreaHit): Boolean {
        val d = kotlin.math.hypot(((a.left + a.right) - (b.left + b.right)) / 2.0, ((a.top + a.bottom) - (b.top + b.bottom)) / 2.0)
        val sz = maxOf(a.width, b.width)
        return d < sz * 1.2 + 12 && b.width < a.width * 2.2f && a.width < b.width * 2.2f
    }

    /** kandydaci w klatce bez potwierdzania (najlepszy na miejsce) */
    fun find(nv21: ByteArray, w: Int, h: Int, horizonY: Int = h): List<AreaHit> {
        integrals(nv21, w, h)
        // tablica stoi na słupku nad drogą – jej dół jest nad horyzontem (auta przed nami sięgają pod niego)
        maxBottom = horizonY + h / 50 - ry0
        val out = ArrayList<AreaHit>()
        var sw = MIN_W.toFloat()
        while (sw <= MAX_W * w / 640f) {
            val ww = sw.toInt()
            for (ar in ASPECTS) {
                val hh = (ww / ar).toInt()
                if (hh < 8) continue
                val step = maxOf(1, ww / 10)
                var y = 1
                while (y + hh < rh - 1) {
                    var x = 1
                    while (x + ww < rw - 1) {
                        score(x, y, ww, hh)?.let { out += it }
                        x += step
                    }
                    y += step
                }
            }
            sw *= 1.18f
        }
        // usuń nakładające się, zostaw najlepsze
        out.sortByDescending { it.score }
        val keep = ArrayList<AreaHit>()
        for (a in out) {
            if (keep.none { overlap(it, a) > 0.3f }) keep += a
            if (keep.size >= 4) break
        }
        return keep
    }

    private fun overlap(a: AreaHit, b: AreaHit): Float {
        val ix = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val iy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (ix <= 0 || iy <= 0) return 0f
        val inter = ix.toFloat() * iy
        val ua = (a.right - a.left).toFloat() * (a.bottom - a.top) + (b.right - b.left).toFloat() * (b.bottom - b.top) - inter
        return inter / ua
    }

    private fun sum(ii: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Int {
        val s = rw + 1
        return ii[y1 * s + x1] - ii[y0 * s + x1] - ii[y1 * s + x0] + ii[y0 * s + x0]
    }

    private fun frac(ii: IntArray, x: Int, y: Int, ww: Int, hh: Int, fx0: Float, fy0: Float, fx1: Float, fy1: Float): Float {
        val a = (x + ww * fx0).toInt().coerceIn(0, rw); val b = (x + ww * fx1).toInt().coerceIn(0, rw)
        val c = (y + hh * fy0).toInt().coerceIn(0, rh); val d = (y + hh * fy1).toInt().coerceIn(0, rh)
        val n = (b - a) * (d - c)
        return if (n <= 0) 0f else sum(ii, a, c, b, d).toFloat() / n
    }

    private fun score(x: Int, y: Int, ww: Int, hh: Int): AreaHit? {
        if (y + hh > maxBottom) return null
        // u góry tablicy biało (na D-43 przez prawą górę idzie pas – bierzemy lewą górę i środek)
        val topL = frac(iw, x, y, ww, hh, 0.08f, 0.12f, 0.5f, 0.42f)
        if (topL < 0.75f) return null
        val topR = frac(iw, x, y, ww, hh, 0.5f, 0.12f, 0.92f, 0.42f)
        // u dołu sylwetka: dużo czerni, ale nie sama czerń
        val botD = frac(id, x, y, ww, hh, 0.1f, 0.6f, 0.9f, 0.86f)
        if (botD < 0.28f || botD > 0.9f) return null
        // podstawa sylwetki – pełny ciemny pas (gałęzie na niebie go nie dają)
        val base = frac(id, x, y, ww, hh, 0.12f, 0.7f, 0.88f, 0.84f)
        if (base < 0.5f) return null
        // pod sylwetką biały margines tablicy (zderzak auta ma pod sobą cień i drogę)
        val margin = frac(iw, x, y, ww, hh, 0.1f, 0.88f, 0.9f, 0.97f)
        if (margin < 0.3f) return null
        // nad sylwetką mało czerni (to nie gałęzie na tle nieba)
        val topD = frac(id, x, y, ww, hh, 0.08f, 0.1f, 0.92f, 0.42f)
        if (topD > 0.1f) return null
        // pasy boczne (lewy i prawy brzeg tablicy na wysokości sylwetki) białe
        val sideL = frac(iw, x, y, ww, hh, 0.02f, 0.15f, 0.07f, 0.55f)
        val sideR = frac(iw, x, y, ww, hh, 0.93f, 0.15f, 0.98f, 0.55f)
        if (sideL < 0.35f || sideR < 0.2f) return null
        // tło nad tablicą nie może być tak samo białe (tablica się odcina) – albo ciemniej, albo ramka
        val above = frac(iw, x, y, ww, hh, 0.1f, -0.35f, 0.9f, -0.08f)
        val left = frac(iw, x, y, ww, hh, -0.3f, 0.15f, -0.08f, 0.85f)
        val right = frac(iw, x, y, ww, hh, 1.08f, 0.15f, 1.3f, 0.85f)
        val ring = (above + left + right) / 3f
        if (ring > 0.6f || topL - ring < 0.4f) return null
        // pod tablicą słupek/tło – nie biało
        val below = frac(iw, x, y, ww, hh, 0.1f, 1.08f, 0.9f, 1.3f)
        if (below > 0.6f) return null
        // czerwony pas po przekątnej (D-43)
        val diag = diagRed(x, y, ww, hh)
        val redAll = frac(ir, x, y, ww, hh, 0f, 0f, 1f, 1f)
        // czerwień wokół (obwódka znaku ograniczenia – biała tarcza z czarnymi cyframi wygląda podobnie)
        val redRing = frac(ir, x, y, ww, hh, -0.25f, -0.25f, 1.25f, 1.25f)
        val sign = when {
            diag > 0.2f && topR > 0.4f -> AreaSign.TOWN_END
            diag < 0.06f && redAll < 0.02f && redRing < 0.02f && topR > 0.75f -> AreaSign.TOWN
            else -> return null
        }
        val s = (topL + minOf(topR, 0.9f) + (1f - topD) + base + margin + (1f - ring)) / 6f
        return AreaHit(sign, x + rx0, y + ry0, x + ww + rx0, y + hh + ry0, s)
    }

    /** udział czerwonych pikseli w pasie od lewego dołu do prawego góry */
    private fun diagRed(x: Int, y: Int, ww: Int, hh: Int): Float {
        var hit = 0; var n = 0
        val steps = maxOf(8, ww)
        for (k in 1 until steps) {
            val t = k / steps.toFloat()
            if (t < 0.12f || t > 0.88f) continue
            val px = x + (ww * (0.04f + 0.92f * t)).toInt()
            val py = y + (hh * (0.92f - 0.84f * t)).toInt()
            n++
            var any = false
            val tol = maxOf(1, hh / 10)
            for (dy in -tol..tol) {
                val yy = py + dy
                if (yy < 0 || yy >= rh || px < 0 || px >= rw) continue
                if (red[yy * rw + px].toInt() != 0) { any = true; break }
            }
            if (any) hit++
        }
        return if (n == 0) 0f else hit.toFloat() / n
    }

    private fun integrals(nv21: ByteArray, w: Int, h: Int) {
        rx0 = (w * X0).toInt(); ry0 = (h * Y0).toInt()
        val nrw = w - rx0; val nrh = (h * Y1).toInt() - ry0
        if (nrw != rw || nrh != rh) {
            rw = nrw; rh = nrh
            iw = IntArray((rw + 1) * (rh + 1)); id = IntArray(iw.size); ir = IntArray(iw.size); iy = IntArray(iw.size)
            red = ByteArray(rw * rh)
        }
        // jasność odniesienia: biel tablicy jest jaśniejsza od średniej
        val frame = w * h
        val s = rw + 1
        for (yy in 0 until rh) {
            var rowW = 0; var rowD = 0; var rowR = 0; var rowY = 0
            val fy = yy + ry0
            val uvRow = frame + (fy shr 1) * w
            for (xx in 0 until rw) {
                val fx = xx + rx0
                val yv = nv21[fy * w + fx].toInt() and 0xFF
                val uvi = uvRow + (fx and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val isW = yv > 150 && u in -20..18 && v in -18..20
                val isD = yv < 85 && u in -25..25 && v in -25..25
                val isR = v > 22 && v > u + 30 && yv in 40..200
                if (isW) rowW++
                if (isD) rowD++
                if (isR) rowR++
                rowY += yv
                red[yy * rw + xx] = if (isR) 1 else 0
                val o = (yy + 1) * s + xx + 1
                iw[o] = iw[o - s] + rowW
                id[o] = id[o - s] + rowD
                ir[o] = ir[o - s] + rowR
                iy[o] = iy[o - s] + rowY
            }
        }
    }

    companion object {
        const val X0 = 0.3f
        const val Y0 = 0.08f
        const val Y1 = 0.62f
        const val MIN_W = 16
        const val MAX_W = 90
        val ASPECTS = floatArrayOf(1.45f, 1.7f, 1.95f)
        const val GONE_MS = 400L
        const val CONFIRM = 3
        const val MIN_SCORE = 0.8f
        /** korelacja z wzorcem, od której to tablica D-42/D-43 */
        const val MIN_NCC = 0.8f
        /** mniejsze okna są za małe, żeby sylwetka była czytelna */
        const val MIN_REFINE_W = 20
        const val GW = 40
        const val GH = 24
        val SCALES = floatArrayOf(0.85f, 0.92f, 1f, 1.08f, 1.16f)
        val REF_ASPECTS = floatArrayOf(1.45f, 1.6f, 1.75f, 1.9f)

        /** wzorce 40×24 (jasność, średnia 0) uśrednione z tablic na nagraniach 19.12 – D-42 i D-43 */
        private val TPL_TOWN = tpl("""182d302a2b2b2c2e2f2f2d2b2b2b2b2c2c2d2e2d2d2e2d2c2a29292a292b2c2e2d2b2e2c2716f0d00c2d2f2a2a2a2b2c2d2d2c2b2b2b2b2c2c2c2d2d2d2d2c2a2928292928292a2b2a292a2a260dedcc0a2a302b292a2b2c2d2c2c2c2d2c2c2c2d2d2d2d2d2d2c2a2929292929292a2929292828251906e60e28302e2b2b2c2c2d2c2c2c2d2d2c2c2c2b2b2c2b2b2b2a2a292a2a2a2a2a2a29292b2b261808e61128302e2c2b2c2c2c2c2c2c2d2c2c2b2b2a2a2b2b2b2a2a2a2a2a2a2a2a2a2a29282b2b2818f7dd162b312d2b2b2b2c2d2d2d2c2e2c2c2b2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a29282928271ae8e9172f312e2c2b2b2c2e2d2b27302c2c2b2929292b2b2929292a2a2a292a2a292a2a2928292b19efe7162d322e2c2b2b2d2e2f2119332d2c2b2928292b2b2928292a2a2a2a2a2a282a2b2c292b2e18efe118292e2c2c2c2e2e2f2ffbee372f2c2b2c2c2d2b2a2929292b2a2a2b2c2b2a292a2e32323216eee819282b2c2b2b2d2e2f29dfce362e2a2a2a2b2a2a2a2929292a2b2b2b2b2b2b2c27221c1c2819fce51826282d2a292b2e3122c8b32d2f2a2a2928262a2c2b2a2a2a2a2a2b2a2a2b2d0de9dbec161bf9e017252c2f2d2d31333808b29f13322d2b2c2d2e2f2f2e2b2a2b2b2b2e2d2c2e2ac89a8ba30b25fedd15263033333136373df5a390fc30302e302f2f3231312d2b2d2e2d2d21252c2bb18d83930c26f0cf0b263826110217303edb998ae22e372e251c02f5001d212437372708dcf61531ba9388971027e2b90a2030e1afb0c4ff2ec6918bcf2234fbd6c4a79aabccd8ed233206b28fb0e52cc0998a950c2ae6b91025109881888ac81bbf9292c31c09a089888e9793888495e811ca869286a211c49c90960b2be6b310260996949f9cadd2ab9a9caacbb99a9a9ea4a2a09f9c95a7d0a48a9b94a1e5a69692950c27ebce0b27089295a39e979f999da4989b98969d9fa3a0a0a19e9a909a918e999694a49a948e960b25e9c4102609938892908d8e9293938e8f8e8e8f9091929292908e8d8d8c8d8d8c8b8c908b87950a23e6bc0d290fad9c9fa0a3a5a5a6a4a1a2a2a2a4a5a7a8a8a7a6a6a5a5a5a6a7a7a7a8aba6a4b31828f0cf0f281eede3e5e9eeefeeedeaeae9e8e8e9e8e7e6e5e1dedbd9d7d5d4d2d2d2d2cfc8c7d62026e9c90e26343d3e404846424140403e3f3e3e3e3a3a3c39363534323130302f2e2e2f2a20201e2f1adcc6effe02050f1515100a0d0d0d101112111115160f131515161614141512121710151b19100afde4f0c6c6c2cbdde6ddd3cccdcecdcbcad0c9c5cfccc0bdc5c8c2c3cbc8cccbd0dfcbcedadbd6cdd5ccd6""")
        private val TPL_END = tpl("""31303030313232333535353534333232312f2e2e2e2d2a2a2a2a2b2c2b26210afaf2fa0c151c06da36353536363737373838383737373636363636353433323231312f2d281e0f02ff040f12141808e939393939393939393939383838373737373737373736363534332f261709fb07111711060709fce83a3a3a3a3a3a3939393939393838383838383838373636322f271c0afbfc0a151004fefe0e180eef3a3a3a3a393939393939393939383838383838383736342a1904f0f5000a0efffc010e1a26291aef3a3a3a3a3838383938393a39393838383837373635312106f3e8f0fd03feff040d1c272f32301ff33a3a3a3a353437353235393939393838383635332a15fae0dff103040001071a272e3032343120f63a3a3a3a343235291a2c34383938373737342c2008ebd6e1f0f5f6011328303233333131323020f93a3a3a38312e2f1bf92330383837363430250df1d5cad8f1fc0817242c33343333323131302d1ef5393a3a362f2c2808e01228363635332a19f4d3c9d4ebf60515242f34353535332c27292e31301eef3a3939332c291af4cafb1e34342e1a00dfcdd0def10617262f33353737363428fde1e807292e1fec3a38382f2c2710e3bae9162d2911f1d4c1d0e7fd15232d333536373737373518c6a1a9d71e2e1de4211c1c1d2521fecaa8e00b10f2cac4d3ec03161f2a2f31363636332f3234350eb18e90bb152d1cebf4ece5ec0c1bf6c9bbeff4e7cdcedbdee1dde4f1fe0b1e2d2b1f07f4051e2d09a98688b2132e1cebbeb2b0c3ec0efce6e5ead3cbd8e4dbcdb8a198a0a9bde81816eaab9bb2e60f04a78888ac0e2d1ce4a8a09da6d40607f0dccfd8e7e4c3a698918e908e8b92b4f0fbbd81898dade601aa8a8bad0d2a18e29a97a4bde9f2ddcfd0e8e0cbb6998d8d8f93999b968d8fadc0a28c938e95bbe7a98a8dad0b2516e8b6c0d0e6e4d1d4dadfccae99928c8f9395969899938f8a8c8d8d8e94938b8f9a92908fad0b2516e7d9e4dfd5cdd8dfd3ba9c908a898a8c8c8d8e8f8f8d8b898987888b8d8d8a898b8c8e8cac0b2516e7e5dddddef3f9e6d0b8afa9a6a39e9a989796969694929191908f8e8d8d8e8d8c8d8c8cae092415e4cddbf20b1d140c070605030200faf7f7f5f3f0eeeae8e4e4e3e0dddbdad9d6d4d4d3d2e51b2d1eeee30214282b2c2d2c2d2d2e2e2e2d2e2f2f2f2f2f2f302f2f2e2c2b2b2a2a292622201e212e301eecff080f19191c1d1d202021201f181616121115191b1f2122232426292b2c2c2b2b2b2c2e2e2913e1e0dfdddee1e7e9e8ecf0f1ececefefe8e2e4eeeff4f3f3f3f7fb040c0f14121316171a19191401d6""")

        private fun tpl(hex: String): FloatArray {
            val n = hex.length / 2
            val f = FloatArray(n)
            for (k in 0 until n) f[k] = hex.substring(2 * k, 2 * k + 2).toInt(16).toByte().toFloat()
            val m = f.average().toFloat()
            var nn = 0f
            for (k in 0 until n) { f[k] -= m; nn += f[k] * f[k] }
            val inv = 1f / kotlin.math.sqrt(nn)
            for (k in 0 until n) f[k] *= inv
            return f
        }
    }
}
