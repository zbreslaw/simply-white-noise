package com.personal.whitenoise

/**
 * Generates noise samples in [-1, 1]. One instance per audio channel so left/right
 * are independent (sounds wider and more natural than identical mono).
 */
class NoiseGenerator(private val color: NoiseColor, seed: Long) {

    // xorshift64* PRNG: fast and allocation-free, fine for audio.
    private var state = if (seed == 0L) 0x9E3779B97F4A7C15uL.toLong() else seed

    // Pink filter state (Paul Kellet's refined method).
    private var b0 = 0.0; private var b1 = 0.0; private var b2 = 0.0
    private var b3 = 0.0; private var b4 = 0.0; private var b5 = 0.0; private var b6 = 0.0

    // Brown (integrated) state.
    private var brown = 0.0

    private fun white(): Double {
        var x = state
        x = x xor (x ushr 12)
        x = x xor (x shl 25)
        x = x xor (x ushr 27)
        state = x
        val r = (x * 0x2545F4914F6CDD1DL) ushr 11 // 53 random bits
        return r.toDouble() / (1L shl 53).toDouble() * 2.0 - 1.0
    }

    fun next(): Float {
        val w = white()
        val out = when (color) {
            NoiseColor.WHITE -> w * 0.35
            NoiseColor.PINK -> {
                b0 = 0.99886 * b0 + w * 0.0555179
                b1 = 0.99332 * b1 + w * 0.0750759
                b2 = 0.96900 * b2 + w * 0.1538520
                b3 = 0.86650 * b3 + w * 0.3104856
                b4 = 0.55000 * b4 + w * 0.5329522
                b5 = -0.7616 * b5 - w * 0.0168980
                val p = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362
                b6 = w * 0.115926
                p * 0.11
            }
            NoiseColor.BROWN -> {
                brown = (brown + 0.02 * w) / 1.02
                brown * 3.5
            }
        }
        return out.coerceIn(-1.0, 1.0).toFloat()
    }
}

enum class NoiseColor(val label: String) {
    WHITE("White"),
    PINK("Pink"),
    BROWN("Brown"),
}
