package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.RandomUtils
import kotlin.math.PI
import kotlin.math.sin

/**
 * Randomizes the route the bot takes when it first leaves spawn.
 *
 * Without this the bot locks onto the opponent and runs a perfectly straight line every game. At the start of each
 * game one of several path styles is rolled, with fresh random parameters, and it produces a yaw offset that Mouse
 * adds on top of the normal aim at the opponent. The offset fades out as the opponent gets close (and after a random
 * time limit), so the bot always ends up looking straight at the opponent before the fight starts and combat aim is
 * never affected.
 */
object OpeningPath {

    enum class Style { STRAIGHT, ARC, WEAVE, SWING, DRIFT }

    // weights for each style, STRAIGHT is kept but rare
    private val weights = mapOf(
        Style.STRAIGHT to 1,
        Style.ARC to 3,
        Style.WEAVE to 3,
        Style.SWING to 2,
        Style.DRIFT to 2,
    )

    @Volatile private var active = false
    private var style = Style.STRAIGHT
    private var startMs = 0L
    private var durationMs = 0L

    private var side = 1f          // +1 or -1, which way the path bends
    private var amplitude = 0f     // max yaw offset in degrees
    private var frequency = 0.0    // weave / swing speed in Hz
    private var phase = 0.0
    private var switchAtMs = 0L    // SWING: when the bend flips to the other side
    private var driftRate = 0f     // DRIFT: random-walk speed
    private var driftValue = 0f
    private var driftTarget = 0f
    private var lastDriftUpdate = 0L

    // offset is full strength beyond fadeFar blocks and zero inside fadeNear blocks
    private var fadeNear = 9f
    private var fadeFar = 20f

    fun start() {
        if (DuckDueller.config?.randomOpeningPath == false) {
            stop()
            return
        }
        style = rollStyle()
        startMs = System.currentTimeMillis()
        durationMs = RandomUtils.randomIntInRange(2500, 6000).toLong()
        side = if (RandomUtils.randomBool()) 1f else -1f
        phase = RandomUtils.randomDoubleInRange(0.0, 2 * PI)
        fadeNear = RandomUtils.randomDoubleInRange(7.0, 11.0).toFloat()
        fadeFar = fadeNear + RandomUtils.randomDoubleInRange(8.0, 14.0).toFloat()

        when (style) {
            Style.STRAIGHT -> amplitude = 0f
            Style.ARC -> amplitude = RandomUtils.randomDoubleInRange(12.0, 30.0).toFloat()
            Style.WEAVE -> {
                amplitude = RandomUtils.randomDoubleInRange(10.0, 25.0).toFloat()
                frequency = RandomUtils.randomDoubleInRange(0.35, 0.9)
            }
            Style.SWING -> {
                amplitude = RandomUtils.randomDoubleInRange(15.0, 32.0).toFloat()
                switchAtMs = RandomUtils.randomIntInRange(700, 1800).toLong()
            }
            Style.DRIFT -> {
                amplitude = RandomUtils.randomDoubleInRange(12.0, 28.0).toFloat()
                driftRate = RandomUtils.randomDoubleInRange(15.0, 35.0).toFloat() // degrees per second
                driftValue = 0f
                driftTarget = side * amplitude * RandomUtils.randomDoubleInRange(0.4, 1.0).toFloat()
                lastDriftUpdate = startMs
            }
        }
        active = style != Style.STRAIGHT
    }

    fun stop() {
        active = false
        driftValue = 0f
    }

    fun style(): Style = style

    /**
     * Extra yaw (degrees) to add to the aim at the opponent this tick. Zero when inactive.
     * @param distance horizontal distance to the opponent
     */
    fun yawOffset(distance: Float): Float {
        if (!active) return 0f

        val elapsed = System.currentTimeMillis() - startMs
        if (elapsed > durationMs + 1500) { // fully faded out by time, done for this game
            active = false
            return 0f
        }

        // fade with distance, and over the last 1.5s of the time limit
        val distFade = ((distance - fadeNear) / (fadeFar - fadeNear)).coerceIn(0f, 1f)
        val timeFade = if (elapsed <= durationMs) 1f else 1f - (elapsed - durationMs) / 1500f
        // ease in over the first ~400ms so the bot doesn't snap sideways out of spawn
        val easeIn = (elapsed / 400f).coerceIn(0f, 1f)
        val fade = distFade * timeFade * easeIn
        if (fade <= 0f) return 0f

        val t = elapsed / 1000.0
        val raw = when (style) {
            Style.STRAIGHT -> 0f
            Style.ARC -> side * amplitude
            Style.WEAVE -> (sin(2 * PI * frequency * t + phase) * amplitude).toFloat()
            Style.SWING -> if (elapsed < switchAtMs) side * amplitude else -side * amplitude * 0.7f
            Style.DRIFT -> {
                val now = System.currentTimeMillis()
                val dt = (now - lastDriftUpdate) / 1000f
                lastDriftUpdate = now
                val step = driftRate * dt
                driftValue = if (driftValue < driftTarget) minOf(driftValue + step, driftTarget)
                else maxOf(driftValue - step, driftTarget)
                if (driftValue == driftTarget) { // reached it, pick a new random point to wander toward
                    driftTarget = RandomUtils.randomDoubleInRange(-amplitude.toDouble(), amplitude.toDouble()).toFloat()
                }
                driftValue
            }
        }
        return raw * fade
    }

    private fun rollStyle(): Style {
        val total = weights.values.sum()
        var r = RandomUtils.randomIntInRange(1, total)
        for ((s, w) in weights) {
            r -= w
            if (r <= 0) return s
        }
        return Style.STRAIGHT
    }
}
