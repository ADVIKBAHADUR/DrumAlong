package drumalong.core

enum class Stage(val label: String) { STICKS("sticks"), KICK("kick"), BACKBEAT("backbeat"), FULL("full") }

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

    private fun isSnareBeat(pos: Int, meter: Int) = if (meter == 3) pos >= 1 else pos == 1 || pos == 3
    private fun isKickBeat(pos: Int, meter: Int) = pos == 0 || (meter == 4 && pos == 2)

    /**
     * @param bar bars since the drums joined, pos beat within the bar, slot twelfth within the beat,
     * accent16 off-beat 16th within the bar (pos * 4 + q) to double with the kick, or -1.
     */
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
