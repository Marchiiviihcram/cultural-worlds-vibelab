package org.culturalworlds.gallery.content

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// The rules of src/orchestration/size.js and ground.js and of src/interaction for the
// headset. tools/deployment/accept.js compares both versions on the emulator.

/** The numbers of configs/movement.json. */
internal class Rules(source: JSONObject) {
    val person = source.getDouble("person")
    val smallest = source.getDouble("smallest")
    val tiny = source.getDouble("tiny")
    val climb = source.getDouble("climb")
    val body = source.getDouble("body")
    private val t = source.getJSONObject("throw")
    val lower = t.getDouble("lower")
    val flight = t.getDouble("flight")
    val above = t.getDouble("above")
    /** A hand further than this from the line of sight does nothing. Degrees. */
    val sight = source.getDouble("sight")
    val steady = source.getJSONObject("steady").let { Calm(it.getDouble("rest"), it.getDouble("gain"), it.getDouble("speed")) }
    val pick = Pick(source.getJSONObject("pick"))
    val fists = Fists(source.getJSONObject("fists"))
    val swing = Swing(source.getJSONObject("swing"))
    val panel = source.getJSONObject("panel").let { Trail(it.getDouble("pace"), it.getDouble("start"), it.getDouble("stop"), it.getDouble("ahead")) }
    val look = Look(source.getJSONObject("look"))

    /** How the eyes aim, see src/interaction/look.js. */
    class Look(l: JSONObject) {
        val spread = l.getDouble("spread")
        val settle = l.getDouble("settle")
        val calm = l.getDouble("calm")
        /** Seconds without a sample after which the head leads. */
        val stale = l.getDouble("stale")
        /** A shorter fist throws nothing. Seconds. */
        val hold = l.getDouble("hold")
        /** Eyes and head turn away from a hand that holds a pebble. It is lost beyond this. Degrees. */
        val keep = l.getDouble("keep")
        /** Eyes on a wall lead this far before it. Metres of a person. */
        val wall = l.getDouble("wall")
    }
    class Calm(val rest: Double, val gain: Double, val speed: Double)
    class Pick(p: JSONObject) {
        val hand = p.getDouble("hand")
        val rest = p.getDouble("rest")
        val head = p.getDouble("head")
        val span = p.getDouble("span")
        val step = p.getDouble("step")
    }
    class Trail(val pace: Double, val start: Double, val stop: Double, val ahead: Double)
    class Swing(s: JSONObject) {
        val reach = s.getDouble("reach")
        val calm = s.getDouble("calm")
        val start = s.getDouble("start")
        val stop = s.getDouble("stop")
        val hold = s.getDouble("hold")
        val lost = s.getDouble("lost")
        val keep = s.getDouble("keep")
        val against = s.getDouble("against")
        val still = s.getDouble("still")
        val rest = s.getDouble("rest")
        val gain = s.getDouble("gain")
        val top = s.getDouble("top")
        val rise = s.getDouble("rise")
        val fall = s.getDouble("fall")
        val stale = s.getDouble("stale")
        val head = s.getDouble("head")
    }
    class Fists(f: JSONObject) {
        val close = f.getDouble("close")
        val open = f.getDouble("open")
        val after = f.getDouble("after")
        val quiet = f.getDouble("quiet")
        val sight = f.getDouble("sight")
        val lost = f.getDouble("lost")
        val still = f.getDouble("still")
        val nearest = f.getDouble("nearest")
        val power = f.getDouble("power")
    }
}

/** How large a visitor may be beside one monument, and how to say it. */
internal class Sizes(private val rules: Rules, height: Double, private val lifeSize: Double) {
    class Preset(val label: String, val size: Double)

    val min = rules.smallest
    // A giant ends where the monument does.
    val max = max(1.0, (height / rules.person * 100).roundToInt() / 100.0)
    val presets = listOf(
        Preset("Tiny", rules.tiny), Preset("True size", max(min, 1 / lifeSize)),
        Preset("Human", 1.0), Preset("Giant", max),
    )

    fun clamp(size: Double) = if (size.isFinite()) size.coerceIn(min, max) else 1.0
    fun toSlider(size: Double) = ln(size / min) / ln(max / min)
    fun fromSlider(t: Double) = snap(min * (max / min).pow(t.coerceIn(0.0, 1.0)))
    /** An exact person is easy to find again. */
    fun snap(size: Double) = if (abs(ln(size)) < .06) 1.0 else size

    fun describe(size: Double): String {
        val tall = size * rules.person
        return if (tall >= 1) "%.${if (tall < 3) 2 else 1}f m tall".format(java.util.Locale.ROOT, tall)
        else "%.${if (tall < .1) 1 else 0}f cm tall".format(java.util.Locale.ROOT, tall * 100)
    }

    fun against(size: Double): String {
        val ratio = size * lifeSize
        if (abs(ratio - 1) < .02) return "life size"
        return if (ratio > 1) "1 : " + short(ratio) else short(1 / ratio) + " times life size"
    }

    private fun short(n: Double) = (if (n < 10) (n * 10).roundToInt() / 10.0 else n.roundToInt().toDouble()).toString().removeSuffix(".0")
}

internal data class Place(val x: Double, val y: Double, val z: Double) {
    val length get() = sqrt(x * x + y * y + z * z)
    operator fun minus(o: Place) = Place(x - o.x, y - o.y, z - o.z)
    /** The way to [o], as far as [t] says. */
    fun mix(o: Place, t: Double) = Place(x + (o.x - x) * t, y + (o.y - y) * t, z + (o.z - z) * t)
}

/** Every floor of a stage with the free height above it, in metres of the stage. */
internal class Ground(bytes: ByteArray, private val rules: Rules) {
    private val start = IntArray(CELLS + 1)
    private val floor: FloatArray
    private val room: FloatArray
    private val surface: ByteArray

    init {
        for (i in 0 until CELLS) start[i + 1] = start[i] + (bytes[i].toInt() and 255)
        val total = start[CELLS]
        require(bytes.size == CELLS + total * 5) { "Damaged ground map" }
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        floor = FloatArray(total) { view.getShort(CELLS + it * 4) / 100f }
        room = FloatArray(total) { (view.getShort(CELLS + it * 4 + 2).toInt() and 0xffff) / 100f }
        surface = bytes.copyOfRange(CELLS + total * 4, bytes.size)
    }

    private fun level(i: Int, j: Int, y: Double, tall: Double, climb: Double?): Double? {
        if (i < 0 || j < 0 || i >= NX || j >= NZ) return null
        var best: Double? = null
        for (k in start[j * NX + i] until start[j * NX + i + 1]) {
            if (room[k] < tall) continue
            val h = floor[k].toDouble()
            val old = best
            if (climb == null) {
                if (old == null || abs(h - y) < abs(old - y)) best = h
            } else if (h <= y + climb && (old == null || h > old)) best = h
        }
        return best
    }

    private fun blocked(i: Int, j: Int, y: Double, step: Double, tall: Double): Boolean {
        if (i < 0 || j < 0 || i >= NX || j >= NZ) return false
        for (k in start[j * NX + i] until start[j * NX + i + 1])
            if (floor[k] <= y + step && floor[k] + room[k].toDouble() >= y + tall) return false
        return true
    }

    /** The floor for feet at x and z with the whole body clear of walls, or null. */
    fun standing(x: Double, z: Double, y: Double, size: Double, landing: Boolean = false): Double? {
        val tall = rules.person * size
        val step = max(rules.climb * size, CELL * .65)
        val r = rules.body * size
        val i = floor((x - X) / CELL).toInt()
        val j = floor((z - Z) / CELL).toInt()
        val h = level(i, j, y, tall, if (landing) null else step) ?: return null
        val near = floor(r / CELL + .5).toInt()
        for (b in -near..near) for (a in -near..near) {
            if ((a == 0 && b == 0) || hypot(a.toDouble(), b.toDouble()) * CELL > r + CELL / 2) continue
            if (blocked(i + a, j + b, h, step, tall)) return null
        }
        return h
    }

    /** One step. Walls let the visitor slide along them. */
    fun walk(from: Place, dx: Double, dz: Double, size: Double): Place {
        // Long strides are cut up, so nobody passes through a thin wall.
        val n = max(1, ceil(hypot(dx, dz) / (CELL * .9)).toInt())
        var at = from
        repeat(n) {
            val (x, z) = dx / n to dz / n
            for ((a, b) in listOf(x to z, x to 0.0, 0.0 to z)) {
                if (a == 0.0 && b == 0.0) continue
                val h = standing(at.x + a, at.z + b, at.y, size) ?: continue
                at = Place(at.x + a, h, at.z + b)
                break
            }
        }
        return at
    }

    /** What lies under feet at x, y and z. */
    fun underfoot(x: Double, z: Double, y: Double): String {
        val i = floor((x - X) / CELL).toInt()
        val j = floor((z - Z) / CELL).toInt()
        if (i < 0 || j < 0 || i >= NX || j >= NZ) return SURFACES[0]
        val k = (start[j * NX + i] until start[j * NX + i + 1]).minByOrNull { abs(floor[it] - y) } ?: return SURFACES[0]
        return SURFACES[surface[k].toInt()]
    }

    private fun outside(x: Double, z: Double) = x < X || z < Z || x >= X + NX * CELL || z >= Z + NZ * CELL

    /** The floor under a point in the open air, or null for a point inside of something. */
    private fun under(x: Double, y: Double, z: Double): Double? {
        val cell = floor((z - Z) / CELL).toInt() * NX + floor((x - X) / CELL).toInt()
        var free: Double? = null
        for (k in start[cell] until start[cell + 1])
            if (y >= floor[k] && y <= floor[k] + room[k].toDouble()) free = floor[k].toDouble()
        return free
    }

    /** Whether a point is in the open air. Leaves of trees do not count. */
    fun free(x: Double, y: Double, z: Double) = outside(x, z) || under(x, y, z) != null

    /** Where a line of sight first meets something, on the floor before it, or null for the sky. */
    fun sight(from: Place, way: Place, reach: Double = 40.0): Place? {
        var last: Place? = null
        for (n in 0 until ceil(reach / (CELL / 3)).toInt()) {
            val d = n * CELL / 3
            val (x, y, z) = Place(from.x + way.x * d, from.y + way.y * d, from.z + way.z * d)
            if (outside(x, z)) {
                if (last != null) return null
                continue
            }
            last = Place(x, under(x, y, z) ?: return last, z)
        }
        return null
    }

    /**
     * Where somebody of this size lands who looks there. Eyes on a floor mean that place. Eyes on a wall,
     * or on a ledge too small to stand on, mean the thing itself, so the visitor stops far enough before
     * it to see it and a panel.
     */
    fun aimed(from: Place, way: Place, size: Double): Place? {
        val hit = sight(from, way) ?: return null
        val place = land(hit.x, hit.z, hit.y, size)
        val flat = hypot(way.x, way.z)
        val far = hypot(hit.x - from.x, hit.z - from.z)
        val step = rules.climb * size
        if (flat < .01 || place != null && abs(place.y - hit.y) <= step && from.y + way.y * far / flat - hit.y <= step) return place
        val d = (far - min(rules.look.wall * size, far / 2)) / flat
        val (x, y, z) = Place(from.x + way.x * d, from.y + way.y * d, from.z + way.z * d)
        return land(x, z, if (outside(x, z)) hit.y else under(x, y, z) ?: hit.y, size) ?: place
    }

    /** The nearest place to stand around a point, or null. */
    fun land(x: Double, z: Double, y: Double, size: Double, reach: Double = .6 + .5 * size): Place? {
        val n = ceil(reach / CELL).toInt()
        val tries = ArrayList<Triple<Double, Double, Double>>()
        for (b in -n..n) for (a in -n..n) {
            val d = hypot(a.toDouble(), b.toDouble()) * CELL
            if (d <= reach) tries += Triple(d, a * CELL, b * CELL)
        }
        for ((_, a, b) in tries.sortedBy { it.first })
            standing(x + a, z + b, y, size, true)?.let { return Place(x + a, it, z + b) }
        return null
    }

    companion object {
        private const val X = -9.0
        private const val Z = -8.0
        private const val CELL = .15
        private const val NX = 120
        private const val NZ = 133
        private const val CELLS = NX * NZ
        // In the order of src/orchestration/ground.js.
        private val SURFACES = listOf("stone", "grass", "earth", "wood", "water", "metal", "cloth")
    }
}

/** Keeps the direction of the eyes calm and passes over blinks and glances, see src/interaction/look.js. */
internal class Gazing(private val rules: Rules.Look) {
    private var at: Place? = null
    private var next: Place? = null
    private var since = 0.0

    fun at(way: Place, dt: Double): Place {
        val now = way.unit()
        val old = at
        val other = next
        when {
            old == null -> at = now
            angle(old, now) < rules.spread -> {
                at = pull(old, now, dt)
                next = null
            }
            other != null && angle(other, now) < rules.spread -> {
                next = pull(other, now, dt)
                since += dt
                if (since >= rules.settle) {
                    at = next
                    next = null
                }
            }
            else -> {
                next = now
                since = 0.0
            }
        }
        return at!!
    }

    private fun pull(from: Place, to: Place, dt: Double) = from.mix(to, 1 - exp(-dt / rules.calm)).unit()
    private fun Place.unit() = length.let { Place(x / it, y / it, z / it) }
}

/**
 * Steadies a hand, see src/interaction/steady.js. The trembling of a resting hand goes and a
 * moving hand does not lag behind.
 */
internal class Steady(private val rules: Rules.Calm) {
    private var calm: Place? = null
    private var raw = REST
    private var way = REST

    fun at(now: Place, dt: Double): Place {
        val old = calm
        if (old == null || dt <= 0) way = REST
        else {
            val d = now - raw
            way = way.mix(Place(d.x / dt, d.y / dt, d.z / dt), share(rules.speed, dt))
        }
        raw = now
        return (if (old == null || dt <= 0) now else old.mix(now, share(rules.rest + rules.gain * way.length, dt))).also { calm = it }
    }

    private fun share(hertz: Double, dt: Double) = 1 - 1 / (1 + 2 * PI * hertz * dt)

    private companion object {
        val REST = Place(0.0, 0.0, 0.0)
    }
}

/** Degrees between two directions. */
internal fun angle(a: Place, b: Place): Double {
    val size = a.length * b.length
    return if (size > 1e-9) Math.toDegrees(acos(((a.x * b.x + a.y * b.y + a.z * b.z) / size).coerceIn(-1.0, 1.0))) else 0.0
}

/**
 * How far the straightest of the four fingers is bent, see src/interaction/fists.js. Every
 * finger comes as four joints from the knuckle to the tip.
 */
internal fun bend(fingers: List<List<Place>>) = fingers.minOf { (a, b, c, d) -> angle(b - a, d - c) }

/** The size after two fists that hold the scene moved from one distance to another. */
internal fun stretch(from: Double, to: Double, size: Double, rules: Rules.Fists): Double {
    val start = max(rules.nearest, from)
    val way = to - start
    val span = start + sign(way) * max(0.0, abs(way) - rules.still)
    return size * (start / max(rules.nearest, span)).pow(rules.power)
}

/** Smoothed speed of a hand from its latest positions. */
internal class Tracker(private val span: Double = .09) {
    private val seen = ArrayDeque<Pair<Double, Place>>()

    fun add(at: Place, seconds: Double) {
        seen += seconds to at
        while (seen.size > 2 && seconds - seen.first().first > span) seen.removeFirst()
    }

    fun velocity(): Place {
        val (t0, a) = seen.firstOrNull() ?: return REST
        val (t1, b) = seen.last()
        val dt = t1 - t0
        return if (dt > .004) Place((b.x - a.x) / dt, (b.y - a.y) / dt, (b.z - a.z) / dt) else REST
    }

    companion object {
        val REST = Place(0.0, 0.0, 0.0)
    }
}

/** How long a hand has been at rest, see src/interaction/pick.js. */
internal class Resting(private val rules: Rules.Pick) {
    private var way = Tracker()
    private var quiet = 0.0
    val ready get() = quiet >= rules.rest

    /** Every frame, with null for a hand that nobody sees. */
    fun add(at: Place?, seconds: Double, dt: Double) {
        if (at == null) {
            way = Tracker()
            quiet = 0.0
            return
        }
        way.add(at, seconds)
        quiet = if (way.velocity().length < rules.hand) quiet + dt else 0.0
    }
}

/** Whether a hand wants a pebble. It has to be seen open before it closes, see src/interaction/pick.js. */
internal class Closing {
    var open = false
        private set
    var wants = false
        private set

    /** Every frame, with null for a hand that nobody sees. [free] while nothing else is held. */
    fun add(closed: Boolean?, free: Boolean) {
        if (closed != true || !free) wants = false else if (open) wants = true
        open = closed == false
    }

    fun taken() {
        wants = false
    }
}

/** Whether somebody walks. A nod or a glance to the side moves the head less. */
internal class Walking(private val limit: Double, span: Double) {
    private val way = Tracker(span)
    val now get() = way.velocity().length > limit

    fun add(head: Place, seconds: Double) = way.add(Place(head.x, 0.0, head.z), seconds)
}

/**
 * Walks by swinging the arms, see src/interaction/swing.js: one hand goes ahead while the other
 * goes back, and only the way along the line of sight counts.
 */
internal class Swinging(private val t: Rules.Swing) {
    private inner class Hand {
        var at: Place? = null
        private var place: Place? = null
        private var same = 0.0
        private var view = 0.0
        private var x = 0.0
        var slow = 0.0
        var energy = 0.0
        private var sign = 0
        private var low = 0.0
        private var high = 0.0
        var way = 0
        var stroke = -9.0

        fun see(p: Place?, head: Place, fx: Double, fz: Double, now: Double, dt: Double) {
            // Some headsets repeat the last place of a hand that they have lost.
            same = if (p != null && p == place) same + dt else 0.0
            place = p
            if (p != null && same < t.stale) read(Place(p.x - head.x, 0.0, p.z - head.z), fx, fz, now, dt) else at = null
        }

        private fun read(next: Place, fx: Double, fz: Double, now: Double, dt: Double) {
            val seen = next.x * fx + next.z * fz
            val old = at
            if (old == null || dt <= 0) {
                low = x
                high = x
                sign = 0
                slow = 0.0
            } else {
                // Turning the head or the body moves resting hands in one of these views only.
                val room = (next.x - old.x) * fx + (next.z - old.z) * fz
                val eyes = seen - view
                val step = if (room * eyes > 0) sign(room) * min(abs(room), abs(eyes)) else 0.0
                x += step
                slow += (step / dt - slow) * (1 - exp(-dt / .04))
                energy += (abs(slow) - energy) * (1 - exp(-dt / t.calm))
                low = min(low, x)
                high = max(high, x)
                val ahead = x - low > t.reach && sign < 1
                val back = high - x > t.reach && sign > -1
                if (ahead || back) {
                    sign = if (ahead) 1 else -1
                    if (ahead) high = x else low = x
                }
                if (sign > 0 && x >= high) {
                    low = x
                    stroke = now
                    way = 1
                }
                if (sign < 0 && x <= low) {
                    high = x
                    stroke = now
                    way = -1
                }
            }
            at = next
            view = seen
        }

        fun stop() {
            at = null
            energy = 0.0
            stroke = -9.0
        }
    }

    private val hands = List(2) { Hand() }
    private var pace = 0.0
    private var last = -9.0
    // How far the hands move against each other, and how long they have been at rest.
    private var against = 0.0
    private var quiet = 0.0

    /** Metres a second of a person, along the level direction [fx], [fz]. */
    fun frame(places: List<Place?>, head: Place, fx: Double, fz: Double, now: Double, dt: Double, stop: Boolean): Double {
        hands.forEachIndexed { i, h -> h.see(places[i], head, fx, fz, now, dt) }
        val (a, b) = hands
        val lost = hands.any { it.at == null }
        val both = hands.all { now - it.stroke < if (it.at == null) t.lost else t.hold }
        val seen = hands.filter { it.at != null }
        val energy = if (seen.isEmpty()) 0.0 else seen.sumOf { it.energy } / seen.size
        // With one hand out of sight the last common movement stays the measure.
        if (!lost) against += (-a.slow * b.slow - against) * (1 - exp(-dt / t.calm))
        quiet = if (seen.all { abs(it.slow) < t.still }) quiet + dt else 0.0
        val least = t.against * a.energy * b.energy
        val opposed = if (lost) against > -least else a.way != b.way && against > least
        if (both && seen.isNotEmpty() && opposed && energy > if (pace > 0) t.stop else t.start) last = now
        // Both hands stand still for an instant whenever they turn round.
        val goal = if (!stop && quiet < t.rest && now - last < t.keep && energy > t.stop) min(t.top, t.gain * energy) else 0.0
        pace += (goal - pace) * (1 - exp(-dt / if (goal > pace) t.rise else t.fall))
        if (stop || (goal == 0.0 && pace < .05)) pace = 0.0
        return pace
    }

    fun stop() {
        pace = 0.0
        against = 0.0
        quiet = 0.0
        last = -9.0
        hands.forEach { it.stop() }
    }
}

/** Small legs take small steps, see src/orchestration/size.js. */
internal fun legs(size: Double) = size.pow(.6)

/**
 * Keeps a panel before the visitor, see src/interaction/follow.js. It hangs on a circle round the
 * head and moves along it, never through the face, and every movement starts and ends softly.
 */
internal class Follower(private val rules: Rules.Trail, private val away: Double, private val start: Double = rules.start) {
    /** The head, the turn of the panel, the part of the full distance and how far it hangs below. */
    class Spot(val x: Double, val y: Double, val z: Double, val yaw: Double, val near: Double, val drop: Double) {
        internal fun list() = doubleArrayOf(x, y, z, yaw, near, drop)
    }

    private var at: DoubleArray? = null
    private val speed = DoubleArray(6)
    var moving = false
        private set
    val yaw get() = at?.get(3) ?: 0.0
    val near get() = at?.get(4) ?: 1.0
    val drop get() = at?.get(5) ?: 0.0
    val head get() = at?.let { Place(it[0], it[1], it[2]) } ?: Tracker.REST
    val place get() = at?.let(::place) ?: Tracker.REST

    private fun place(p: DoubleArray) = Place(p[0] - sin(p[3]) * away * p[4], p[1] - p[5] * p[4], p[2] - cos(p[3]) * away * p[4])

    /** [hold] keeps it where it is, [come] calls it, [slack] is how far it may fall behind. Returns whether it moved. */
    fun frame(goal: Spot, dt: Double, hold: Boolean = false, come: Boolean = false, slack: Double = start): Boolean {
        val want = goal.list()
        val now = at ?: run {
            at = want
            return true
        }
        val off = (place(now) - place(want)).length
        if (come || off > slack * away) moving = true
        if (moving && off < rules.stop * away && speed.all { abs(it) < rules.stop * rules.pace }) moving = false
        if (hold && !come) moving = false
        if (!moving) {
            speed.fill(0.0)
            return false
        }
        // The short way round.
        want[3] = now[3] + (want[3] - now[3]).let { it - 2 * PI * round(it / (2 * PI)) }
        for (i in now.indices) {
            val gap = now[i] - want[i]
            val pull = (speed[i] + rules.pace * gap) * dt
            val left = exp(-rules.pace * dt)
            now[i] = want[i] + (gap + pull) * left
            speed[i] = (speed[i] - rules.pace * pull) * left
        }
        return true
    }

    fun forget() {
        at = null
        moving = false
        speed.fill(0.0)
    }
}

/** Where a layer of waves lies after some seconds, the rule of src/orchestration/water.js. */
internal class Waves(source: JSONObject) {
    val name: String = source.getString("name")
    private val seconds = source.getDouble("seconds")
    private val shift = source.optJSONArray("shift")?.let { it.getDouble(0) to it.getDouble(1) }
    private val sway = source.optDouble("sway", 0.0)

    fun at(time: Double): Place {
        val t = (time / seconds) % 1
        if (shift != null) return Place(shift.first * t, 0.0, shift.second * t)
        return Place(abs(sway) * cos(t * 2 * PI), 0.0, sway * sin(t * 2 * PI))
    }
}

/** The flight from the hand to the landing place. u runs from 0 to 1. */
internal fun arc(from: Place, to: Place, u: Double): Place {
    val rise = .22 * hypot(to.x - from.x, to.z - from.z) + .35 * max(0.0, to.y - from.y)
    return Place(from.x + (to.x - from.x) * u, from.y + (to.y - from.y) * u + 4 * rise * u * (1 - u), from.z + (to.z - from.z) * u)
}

/** The body of the visitor in metres of the stage: how large it is and where its feet are. */
internal class Visitor(private val rules: Rules) {
    var size = 1.0
        private set
    var wanted = 1.0
        private set
    var at = Place(0.0, 0.0, 0.0)
        private set
    lateinit var sizes: Sizes
        private set
    private lateinit var ground: Ground

    fun enter(ground: Ground, sizes: Sizes, x: Double, z: Double) {
        this.ground = ground
        this.sizes = sizes
        wanted = sizes.clamp(wanted)
        size = wanted
        place(Place(x, 0.0, z))
    }

    fun grow(next: Double) {
        wanted = sizes.clamp(next)
    }

    /** Growth takes a moment, so nobody loses sight of where they are. */
    fun tick(dt: Double): Boolean {
        if (size == wanted) return false
        val left = ln(wanted / size)
        size = if (abs(left) < .002) wanted else size * exp(left * min(1.0, dt * 8))
        if (size == wanted) settle()
        return true
    }

    fun place(to: Place) {
        at = to
        settle()
    }

    /** A body that grew inside a doorway steps out of it. */
    private fun settle() {
        val h = ground.standing(at.x, at.z, at.y + .02, size)
        at = if (h != null) at.copy(y = h) else ground.land(at.x, at.z, at.y, size, 9.0) ?: at
    }

    /** A tracked body goes where it likes. Only the floor below it can change. */
    fun follow(x: Double, z: Double) {
        at = Place(x, ground.standing(x, z, at.y, size) ?: at.y, z)
    }

    /** Goes a step and returns how far it led. */
    fun walk(dx: Double, dz: Double): Place {
        val from = at
        at = ground.walk(from, dx, dz, size)
        return at - from
    }

    fun free(p: Place) = ground.free(p.x, p.y, p.z)
    fun floor() = ground.underfoot(at.x, at.z, at.y)

    /** Where somebody lands who looks that way from there, in metres of the stage. */
    fun look(from: Place, way: Place) = ground.aimed(from, way, size)
}
