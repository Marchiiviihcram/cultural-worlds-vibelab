package org.culturalworlds.gallery.content

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.eye.EyeTrackingProvider
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Positions in this file are real metres in the tracking space of the headset.

/** Head and level heading of the visitor. Falls back to a person who stands still. */
internal class Head {
    private val tracking = HMDTrackingProvider()
    var at = Place(0.0, 1.6, 0.0)
        private set
    var forward = Place(0.0, 0.0, -1.0)
        private set
    /** Whether the headset has told where it is. */
    var fixed = false
        private set

    /** Moves the head by hand after [read]. */
    fun lead(by: Place) {
        at = Place(at.x + by.x, at.y, at.z + by.z)
    }

    /** Turns the head round the origin after [read], in degrees. */
    fun turn(by: Double) {
        val (s, c) = Math.toRadians(by).let { kotlin.math.sin(it) to kotlin.math.cos(it) }
        fun round(p: Place) = Place(p.x * c - p.z * s, p.y, p.x * s + p.z * c)
        at = round(at)
        forward = round(forward)
    }

    /** Whether something lies within that many degrees of the line of sight. */
    fun sees(p: Place, degrees: Double) = angle(forward, p - at) < degrees

    fun start() = runCatching { tracking.start() }.getOrNull()
    fun stop() = runCatching { tracking.stop() }.let {}

    fun read() {
        val pose = tracking.latestData?.hmdPose ?: return
        val p = pose.position
        val f = pose.rotation.rotateVector(Vector3(0f, 0f, -1f))
        // Before the first fix every number is zero.
        if (!p.isFinite() || !f.isFinite() || p.length() < .01f || f.length() < .5f) return
        fixed = true
        at = Place(p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
        forward = Place(f.x.toDouble(), f.y.toDouble(), f.z.toDouble())
    }
}

/**
 * Where the visitor looks. The eyes need a permission of their own and are read only while this runs.
 * Nothing about them is kept or sent. Without them the middle of the view leads.
 */
internal class Gaze(private val rules: Rules.Look) {
    private var tracking: EyeTrackingProvider? = null
    private val calm = Gazing(rules)
    private var stamp = 0L
    private var way: Place? = null
    // Since the last sample. The eyes may be closed for a moment.
    private var age = 0.0
    private var script: RehearsedGaze? = null
    /** Whether the eyes lead, not the head. */
    var eyes = false
        private set
    /** The place of the eyes and their direction. */
    var from = Place(0.0, 1.6, 0.0)
        private set
    var ahead = Place(0.0, 0.0, -1.0)
        private set

    /** Asks for the eyes. Without the permission nothing would come. */
    fun open() {
        if (tracking != null) return
        tracking = EyeTrackingProvider()
        runCatching { tracking?.start() }.onFailure { android.util.Log.w(TAG, "No eye tracking", it) }
    }

    fun rehearse(file: File) {
        script = RehearsedGaze(file)
    }

    fun read(head: Head, seconds: Double, dt: Double) {
        script?.let { play ->
            val now = play.read(seconds)
            if (now != null) {
                from = Place(head.at.x, now.first, head.at.z)
                ahead = calm.at(now.second, dt)
                return
            }
            script = null
        }
        age += dt
        val data = tracking?.latestData
        if (data != null && data.timestamp != stamp) {
            stamp = data.timestamp
            val p = data.eyePose.position
            val f = data.eyePose.rotation.rotateVector(Vector3(0f, 0f, -1f))
            val seen = Place(f.x.toDouble(), f.y.toDouble(), f.z.toDouble())
            // There is no word about how good a sample is. Nobody can look out of the back of the head.
            if (p.isFinite() && f.isFinite() && f.length() > .5f && angle(seen, head.forward) < WIDEST) {
                val at = Place(p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
                if (!eyes) android.util.Log.i(TAG, "Eyes lead, %.0f degrees and %.2f m from the head".format(java.util.Locale.ROOT, angle(seen, head.forward), (at - head.at).length))
                eyes = true
                way = seen
                from = if ((at - head.at).length < NEAR) at else head.at
                age = 0.0
            }
        }
        if (eyes && age > rules.stale) {
            eyes = false
            android.util.Log.i(TAG, "Head leads, no eyes for a while")
        }
        if (!eyes) from = head.at
        ahead = calm.at(way?.takeIf { eyes } ?: head.forward, dt)
    }

    fun close() {
        runCatching { tracking?.stop() }
        tracking = null
    }

    private companion object {
        // Eyes turn by about 50 degrees at most.
        const val WIDEST = 65.0
        // The eyes are part of the head. Metres.
        const val NEAR = .3
        const val TAG = "CulturalWorlds"
    }
}

/** Plays eyes from a file, because an emulator has none. Debug builds only. */
internal class RehearsedGaze(file: File) {
    // Seconds, height of the eyes above the floor and their direction, which does not glide between the rows.
    private val rows = file.readLines().filter { it.isNotBlank() }.map { line -> line.trim().split(' ').map(String::toDouble) }
    private var began = -1.0

    fun read(seconds: Double): Pair<Double, Place>? {
        if (began < 0) began = seconds
        val i = rows.indexOfLast { it[0] <= seconds - began }
        if (i < 0 || i == rows.lastIndex) return null
        return rows[i].let { it[1] to Place(it[2], it[3], it[4]) }
    }
}

/** Where the palm of a hand is, and whether the hand is closed. */
internal class Fist(val at: Place, val closed: Boolean)

/** Both hands, or null for one that the cameras do not see. */
internal interface Hands {
    /**
     * Palms and fists. A pinch is never told of: the system takes it for a click at whatever the eyes
     * look at, so it belongs to the panel alone.
     */
    fun fists(seconds: Double): List<Fist?>
    /** Palms alone. Fingers are often hidden while an arm hangs, and nobody needs them to walk. */
    fun palms(seconds: Double): List<Place?>
    fun stop() {}
}

/** Tells a fist from an open hand. Two limits, so that a loose fist does not flicker. */
private class Folding(private val rules: Rules.Fists) {
    private var closed = false

    fun read(palm: Place?, fingers: List<List<Place>>?): Fist? {
        closed = fingers != null && bend(fingers) > if (closed) rules.open else rules.close
        return palm?.let { Fist(it, closed) }
    }
}

internal class TrackedHands(rules: Rules) : Hands {
    private val tracking = HandTrackingProvider().also { it.start() }
    private val fists = List(2) { Folding(rules.fists) }

    override fun fists(seconds: Double): List<Fist?> {
        val data = tracking.latestData ?: return listOf(null, null)
        return listOf(data.left, data.right).mapIndexed { i, hand ->
            val joints = hand?.places()
            fists[i].read(joints?.get(HandJoint.Index.PALM), joints?.let { all -> FINGERS.map { it.map(all::getValue) } })
        }
    }

    override fun palms(seconds: Double): List<Place?> {
        val data = tracking.latestData ?: return listOf(null, null)
        return listOf(data.left, data.right).map { hand ->
            hand?.handJoints?.firstOrNull { it.index == HandJoint.Index.PALM }?.position
                ?.takeIf { it.isFinite() && it.length() > .01f }?.let { Place(it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }
        }
    }

    /** Every joint by its name, or null if one is missing. */
    private fun HandPose.places(): Map<HandJoint.Index, Place>? {
        val all = handJoints.associate { it.index to it.position }
        if (NEEDED.any { all[it]?.isFinite() != true } || all.getValue(HandJoint.Index.PALM).length() < .01f) return null
        return all.mapValues { (_, p) -> Place(p.x.toDouble(), p.y.toDouble(), p.z.toDouble()) }
    }

    override fun stop() = tracking.stop()

    private companion object {
        // The bones of the four fingers, from the knuckle to the tip.
        val FINGERS = listOf(
            listOf(HandJoint.Index.INDEX_PROXIMAL, HandJoint.Index.INDEX_INTERMEDIATE, HandJoint.Index.INDEX_DISTAL, HandJoint.Index.INDEX_TIP),
            listOf(HandJoint.Index.MIDDLE_PROXIMAL, HandJoint.Index.MIDDLE_INTERMEDIATE, HandJoint.Index.MIDDLE_DISTAL, HandJoint.Index.MIDDLE_TIP),
            listOf(HandJoint.Index.RING_PROXIMAL, HandJoint.Index.RING_INTERMEDIATE, HandJoint.Index.RING_DISTAL, HandJoint.Index.RING_TIP),
            listOf(HandJoint.Index.LITTLE_PROXIMAL, HandJoint.Index.LITTLE_INTERMEDIATE, HandJoint.Index.LITTLE_DISTAL, HandJoint.Index.LITTLE_TIP),
        )
        val NEEDED = FINGERS.flatten() + HandJoint.Index.PALM
    }
}

/** Plays movements of the hands from a file, because an emulator has none. Debug builds only. */
internal class RehearsedHands(file: File, rules: Rules) : Hands {
    // Seconds, then x, y, z and the shape of the right hand and, if it is there, of the left one.
    // The shape is nothing for an open hand, one for a pinch and two for a fist.
    private val rows = file.readLines().filter { it.isNotBlank() }.map { line -> line.trim().split(' ').map(String::toDouble) }
    private var began = -1.0
    private val fists = List(2) { Folding(rules.fists) }

    /** Places and shapes of the left and the right hand. */
    private fun hands(seconds: Double): List<Pair<Place, Int>?> {
        if (began < 0) began = seconds
        val t = seconds - began
        val i = rows.indexOfLast { it[0] <= t }
        if (i < 0 || i == rows.lastIndex) return listOf(null, null)
        val (a, b) = rows[i] to rows[i + 1]
        val u = (t - a[0]) / (b[0] - a[0])
        return listOf(5, 1).map { k ->
            if (a.size < k + 4) null
            else Place(a[k], a[k + 1], a[k + 2]).mix(Place(b[k], b[k + 1], b[k + 2]), u) to a[k + 3].toInt()
        }
    }

    override fun fists(seconds: Double) = hands(seconds).mapIndexed { i, hand ->
        fists[i].read(hand?.first, hand?.let { (at, shape) ->
            // Three fingers are as crooked in a tight pinch as in a fist.
            List(4) { finger -> finger(at, if (shape == 0) 20.0 else if (shape == 1 && finger == 0) 95.0 else 165.0) }
        })
    }

    override fun palms(seconds: Double) = hands(seconds).map { it?.first }

    private fun finger(from: Place, fold: Double) = LENGTHS.indices.runningFold(from) { p, i ->
        val turn = Math.toRadians(fold * i / 2)
        Place(p.x, p.y - LENGTHS[i] * sin(turn), p.z - LENGTHS[i] * cos(turn))
    }

    private companion object {
        val LENGTHS = listOf(.045, .026, .022)
    }
}

/** Pebble, path and landing mark. */
internal class Pebble(parent: Entity) {
    private val root = Entity()
    private val ball = MeshResource.createSphere(1f)
    private val pebble = part(ball, 1f, .91f, .77f, 1f)
    private val dots = List(DOTS) { part(ball, 1f, .76f, .5f, 1f) }
    private val disc = part(MeshResource.createCylinder(1f, 1f), 1f, .76f, .5f, .6f)
    private val beam = part(MeshResource.createCylinder(1f, 1f), 1f, .76f, .5f, .22f)
    // By day the glow drowns in the light. A solid point with a dark edge shows on every floor.
    private val rim = part(MeshResource.createCylinder(1f, 1f), .06f, .08f, .16f, 1f)
    private val point = part(MeshResource.createCylinder(1f, 1f), 1f, .76f, .5f, 1f)

    init {
        root.enabled = false
        parent.addChild(root)
    }

    private fun part(mesh: MeshResource, r: Float, g: Float, b: Float, opacity: Float): Entity {
        // Marks on the ground glow, they add light to what lies behind them.
        val paint = UnlitMaterial.create(if (opacity < 1) BlendingMode.ADD else BlendingMode.OPAQUE)
        paint.setBaseColor(Color4(r * opacity, g * opacity, b * opacity, 1f))
        if (opacity < 1) paint.setDepthWrite(false)
        return Entity().also {
            it.components.set(ModelComponent(mesh, paint))
            root.addChild(it)
        }
    }

    private fun Entity.put(p: Place, wide: Double, high: Double = wide) {
        val pose = TransformComponent()
        pose.position = Vector3(p.x.toFloat(), p.y.toFloat(), p.z.toFloat())
        pose.scaleVector = Vector3(wide.toFloat(), high.toFloat(), wide.toFloat())
        components.set(pose)
    }

    /** Beads between two fists that hold the scene. */
    fun band(from: Place, to: Place) {
        root.enabled = true
        listOf(pebble, disc, beam, rim, point).forEach { it.enabled = false }
        dots.forEachIndexed { i, dot ->
            dot.enabled = true
            dot.put(from.mix(to, (i + 1.0) / (DOTS + 1)), .004)
        }
    }

    fun hold(at: Place) {
        root.enabled = true
        pebble.enabled = true
        pebble.put(at, .017)
        (dots + disc + beam + rim + point).forEach { it.enabled = false }
    }

    fun aim(from: Place, to: Place, u: Double = 0.0) {
        root.enabled = true
        pebble.enabled = true
        // Everything grows with its distance from the hand, or nobody would see it land.
        val far = sqrt((to.x - from.x).let { it * it } + (to.y - from.y).let { it * it } + (to.z - from.z).let { it * it })
        pebble.put(arc(from, to, u), .017 + .009 * far * u)
        dots.forEachIndexed { i, dot ->
            val t = u + (1 - u) * (i + 1) / (DOTS + 1)
            dot.enabled = true
            dot.put(arc(from, to, t), .004 + .0032 * far * t)
        }
        val mark = max(.34, .028 * far)
        disc.enabled = true
        disc.put(to.copy(y = to.y + .012 + .001 * far), mark, .006)
        listOf(rim to .42, point to .3).forEachIndexed { i, (part, wide) ->
            part.enabled = true
            part.put(to.copy(y = to.y + .012 + .001 * far + (.004 + .001 * far) * (i + 1)), mark * wide, .006)
        }
        // A giant throws just before the feet, where a beam would fill the view.
        beam.enabled = far > 1.8
        val tall = max(1.5, .1 * far)
        beam.put(to.copy(y = to.y + tall / 2), mark * .72, tall)
    }

    fun hide() {
        root.enabled = false
    }

    companion object {
        const val DOTS = 16
    }
}

/**
 * A dark veil that hides the jump to another place and lifts at once. While a stage is on its way
 * it only dims the one before, so that a touch has an answer.
 */
internal class Blink(parent: Entity) {
    private val veil = Entity()
    private val paint = UnlitMaterial.create(BlendingMode.FADE)
    private var left = 0.0
    /** How dark it stays. */
    var dim = 0.0

    init {
        paint.setBaseColor(Color4(.02f, .03f, .06f, 1f))
        paint.setCullingMode(MaterialCullingMode.FRONT)
        paint.setDepthWrite(false)
        paint.setDepthTest(false)
        veil.components.set(ModelComponent(MeshResource.createSphere(.3f), paint))
        veil.enabled = false
        parent.addChild(veil)
    }

    fun start(head: Place) {
        left = 1.0
        frame(0.0, head)
    }

    fun clear() {
        left = 0.0
        dim = 0.0
        veil.enabled = false
    }

    fun frame(dt: Double, head: Place) {
        if (left <= 0 && dim <= 0) return
        left = if (left < dim) min(dim, left + dt * 4) else max(dim, left - dt * 4)
        veil.enabled = left > 0
        paint.setOpacity(left.coerceIn(0.0, 1.0).toFloat())
        val pose = TransformComponent()
        pose.position = Vector3(head.x.toFloat(), head.y.toFloat(), head.z.toFloat())
        veil.components.set(pose)
    }
}

/**
 * Picks up a pebble with a closed hand. It flies to where the visitor looks when the hand opens.
 * Two fists hold the scene itself and change the size of the visitor.
 */
internal class Thrower(parent: Entity, private val rules: Rules) {
    private class Held(val hand: Int, val from: Place, val eye: Place, val since: Double) {
        var seen = since
        var at = from
        var target: Place? = null
    }

    private class Grip(val size: Double, rules: Rules) {
        val steady = List(2) { Steady(rules.steady) }
        var from = 0.0
        var lost = 0.0
    }

    private class Flight(val from: Place, val to: Place, val target: Place) {
        var u = 0.0
    }

    private val pebble = Pebble(parent)
    val blink = Blink(parent)
    // Hands often close by themselves while the arms swing. A fist waits here until the hand and
    // the visitor are calm.
    private val close = List(2) { Closing() }
    private val rest = List(2) { Resting(rules.pick) }
    // Whether the present fist has been told of.
    private val told = BooleanArray(2)
    private val walk = Walking(rules.pick.head, rules.pick.span)
    private var held: Held? = null
    private var flight: Flight? = null
    // How long a pebble stays on the hand after a fist that was too short to aim.
    private var glimpse = 0.0
    private var grip: Grip? = null
    // How long both hands have been fists at rest, and the way of each.
    private var clenched = 0.0
    private val ways = List(2) { Tracker() }
    val busy get() = held != null || flight != null
    val gripping get() = grip != null
    /** Whether a hand is a fist. The system may take it for a click, so the panel must not listen. */
    var closed = false
        private set

    fun drop() {
        held = null
        flight = null
        grip = null
        clenched = 0.0
        closed = false
        pebble.hide()
    }

    /** Whether both fists hold the scene. [grow] hears of every new size. */
    private fun grasp(seconds: Double, dt: Double, all: List<Fist?>, head: Head, visitor: Visitor, grow: (Double) -> Unit): Boolean {
        val f = rules.fists
        all.forEachIndexed { i, p -> if (p != null) ways[i].add(p.at, seconds) }
        val palms = all.map { it?.takeIf { p -> head.sees(p.at, if (grip == null) f.sight else f.lost) } }
        val now = grip ?: run {
            // Fists in passing mean nothing, nor do those of somebody who walks.
            val still = palms.indices.all { palms[it]?.closed == true && ways[it].velocity().length < f.quiet }
            clenched = if (still && !walk.now) clenched + dt else 0.0
            if (clenched == 0.0 || clenched < f.after) return false
            drop()
            glimpse = 0.0
            Grip(visitor.wanted, rules).also { grip = it }
        }
        now.lost = if (palms.any { it == null }) now.lost + dt else 0.0
        if (palms.any { it?.closed == false } || now.lost > GRACE) {
            drop()
            return false
        }
        if (now.lost > 0) return true
        val (a, b) = palms.mapIndexed { i, p -> now.steady[i].at(p!!.at, dt) }
        val span = (a - b).length
        if (now.from == 0.0) now.from = span
        grow(visitor.sizes.snap(stretch(now.from, span, now.size, f)))
        pebble.band(a, b)
        return true
    }

    /** The pebble lies on the closed hand, where it can be seen. */
    private fun Place.above() = copy(y = y + rules.above)

    /**
     * [look] finds the place to land where the visitor looks. [show] turns metres of the stage into real
     * ones. [fly] hears the pebble go. [hurried] hears of a fist that was too short. [arrive] moves the
     * visitor. [tell] hears what became of every fist.
     */
    fun frame(
        seconds: Double, dt: Double, hands: Hands?, head: Head, visitor: Visitor,
        look: () -> Place?, show: (Place) -> Place, fly: () -> Unit, hurried: () -> Unit, grow: (Double) -> Unit, tell: (String) -> Unit, arrive: (Place) -> Unit,
    ) {
        val all = hands?.fists(seconds) ?: listOf(null, null)
        walk.add(head.at, seconds)
        all.forEachIndexed { i, hand -> rest[i].add(hand?.at, seconds, dt) }
        closed = all.any { it?.closed == true }
        flight?.let {
            it.u += dt / rules.flight
            if (it.u < 1) return pebble.aim(it.from, it.to, it.u)
            drop()
            blink.start(head.at)
            arrive(it.target)
            return
        }
        val gripped = grip != null
        val grasped = hands != null && grasp(seconds, dt, all, head, visitor, grow)
        val seen = all.map { it?.takeIf { p -> head.sees(p.at, rules.sight) } }
        if (glimpse > 0 && seconds > glimpse) {
            glimpse = 0.0
            pebble.hide()
        }
        seen.forEachIndexed { i, hand ->
            // A hand that comes into view as a fist has not closed. It has to open first.
            val opened = close[i].open
            close[i].add(hand?.closed, held == null && !grasped && !gripped)
            if (all[i]?.closed != true) told[i] = false
            else if (!told[i] && held == null && !grasped) {
                told[i] = true
                if (hand == null) tell("waits, out of sight")
                else if (!opened) tell("waits, came closed")
                else if (walk.now) tell("waits, while walking")
                else if (!rest[i].ready) tell("waits, hand not at rest")
            }
            if (hand != null && !grasped && held == null && close[i].wants && rest[i].ready && !walk.now) {
                close[i].taken()
                held = Held(i, hand.at, head.at, seconds)
                glimpse = 0.0
                tell("holds a pebble")
            }
        }
        if (grasped) return
        val now = held ?: return
        fun lose(why: String) {
            tell("loses the pebble, $why")
            drop()
        }
        // Whoever walks off does not throw.
        if (hypot(head.at.x - now.eye.x, head.at.z - now.eye.z) > rules.pick.step) return lose("a step")
        // The head may turn away to look somewhere, so the hand counts as long as the cameras see it.
        val hand = all[now.hand]?.takeIf { head.sees(it.at, rules.look.keep) }
        if (hand == null) {
            if (seconds - now.seen > AWAY) lose("out of sight")
            return
        }
        now.seen = seconds
        // Whoever lowers the hand is done with it. It opens on the way down without a wish to throw.
        if (hand.at.y - now.from.y < -rules.lower) return lose("taken back")
        if (hand.closed) {
            now.at = hand.at
            now.target = look()
            now.target?.let { pebble.aim(now.at.above(), show(it)) } ?: pebble.hold(now.at.above())
            return
        }
        // The place that was shown last counts, for the eyes often go on before the fingers are open.
        val target = now.target
        when {
            seconds - now.since < rules.look.hold -> {
                lose("open again after %.2f s".format(java.util.Locale.ROOT, seconds - now.since))
                // Most people try a short grip first. The pebble shows them that there is something to hold.
                pebble.hold(now.at.above())
                glimpse = seconds + .7
                hurried()
            }
            target == null -> lose("no place to stand there")
            else -> {
                held = null
                flight = Flight(now.at.above(), show(target), target)
                fly()
            }
        }
    }

    private companion object {
        /** A hand may leave the cameras for a moment. Seconds. */
        const val GRACE = .35
        /** The same for a hand with a pebble, which only has to open again. */
        const val AWAY = .6
    }
}
