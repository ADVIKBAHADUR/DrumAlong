package drumalong.core

enum class Stage(val label: String, val tablaLabel: String) {
    STICKS("sticks", "intro"), KICK("kick", "light theka"), BACKBEAT("backbeat", "theka"), FULL("full", "full")
}

enum class Style { KIT, TABLA }

/** How far the build-up goes. SIMPLE stays on the plain beat; FILLS adds a crash/sam and a fill per 8-bar phrase. */
enum class Complexity(val label: String) { SIMPLE("simple"), FILLS("with fills"), BUSY("busy") }

data class Hit(val inst: Inst, val vel: Float)

/**
 * The drummer's part. Build-up: sticks for 2 bars, + kick for 2 bars, backbeat with hi-hats for
 * 4 bars, then the full groove: crash at each 8-bar phrase, 8th hats that move to 16ths in the
 * second half of the phrase, an open hat leading into bar 5, ghost snares, a kick on the off-beat
 * 16th you accent most, and a tom fill at the end of every phrase. In a shuffle feel the off-beat
 * hats sit on the swung (triplet) position.
 *
 * Positions inside a beat are in twelfths: 0, 3, 6, 9 = straight 16ths; 4, 8 = triplets.
 */
class Arranger {
    companion object {
        val SLOTS = intArrayOf(0, 3, 4, 6, 8, 9)
        private val FILL8 = arrayOf(Inst.SNARE, Inst.SNARE, Inst.TOM_HI, Inst.TOM_HI, Inst.TOM_MID, Inst.TOM_MID, Inst.TOM_LO, Inst.TOM_LO)
        private val FILL6 = arrayOf(Inst.SNARE, Inst.TOM_HI, Inst.TOM_HI, Inst.TOM_MID, Inst.TOM_LO, Inst.TOM_LO)
    }

    fun stage(bar: Int) = when {
        bar < 2 -> Stage.STICKS
        bar < 4 -> Stage.KICK
        bar < 8 -> Stage.BACKBEAT
        else -> Stage.FULL
    }

    fun stage(bar: Int, c: Complexity) = stage(bar).let { if (c == Complexity.SIMPLE && it == Stage.FULL) Stage.BACKBEAT else it }

    private fun isSnareBeat(pos: Int, meter: Int) = if (meter == 3) pos >= 1 else pos == 1 || pos == 3
    private fun isKickBeat(pos: Int, meter: Int) = pos == 0 || (meter == 4 && pos == 2)

    /**
     * @param bar bars since the drums joined, pos beat within the bar, slot twelfth within the beat,
     * accent16 off-beat 16th within the bar (pos * 4 + q) to double with the kick, or -1.
     */
    fun hits(style: Style, c: Complexity, bar: Int, pos: Int, meter: Int, slot: Int, swing: Boolean, accent16: Int, out: MutableList<Hit>) {
        val st = stage(bar, c)
        if (style == Style.TABLA) { Tabla.hits(st, c == Complexity.BUSY, bar, pos, meter, slot, swing, accent16, out); return }
        if (st == Stage.FULL && c == Complexity.FILLS) { fillsOnly(bar, pos, meter, slot, swing, out); return }
        hits(bar, pos, meter, slot, swing, accent16, out)
    }

    /** The plain backbeat, with a crash opening each 8-bar phrase and a tom fill closing it. */
    private fun fillsOnly(bar: Int, pos: Int, meter: Int, slot: Int, swing: Boolean, out: MutableList<Hit>) {
        val phraseBar = Math.floorMod(bar - 8, 8)
        if (phraseBar == 7 && pos >= meter - 2) { full(bar, pos, meter, slot, swing, -1, if (swing) 8 else 6, out); return }
        if (phraseBar == 0 && pos == 0 && slot == 0) {
            out += Hit(Inst.KICK, 1f); out += Hit(Inst.CRASH, 0.9f); return
        }
        hits(4, pos, meter, slot, swing, -1, out) // bar 4 = the backbeat stage
    }

    fun hits(bar: Int, pos: Int, meter: Int, slot: Int, swing: Boolean, accent16: Int, out: MutableList<Hit>) {
        val eighth = if (swing) 8 else 6
        when (stage(bar)) {
            Stage.STICKS -> if (slot == 0) out += Hit(Inst.STICK, if (pos == 0) 1f else 0.7f)
            Stage.KICK -> {
                if (slot == 0) {
                    out += Hit(Inst.STICK, if (pos == 0) 0.9f else 0.6f)
                    if (isKickBeat(pos, meter)) out += Hit(Inst.KICK, 0.9f)
                }
            }
            Stage.BACKBEAT -> {
                if (slot == 0) {
                    if (isKickBeat(pos, meter)) out += Hit(Inst.KICK, 0.95f)
                    if (isSnareBeat(pos, meter)) out += Hit(Inst.SNARE, 0.85f)
                    out += Hit(Inst.HAT, if (pos == 0) 0.9f else 0.75f)
                } else if (slot == eighth) out += Hit(Inst.HAT, 0.5f)
            }
            Stage.FULL -> full(bar, pos, meter, slot, swing, accent16, eighth, out)
        }
    }

    private fun full(bar: Int, pos: Int, meter: Int, slot: Int, swing: Boolean, accent16: Int, eighth: Int, out: MutableList<Hit>) {
        val phraseBar = Math.floorMod(bar - 8, 8)
        // tom fill over the last two beats of the phrase
        if (phraseBar == 7 && pos >= meter - 2) {
            val grid = if (swing) intArrayOf(0, 4, 8) else intArrayOf(0, 3, 6, 9)
            val i = grid.indexOf(slot)
            if (i >= 0) {
                val idx = (pos - (meter - 2)) * grid.size + i
                val seq = if (swing) FILL6 else FILL8
                out += Hit(seq[idx], 0.6f + 0.35f * idx / (seq.size - 1))
                if (idx == 0) out += Hit(Inst.KICK, 0.8f)
            }
            return
        }
        // kick
        if (slot == 0 && isKickBeat(pos, meter)) out += Hit(Inst.KICK, 1f)
        if (!swing && accent16 >= 0 && slot % 3 == 0 && slot != 0 && pos * 4 + slot / 3 == accent16) {
            out += Hit(Inst.KICK, 0.75f)
        }
        // snare + ghost notes on the "a" before each backbeat
        if (slot == 0 && isSnareBeat(pos, meter)) out += Hit(Inst.SNARE, 0.95f)
        if (!swing && slot == 9 && isSnareBeat((pos + 1) % meter, meter) && pos + 1 < meter) out += Hit(Inst.GHOST, 1f)
        // cymbals
        if (phraseBar == 0 && pos == 0 && slot == 0) { out += Hit(Inst.CRASH, 1f); return }
        if (phraseBar == 3 && pos == meter - 1 && slot == eighth) { out += Hit(Inst.OPEN_HAT, 0.8f); return }
        val sixteenths = phraseBar >= 4
        when {
            slot == 0 -> out += Hit(Inst.HAT, if (pos == 0) 0.95f else 0.8f)
            slot == eighth -> out += Hit(Inst.HAT, 0.6f)
            sixteenths && !swing && (slot == 3 || slot == 9) -> out += Hit(Inst.HAT, 0.38f)
            sixteenths && swing && slot == 4 -> out += Hit(Inst.HAT, 0.38f)
        }
    }
}

/**
 * Tabla accompaniment. Thekas: Keherwa (Dha Ge Na Ti | Na Ka Dhi Na) on the 8ths of a 4/4 bar and
 * Dadra (Dha Dhi Na | Dha Ti Na) on the 8ths of a 3/4 bar. Build-up: intro (Dha then Na on each
 * beat), light theka, theka, then the full part: an accented sam (Dha with a rising bayan) opening
 * each 8-bar phrase, ornamented 16th-note thekas in bars 5-7, and a tihai in bar 8 whose third
 * repetition lands on the next sam.
 */
object Tabla {
    private val KEHERWA = arrayOf("Dha", "Ge", "Na", "Ti", "Na", "Ka", "Dhi", "Na")
    private val DADRA = arrayOf("Dha", "Dhi", "Na", "Dha", "Ti", "Na")
    // ornamented versions on the 16th grid ("" = rest)
    private val KEHERWA16 = arrayOf("Dha", "", "Ge", "Na", "Na", "", "Ti", "Ra", "Na", "", "Ka", "", "Dhi", "Na", "Ge", "Na")
    private val DADRA16 = arrayOf("Dha", "", "Dhi", "Na", "Na", "", "Dha", "Ge", "Ti", "Ra", "Na", "")

    /** The strokes of one bol, with relative loudness. */
    fun bol(name: String): List<Hit> = when (name) {
        "Dha" -> listOf(Hit(Inst.NA, 1f), Hit(Inst.GE, 0.85f))
        "Sam" -> listOf(Hit(Inst.NA, 1f), Hit(Inst.GE_BEND, 1f))
        "Dhi", "Dhin" -> listOf(Hit(Inst.TIN, 0.95f), Hit(Inst.GE, 0.8f))
        "Ge" -> listOf(Hit(Inst.GE, 0.85f))
        "Ghe" -> listOf(Hit(Inst.GE_BEND, 0.9f))
        "Na", "Ta" -> listOf(Hit(Inst.NA, 0.85f))
        "Tin" -> listOf(Hit(Inst.TIN, 0.85f))
        "Tun" -> listOf(Hit(Inst.TUN, 0.9f))
        "Ti", "Te" -> listOf(Hit(Inst.TE, 0.8f))
        "Ra", "Re" -> listOf(Hit(Inst.RE, 0.7f))
        "Ki", "Ka", "Ke" -> listOf(Hit(Inst.KE, 0.75f))
        else -> emptyList()
    }

    private fun add(out: MutableList<Hit>, name: String, scale: Float = 1f) {
        for (h in bol(name)) out += Hit(h.inst, h.vel * scale)
    }

    /**
     * Where the tihai sits in a bar of n grid steps: unit length L, gap g and start s with
     * s + 3L + 2g - 1 = n, so the final Dha falls on step n, the next bar's sam.
     */
    fun tihaiPlan(n: Int): Triple<Int, Int, Int> {
        for (l in 5 downTo 3) for (g in 2 downTo 0) {
            val s = n - (3 * l - 1) - 2 * g
            if (s in 0..2) return Triple(l, g, s)
        }
        return Triple(3, 0, maxOf(0, n - 8))
    }

    private val UNITS = mapOf(
        5 to arrayOf("Ti", "Ra", "Ki", "Ta", "Dha"),
        4 to arrayOf("Ta", "Ki", "Ta", "Dha"),
        3 to arrayOf("Ki", "Ta", "Dha"),
    )

    /** The bol at grid step q of a tihai bar of n steps ("" = rest). */
    fun tihaiBol(q: Int, n: Int): String {
        val (l, g, s) = tihaiPlan(n)
        if (q < s) return if (q == 0) "Dha" else ""
        val r = q - s
        val u = r / (l + g)
        val j = r % (l + g)
        return if (u < 3 && j < l) UNITS.getValue(l)[j] else ""
    }

    fun hits(stage: Stage, busy: Boolean, bar: Int, pos: Int, meter: Int, slot: Int, swing: Boolean, accent16: Int, out: MutableList<Hit>) {
        val off = if (swing) 8 else 6 // the second 8th of the beat
        val theka = if (meter == 3) DADRA else KEHERWA
        val e = when (slot) { 0 -> pos * 2; off -> pos * 2 + 1; else -> -1 } // 8th index in the bar
        when (stage) {
            Stage.STICKS -> if (slot == 0) add(out, if (pos == 0) "Dha" else "Na", if (pos == 0) 0.9f else 0.6f)
            Stage.KICK -> if (e in theka.indices) add(out, theka[e], 0.75f)
            Stage.BACKBEAT -> if (e in theka.indices) add(out, theka[e])
            Stage.FULL -> {
                val pb = Math.floorMod(bar - 8, 8)
                val straight = !swing
                when {
                    pb == 0 && pos == 0 && slot == 0 -> add(out, "Sam")
                    pb == 7 -> { // tihai on the 16th grid (straight) or triplet grid (swing)
                        val per = if (straight) 4 else 3
                        val step = if (straight) 3 else 4
                        if (slot % step == 0 && slot / step < per) {
                            val q = pos * per + slot / step
                            add(out, tihaiBol(q, meter * per), 0.95f)
                        }
                    }
                    busy && pb in 4..6 && straight -> {
                        if (slot % 3 == 0) add(out, (if (meter == 3) DADRA16 else KEHERWA16)[pos * 4 + slot / 3])
                    }
                    else -> {
                        if (e in theka.indices) add(out, theka[e])
                        else if (busy && straight && accent16 >= 0 && slot % 3 == 0 && pos * 4 + slot / 3 == accent16) add(out, "Ge", 0.7f)
                    }
                }
            }
        }
    }
}
