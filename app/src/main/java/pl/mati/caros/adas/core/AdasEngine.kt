package pl.mati.caros.adas.core

import kotlin.math.ln

enum class Alert(val text: String, val priority: Int) {
    FCW("HAMUJ!", 100),
    CUT_IN("Ktoś wjeżdża przed ciebie", 95),
    PEDESTRIAN("PIESZY / ROWER", 90),
    LDW_LEFT("Zjeżdżasz z pasa ←", 60),
    LDW_RIGHT("Zjeżdżasz z pasa →", 60),
    HEADWAY("Za blisko – zachowaj odstęp", 40),
    STOP_SIGN("Znak STOP", 50),
    SPEEDING("Za szybko", 45),
    GREEN_LIGHT("Zielone – ruszaj", 35),
    LEAD_MOVED("Auto przed tobą ruszyło", 30),
    CURVE_LEFT("Zakręt w lewo – zwolnij", 42),
    CURVE_RIGHT("Zakręt w prawo – zwolnij", 42),
    ISLAND("Wysepka", 38),
    CROSSWALK("Przejście dla pieszych", 37),
    ROUNDABOUT("Rondo", 36),
}

data class AdasConfig(
    val fcw: Boolean = true,
    val fcwTtc: Float = 2.2f,       // s
    val ldw: Boolean = true,
    val ldwMinKmh: Float = 60f,
    val headway: Boolean = true,
    val pedestrians: Boolean = true,
    val stopGo: Boolean = true,
    val greenLight: Boolean = true,
    /** nie ostrzegaj przy celowej (szybkiej, płynnej) zmianie pasa */
    val smartLaneChange: Boolean = true,
    val cutIn: Boolean = true,
    /** noc: wyższe progi pewności, dłuższe potwierdzanie */
    val night: Boolean = false,
    /** przypomnienie „Ruszaj”, gdy dalej stoisz, a przed tobą pusto */
    val goReminder: Boolean = true,
    /** jak długo trzymać na ekranie / w CAR OS zdarzenia jednorazowe (ruszył, zielone) */
    val holdMs: Long = 6000L,
    /** ostrzegaj przy przekroczeniu ograniczenia ze znaku o więcej niż [speedTol] km/h */
    val speeding: Boolean = true,
    val speedTol: Int = 10,
    val stopSign: Boolean = true,
    /** zakręty: ostrzeżenie, gdy jedziesz szybciej niż zalecana prędkość + [curveTol] */
    val curves: Boolean = true,
    val curveTol: Int = 10,
    /** wysepki (kreskowanie, C-9/C-10) i ronda (C-12) */
    val islands: Boolean = true,
    /** przejścia dla pieszych (zebra, D-6) */
    val crosswalks: Boolean = true,
    val carHalfWidth: Float = 0.9f, // Touran ~1.79 m
)

data class Lead(val det: Det, val distM: Float, val lateralM: Float, val ttcS: Float?, val headwayS: Float?)

class AdasState(
    val lead: Lead?,
    val vulnerable: List<Det>,  // potwierdzeni piesi / rowerzyści
    val light: Det?,            // sygnalizator przed nami (z kolorem)
    val active: Set<Alert>,     // co pokazać na ekranie teraz
    val fired: Set<Alert>,      // co ma zabrzmieć w tej klatce (z uwzględnieniem cooldownu)
    val leftGapM: Float?,       // odległość lewego boku auta od lewej linii
    val rightGapM: Float?,
    val curve: Curve? = null,           // zakręt przed nami / na którym jesteśmy
    val marks: List<RoadMark> = emptyList(),   // zebra, kreskowanie
    val sign: BlueHit? = null,          // niebieski znak (wysepka, rondo, przejście)
)

class AdasEngine {

    private val widthHist = ArrayDeque<Pair<Long, Float>>()
    private val vuln = VulnerableFilter()

    // zmiana pasa
    private val gapHist = ArrayDeque<Triple<Long, Float?, Float?>>()
    private var lcLeftUntil = 0L
    private var lcRightUntil = 0L
    /** true, gdy właśnie trwa wykryta, celowa zmiana pasa (do podglądu) */
    var laneChange = false
        private set
    private var prevLead: Det? = null
    private val lastFired = HashMap<Alert, Long>()
    private val streak = HashMap<Alert, Int>()
    private var headwaySince = -1L

    // stop & go
    private var stoppedSince = -1L
    private var baselineZ = Float.NaN
    private var leadLostSince = -1L
    private var stopGoArmed = true

    private var movedAt = -1L
    private var curveSince = -1L
    private var reminded = false

    // auta z sąsiednich pasów (wjeżdżanie)
    private class VTrack(var det: Det, val hist: ArrayDeque<Triple<Long, Float, Float>>, var miss: Int)
    private val vtracks = ArrayList<VTrack>()

    private var overSince = -1L

    // światła
    private var redMs = 0L
    private var greenFrames = 0
    private var lastT = -1L
    private var lightArmed = false

    fun reset() {
        widthHist.clear(); prevLead = null; streak.clear(); headwaySince = -1L; vuln.reset()
        gapHist.clear(); lcLeftUntil = 0L; lcRightUntil = 0L; laneChange = false
        stoppedSince = -1L; baselineZ = Float.NaN; leadLostSince = -1L; stopGoArmed = true
        movedAt = -1L; reminded = false; vtracks.clear()
        redMs = 0L; greenFrames = 0; lastT = -1L; lightArmed = false
    }

    fun update(
        tMs: Long,
        speedKmh: Float?,
        lanes: LaneDetector.Result,
        dets: List<Det>,
        cam: Cam,
        cfg: AdasConfig,
        limit: Int? = null,
        curve: Curve? = null,
        marks: List<RoadMark> = emptyList(),
        sign: BlueHit? = null,
    ): AdasState {
        val v = speedKmh?.div(3.6f) // m/s
        val wanted = HashSet<Alert>()

        // ---------- pojazd przed nami ----------
        var best: Det? = null
        var bestZ = Float.MAX_VALUE
        var bestX = 0f
        val minScore = if (cfg.night) MIN_SCORE_NIGHT else MIN_SCORE
        for (d in dets) {
            if (!d.isVehicle || d.score < minScore) continue
            val g = groundOf(d, cam) ?: continue
            if (!inCorridor(g, lanes, 0.15f)) continue
            if (g.y < bestZ && g.y < 90f) { best = d; bestZ = g.y; bestX = g.x }
        }

        // ---------- piesi i rowerzyści (po odsianiu fałszywych) ----------
        val people = vuln.update(dets, cam, cfg.night)

        // ---------- ktoś wjeżdża przed ciebie ----------
        if (cfg.cutIn && cutIn(tMs, dets, cam, lanes, v, minScore)) wanted += Alert.CUT_IN
        if (cfg.pedestrians && (v == null || v > 1.5f)) {
            val reach = 6f + (v ?: 8f) * 1.6f
            for (d in people) {
                val g = cam.toGround(d.cxPx, d.bottom.coerceAtMost(cam.yb - 1f)) ?: continue
                if (g.y < reach && inCorridor(g, lanes, 0.6f)) { wanted += Alert.PEDESTRIAN; break }
            }
        }

        var lead: Lead? = null
        if (best != null) {
            val same = prevLead?.let { it.iou(best) > 0.25f } ?: false
            if (!same) widthHist.clear()
            widthHist.addLast(tMs to best.width)
            while (widthHist.isNotEmpty() && tMs - widthHist.first().first > HIST_MS) widthHist.removeFirst()
            val ttc = ttcFromScale()
            val headway = if (v != null && v > 2f) bestZ / v else null
            lead = Lead(best, bestZ, bestX, ttc, headway)

            if (cfg.fcw && ttc != null && ttc < cfg.fcwTtc && bestZ < 60f && (v == null || v > 2.8f)) wanted += Alert.FCW
            if (cfg.headway && headway != null && speedKmh!! > 50f && headway < 0.8f) {
                if (headwaySince < 0) headwaySince = tMs
                if (tMs - headwaySince > 2000) wanted += Alert.HEADWAY
            } else headwaySince = -1L
        } else {
            widthHist.clear(); headwaySince = -1L
        }
        prevLead = best
        if (Alert.FCW in wanted) wanted -= Alert.CUT_IN   // jedno, najważniejsze

        // ---------- pas ruchu ----------
        val zRef = 3f
        val lGap = lanes.left?.let { -cfg.carHalfWidth - it.xAt(zRef) }
        val rGap = lanes.right?.let { it.xAt(zRef) - cfg.carHalfWidth }
        trackLaneChange(tMs, lGap, rGap, cfg)
        if (cfg.ldw && speedKmh != null && speedKmh >= cfg.ldwMinKmh) {
            if (lGap != null && lGap < LDW_MARGIN && tMs > lcLeftUntil) wanted += Alert.LDW_LEFT
            if (rGap != null && rGap < LDW_MARGIN && tMs > lcRightUntil) wanted += Alert.LDW_RIGHT
        }

        // ---------- światła: stoisz na czerwonym, zapala się zielone ----------
        val light = pickLight(dets, cam)
        val dt = if (lastT < 0) 0L else (tMs - lastT).coerceIn(0L, 500L)
        lastT = tMs
        if (cfg.greenLight && speedKmh != null) greenLight(dt, speedKmh, light)?.let { wanted += it }

        // ---------- znaki: przekroczenie ograniczenia, STOP ----------
        if (cfg.speeding && limit != null && speedKmh != null && speedKmh > limit + cfg.speedTol) {
            if (overSince < 0) overSince = tMs
            if (tMs - overSince > 3000) wanted += Alert.SPEEDING
        } else overSince = -1L
        if (cfg.stopSign && (v == null || v > 2.8f)) {
            for (d in dets) {
                if (d.cls != 11 || d.score < 0.5f) continue
                val g = cam.toGround(d.cxPx, d.bottom) ?: continue
                if (g.y < 35f && d.cxPx > cam.w * 0.3f) { wanted += Alert.STOP_SIGN; break }
            }
        }

        // ---------- zakręty: za szybko na łuk (jedno ostrzeżenie na zakręt) ----------
        if (cfg.curves && curve != null && speedKmh != null && curve.radiusM < CURVE_WARN_R && speedKmh > curve.adviseKmh + cfg.curveTol) {
            if (curveSince < 0) curveSince = tMs
            if (tMs - curveSince > 500) wanted += if (curve.dir < 0) Alert.CURVE_LEFT else Alert.CURVE_RIGHT
        } else curveSince = -1L

        // ---------- wysepki, ronda, przejścia ----------
        val moving = v == null || v > 2.8f
        if (moving && cfg.islands) {
            val hatchAhead = marks.any { it.type == MarkType.HATCH && it.z < 22f && kotlin.math.abs(it.x) < 2.2f }
            if (hatchAhead || sign?.sign == BlueSign.KEEP_RIGHT || sign?.sign == BlueSign.KEEP_LEFT) wanted += Alert.ISLAND
            if (sign?.sign == BlueSign.ROUNDABOUT) wanted += Alert.ROUNDABOUT
        }
        if (moving && cfg.crosswalks && (speedKmh == null || speedKmh > 20f)) {
            if (marks.any { it.type == MarkType.CROSSWALK } || sign?.sign == BlueSign.CROSSING) wanted += Alert.CROSSWALK
        }

        // ---------- stop & go ----------
        if (cfg.stopGo && speedKmh != null) stopAndGo(tMs, speedKmh, lead, cfg)?.let { wanted += it }

        // ---------- potwierdzanie + cooldown ----------
        val active = HashSet<Alert>()
        val fired = HashSet<Alert>()
        for (a in Alert.values()) {
            val s = if (a in wanted) (streak[a] ?: 0) + 1 else 0
            streak[a] = s
            if (s >= confirmFrames(a) + (if (cfg.night && a == Alert.FCW) 1 else 0)) {
                active += a
                val last = lastFired[a] ?: Long.MIN_VALUE / 2
                if (tMs - last > cooldownMs(a)) { fired += a; lastFired[a] = tMs }
            }
        }
        // zdarzenia jednorazowe (ruszył, zielone) – na ekranie jeszcze przez chwilę
        for (a in HOLD) lastFired[a]?.let { if (tMs - it < cfg.holdMs) active += a }
        return AdasState(lead, people, light, active, fired, lGap, rGap, curve, marks, sign)
    }

    /**
     * Auto z sąsiedniego pasa wjeżdża przed nas: bliski bok jest już przy naszej linii
     * i przesuwa się do środka szybciej niż 0,35 m/s, a samo auto jest blisko.
     */
    private fun cutIn(tMs: Long, dets: List<Det>, cam: Cam, lanes: LaneDetector.Result, v: Float?, minScore: Float): Boolean {
        val cands = dets.filter { it.isVehicle && it.score >= minScore }
        val used = BooleanArray(cands.size)
        for (t in vtracks) {
            var bi = -1; var bv = 0.3f
            for (i in cands.indices) { if (used[i]) continue; val x = t.det.iou(cands[i]); if (x > bv) { bv = x; bi = i } }
            if (bi >= 0) {
                used[bi] = true; t.det = cands[bi]; t.miss = 0
                groundOf(cands[bi], cam)?.let { g -> t.hist.addLast(Triple(tMs, g.x, g.y)) }
            } else t.miss++
            while (t.hist.isNotEmpty() && tMs - t.hist.first().first > 800) t.hist.removeFirst()
        }
        vtracks.removeAll { it.miss > 3 }
        for (i in cands.indices) if (!used[i]) {
            val g = groundOf(cands[i], cam) ?: continue
            vtracks += VTrack(cands[i], ArrayDeque<Triple<Long, Float, Float>>().apply { addLast(Triple(tMs, g.x, g.y)) }, 0)
        }
        if (v != null && v < 2.8f) return false
        val reach = maxOf(8f, (v ?: 14f) * 1.5f).coerceAtMost(30f)
        for (t in vtracks) {
            if (t.miss > 0 || t.hist.size < 4) continue
            val (t1, x, z) = t.hist.last()
            if (t1 - t.hist.first().first < 300 || z > reach) continue
            val side = if (x < 0) -1f else 1f
            if (kotlin.math.abs(x) < 1.3f) continue                     // już w naszym pasie – to robota FCW
            val inward = -side * slope(t.hist)                          // m/s do środka
            val ourLine = (if (side < 0) lanes.left?.xAt(z) else lanes.right?.xAt(z)) ?: (side * 1.75f)
            val gap = side * (x - ourLine) - 0.9f                       // bliski bok auta -> nasza linia
            if (inward > 0.35f && gap < 0.3f) return true
        }
        return false
    }

    private fun slope(h: ArrayDeque<Triple<Long, Float, Float>>): Float {
        val t0 = h.first().first
        var st = 0.0; var sx = 0.0; var stt = 0.0; var stx = 0.0
        for ((t, x, _) in h) { val a = (t - t0) / 1000.0; st += a; sx += x; stt += a * a; stx += a * x }
        val n = h.size
        val den = n * stt - st * st
        return if (den <= 1e-9) 0f else ((n * stx - st * sx) / den).toFloat()
    }

    /**
     * Celowa zmiana pasa: auto zbliża się do linii szybko i równo (> 0,45 m/s w bok).
     * Zasypianie / dryf to zwykle 0,1–0,3 m/s – wtedy ostrzeżenie zostaje.
     * Po wykryciu LDW dla tej strony milczy 4 s (przejazd przez linię i złapanie nowego pasa).
     */
    private fun trackLaneChange(tMs: Long, lGap: Float?, rGap: Float?, cfg: AdasConfig) {
        val prev = gapHist.lastOrNull()
        // skok (detektor złapał inną linię) – historia nieważna
        if (prev != null && (jump(prev.second, lGap) || jump(prev.third, rGap))) gapHist.clear()
        gapHist.addLast(Triple(tMs, lGap, rGap))
        while (gapHist.isNotEmpty() && tMs - gapHist.first().first > 600) gapHist.removeFirst()
        if (!cfg.smartLaneChange) { laneChange = false; return }
        val lRate = closing(true)
        val rRate = closing(false)
        if (lRate != null && lRate > LC_RATE && lGap != null && lGap < 0.7f) lcLeftUntil = tMs + 4000
        if (rRate != null && rRate > LC_RATE && rGap != null && rGap < 0.7f) lcRightUntil = tMs + 4000
        laneChange = tMs < lcLeftUntil || tMs < lcRightUntil
    }

    private fun jump(a: Float?, b: Float?) = a != null && b != null && kotlin.math.abs(a - b) > 0.5f

    /** prędkość zbliżania do linii (m/s, + = coraz bliżej), regresja z ostatnich ~0,6 s */
    private fun closing(left: Boolean): Float? {
        val pts = gapHist.mapNotNull { (t, l, r) -> (if (left) l else r)?.let { t to it } }
        if (pts.size < 4 || pts.last().first - pts.first().first < 300) return null
        val t0 = pts.first().first
        var st = 0.0; var sg = 0.0; var stt = 0.0; var stg = 0.0
        for ((t, g) in pts) { val x = (t - t0) / 1000.0; st += x; sg += g; stt += x * x; stg += x * g }
        val n = pts.size
        val den = n * stt - st * st
        if (den <= 1e-9) return null
        return (-(n * stg - st * sg) / den).toFloat()
    }

    /** największy sygnalizator w środkowej części kadru, nad horyzontem / blisko niego */
    private fun pickLight(dets: List<Det>, cam: Cam): Det? {
        var best: Det? = null
        var area = 0f
        for (d in dets) {
            if (!d.isTrafficLight || d.score < 0.35f) continue
            if (d.cxPx < cam.w * 0.15f || d.cxPx > cam.w * 0.85f) continue
            if (d.bottom > cam.yh + 0.12f * cam.h) continue
            val a = d.width * (d.bottom - d.top)
            if (a > area) { area = a; best = d }
        }
        return best
    }

    private fun greenLight(dt: Long, kmh: Float, light: Det?): Alert? {
        if (kmh > 8f) { redMs = 0L; greenFrames = 0; lightArmed = false; return null }
        if (kmh > 3f) return null
        when (light?.color) {
            TrafficLight.RED, TrafficLight.YELLOW -> {
                greenFrames = 0
                redMs += dt
                if (redMs > 1200) lightArmed = true
            }
            TrafficLight.GREEN -> {
                if (lightArmed && ++greenFrames >= 2) { lightArmed = false; redMs = 0L; greenFrames = 0; return Alert.GREEN_LIGHT }
            }
            else -> {}
        }
        return null
    }

    private fun stopAndGo(tMs: Long, kmh: Float, lead: Lead?, cfg: AdasConfig): Alert? {
        if (kmh > 8f) { stoppedSince = -1L; baselineZ = Float.NaN; leadLostSince = -1L; stopGoArmed = true; movedAt = -1L; reminded = false; return null }
        if (kmh > 2f) return null
        if (stoppedSince < 0) stoppedSince = tMs
        // przypomnienie: auto przed tobą odjechało, a ty dalej stoisz
        if (!stopGoArmed && cfg.goReminder && !reminded && movedAt > 0 && tMs - movedAt > REMIND_MS) {
            val gone = lead == null || lead.distM > baselineZ + 6f
            reminded = true
            if (gone) return Alert.LEAD_MOVED
        }
        if (tMs - stoppedSince < 2000 || !stopGoArmed) return null
        if (lead != null && lead.distM < 15f) {
            leadLostSince = -1L
            if (baselineZ.isNaN() || lead.distM < baselineZ) baselineZ = lead.distM
            if (lead.distM > baselineZ + 2.5f) { stopGoArmed = false; movedAt = tMs; return Alert.LEAD_MOVED }
        } else if (!baselineZ.isNaN()) {
            if (leadLostSince < 0) leadLostSince = tMs
            if (tMs - leadLostSince > 1500) { stopGoArmed = false; movedAt = tMs; return Alert.LEAD_MOVED }
        }
        return null
    }

    /** TTC z tempa wzrostu szerokości ramki: d(ln w)/dt = 1/TTC (niezależne od kalibracji) */
    private fun ttcFromScale(): Float? {
        if (widthHist.size < 4) return null
        val t0 = widthHist.first().first
        if (widthHist.last().first - t0 < 250) return null
        var st = 0.0; var sl = 0.0; var stt = 0.0; var stl = 0.0
        val n = widthHist.size
        for ((t, w) in widthHist) {
            val x = (t - t0) / 1000.0
            val y = ln(w.toDouble())
            st += x; sl += y; stt += x * x; stl += x * y
        }
        val den = n * stt - st * st
        if (den <= 1e-9) return null
        val slope = (n * stl - st * sl) / den
        return if (slope > 0.03) (1.0 / slope).toFloat() else null
    }

    private fun groundOf(d: Det, cam: Cam): Pt? {
        val g = cam.toGround(d.cxPx, d.bottom)
        // dół ramki zasłonięty maską -> odległość z szerokości (auto ~1.8 m)
        if (d.bottom >= cam.yb - 2 && d.isVehicle) {
            val z = cam.f * 1.8f / d.width.coerceAtLeast(1f)
            return Pt((d.cxPx - cam.cx) * z / cam.f + cam.offsetM, z)
        }
        return g
    }

    private fun inCorridor(g: Pt, lanes: LaneDetector.Result, margin: Float): Boolean {
        val l = lanes.left; val r = lanes.right
        return when {
            l != null && r != null -> g.x > l.xAt(g.y) - margin && g.x < r.xAt(g.y) + margin
            l != null -> g.x > l.xAt(g.y) - margin && g.x < l.xAt(g.y) + 3.6f
            r != null -> g.x < r.xAt(g.y) + margin && g.x > r.xAt(g.y) - 3.6f
            else -> kotlin.math.abs(g.x) < 1.3f + margin
        }
    }

    private fun confirmFrames(a: Alert) = when (a) {
        Alert.FCW -> 3
        Alert.CUT_IN -> 2
        Alert.STOP_SIGN -> 2
        Alert.PEDESTRIAN -> 1     // potwierdzenie robi już VulnerableFilter (3 klatki)
        Alert.LDW_LEFT, Alert.LDW_RIGHT -> 2
        else -> 1
    }

    private fun cooldownMs(a: Alert) = when (a) {
        Alert.FCW, Alert.PEDESTRIAN, Alert.CUT_IN -> 4000L
        Alert.LDW_LEFT, Alert.LDW_RIGHT -> 3000L
        Alert.HEADWAY -> 15000L
        Alert.LEAD_MOVED -> 5000L
        Alert.GREEN_LIGHT -> 5000L
        Alert.SPEEDING -> 60_000L
        Alert.STOP_SIGN -> 20_000L
        Alert.CURVE_LEFT, Alert.CURVE_RIGHT -> 15_000L
        Alert.ISLAND -> 20_000L
        Alert.ROUNDABOUT -> 30_000L
        Alert.CROSSWALK -> 15_000L
    }

    companion object {
        const val MIN_SCORE = 0.42f
        const val MIN_SCORE_NIGHT = 0.5f
        const val REMIND_MS = 6000L
        const val HIST_MS = 700L
        const val LDW_MARGIN = 0.12f
        const val LC_RATE = 0.45f
        /** ostrzegamy przed łukiem ciaśniejszym niż (m) */
        const val CURVE_WARN_R = 300f
        private val HOLD = listOf(Alert.LEAD_MOVED, Alert.GREEN_LIGHT, Alert.ISLAND, Alert.ROUNDABOUT, Alert.CROSSWALK)
    }
}
