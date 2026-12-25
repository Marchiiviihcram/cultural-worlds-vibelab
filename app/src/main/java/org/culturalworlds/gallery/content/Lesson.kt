package org.culturalworlds.gallery.content

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

// The introduction of src/interaction/lesson.js and src/platform/guide.js for the headset: hands of
// glass show one movement after the other, and a step is over once the visitor has done it.

/** One step of configs/lessons.json. */
internal class Demo(step: JSONObject) {
    // Some steps are different where the eyes aim.
    private val source = step.optJSONObject("gaze")?.let { own ->
        JSONObject(step.toString()).also { all -> own.keys().forEach { all.put(it, own.get(it)) } }
    } ?: step

    /** Time, then the place seen from the eyes, how far the hand points up, its shape and how much of it. */
    private class Row(row: JSONArray) {
        val time = row.getDouble(0)
        val at = Place(row.getDouble(1), row.getDouble(2), row.getDouble(3))
        val pitch = row.getDouble(4)
        val shape: String = row.getString(5)
        val amount = row.getDouble(6)
    }

    class Hand(val at: Place, val pitch: Double, val shape: String, val amount: Double) {
        /** The mesh of assets/guide/hands.glb. */
        fun mesh(right: Boolean): String {
            val n = (amount * POSES).roundToInt()
            return (if (n > 0) "$shape-$n" else "open") + if (right) "-right" else "-left"
        }
    }

    /** Whether the pebble has a place to land, and how far it has flown, 0 to 1. */
    class Toss(val aimed: Boolean, val flown: Double)

    val id: String = source.getString("id")
    val title: String = source.getString("title")
    val mode: String = source.getString("mode")
    val text = source.getJSONArray("text").let { all -> List(all.length(), all::getString) }
    val event: String = source.getJSONObject("goal").getString("event")
    val amount = source.getJSONObject("goal").getDouble("amount")
    private val both = source.optBoolean("both")
    private val right = source.optJSONArray("right")?.let { all -> List(all.length()) { Row(all.getJSONArray(it)) } }
    private val arms = source.optJSONObject("arms")
    private val pebble = source.optJSONObject("pebble")
    private val length = arms?.getDouble("seconds") ?: right!!.last().time

    private fun follow(t: Double): Hand {
        val rows = right!!
        val i = rows.indexOfLast { it.time <= t }.coerceAtLeast(0)
        val (a, b) = rows[i] to rows[min(i + 1, rows.lastIndex)]
        val u = if (a === b) 0.0 else (t - a.time) / (b.time - a.time)
        val s = u * u * (3 - 2 * u)
        return Hand(a.at.mix(b.at, s), a.pitch + (b.pitch - a.pitch) * s, a.shape, a.amount + (b.amount - a.amount) * s)
    }

    private fun arm(side: Int, turn: Double, arms: JSONObject): Hand {
        val a = Math.toRadians(turn)
        val b = Math.toRadians(turn + arms.getDouble("elbow"))
        val at = Place(
            side * .19, -.24 - .29 * cos(a) - .34 * cos(b) + arms.getDouble("lift"),
            .04 - .29 * sin(a) - .34 * sin(b) - arms.getDouble("ahead"),
        )
        return Hand(at, turn + arms.getDouble("elbow") - 90, arms.getString("shape"), arms.getDouble("bend"))
    }

    /** The left and the right hand after some seconds, or null for one that is not needed. */
    fun show(seconds: Double): List<Hand?> {
        val t = seconds % length
        if (arms != null) {
            val turn = arms.getDouble("turn") * sin(2 * PI * t / length)
            return listOf(arm(-1, -turn, arms), arm(1, turn, arms))
        }
        val hand = follow(t)
        return listOf(if (both) Hand(hand.at.copy(x = -hand.at.x), hand.pitch, hand.shape, hand.amount) else null, hand)
    }

    fun toss(seconds: Double): Toss? {
        val p = pebble ?: return null
        val t = seconds % length
        val (pick, go, land) = Triple(p.getDouble("pick"), p.getDouble("go"), p.getDouble("land"))
        if (t < pick || t >= land) return null
        return Toss(t >= p.getDouble("aim"), max(0.0, (t - go) / (land - go)))
    }

    private companion object {
        const val POSES = 4
    }
}

/** Goes through the steps. [change] hears of every new one, and of null at the end. */
internal class Lesson(source: JSONObject, private val change: (Demo?) -> Unit) {
    private val praise = source.getDouble("praise")
    private val steps = source.getJSONArray("steps").let { all -> List(all.length()) { Demo(all.getJSONObject(it)) } }
    private var i = -1
    private var sum = 0.0
    private var left = -1.0
    val near = source.getDouble("near")
    val count = steps.size

    /** What the panel shows. */
    var step by mutableStateOf<Demo?>(null)
        private set
    /** How much of the goal is reached, in tenths, so that the panel is not drawn on every frame. */
    var done by mutableStateOf(0)
        private set
    val number get() = steps.indexOf(step) + 1

    private fun go(next: Int) {
        i = if (next < steps.size) next else -1
        sum = 0.0
        left = -1.0
        done = 0
        step = steps.getOrNull(i)
        change(step)
    }

    fun start() = go(0)
    fun next() = if (i >= 0) go(i + 1) else Unit
    fun close() = if (i >= 0) go(steps.size) else Unit

    /** What the visitor did. Amounts add up. */
    fun hear(event: String, amount: Double = 1.0) {
        val now = steps.getOrNull(i) ?: return
        if (left > 0 || now.event != event) return
        sum += amount
        done = min(10, (sum / now.amount * 10).toInt())
        if (sum >= now.amount - 1e-6) {
            done = 10
            left = praise
        }
    }

    fun tick(dt: Double) {
        if (left <= 0) return
        left -= dt
        if (left <= 0) go(i + 1)
    }
}

/** The hands of glass with their pebble. All lengths are real metres of the room of the visitor. */
internal class Guide(private val space: Entity, private val rules: Rules, near: Double) {
    private var model: Entity? = null
    private val meshes = HashMap<String, Entity>()
    private val shown = arrayOfNulls<String>(2)
    private val pebble = Pebble(space)
    private val trail = Follower(rules.panel, near, .35)
    private var time = 0.0
    // Where the pebble of the glass hand flies.
    private var goal: Place? = null

    suspend fun load() {
        if (model == null) model = withContext(NonCancellable + Dispatchers.IO) { Entity.load("asset://gallery/hands.glb") }
    }

    fun begin() {
        time = 0.0
        trail.forget()
        hide()
    }

    fun hide() {
        shown.forEachIndexed { i, _ -> pick(i, null) }
        pebble.hide()
    }

    private fun pick(i: Int, name: String?): Entity? {
        if (shown[i] != name) {
            shown[i]?.let { meshes[it]?.enabled = false }
            shown[i] = name
            name?.let { meshes[it]?.enabled = true }
        }
        return meshes[name]
    }

    /** Hangs the hands into the room and hides them. Only on the main thread. */
    private fun unpack(): Boolean {
        val all = model ?: return false
        if (meshes.isEmpty()) {
            space.addChild(all)
            for (side in listOf("left", "right")) for (name in listOf("open") + listOf("pinch", "fist").flatMap { s -> (1..4).map { "$s-$it" } })
                all.findEntity("$name-$side")?.let {
                    meshes["$name-$side"] = it
                    it.enabled = false
                }
        }
        return true
    }

    /**
     * [look] finds the place where the visitor looks, so that the light follows their eyes already here.
     * [show] turns metres of the stage into real ones.
     */
    fun frame(step: Demo, dt: Double, head: Head, yaw: Double, look: () -> Place?, show: (Place) -> Place) {
        if (!unpack()) return
        time += dt
        trail.frame(Follower.Spot(head.at.x, head.at.y, head.at.z, yaw, 1.0, 0.0), dt)
        val (s, c) = sin(trail.yaw) to cos(trail.yaw)
        val eye = trail.head
        fun turned(p: Place) = Place(p.x * c + p.z * s, p.y, p.z * c - p.x * s)
        fun real(p: Place) = turned(p).let { Place(eye.x + it.x, eye.y + it.y, eye.z + it.z) }
        val hands = step.show(time)
        hands.forEachIndexed { i, hand ->
            val mesh = pick(i, hand?.mesh(i == 1)) ?: return@forEachIndexed
            val at = real(hand!!.at)
            val pose = TransformComponent()
            pose.position = Vector3(at.x.toFloat(), at.y.toFloat(), at.z.toFloat())
            pose.setQuaternion(EulerAngles(hand.pitch.toFloat(), Math.toDegrees(trail.yaw).toFloat(), 0f).toQuat())
            mesh.components.set(pose)
        }
        val toss = step.toss(time)
        when {
            toss != null -> {
                val hand = hands[1]!!.at
                val tip = real(hand.copy(y = hand.y + rules.above))
                if (toss.flown == 0.0) goal = if (toss.aimed) look() else null
                goal?.let { pebble.aim(tip, show(it), toss.flown) } ?: pebble.hold(tip)
            }
            hands.all { it?.shape == "fist" && it.amount > .95 } -> pebble.band(real(hands[0]!!.at), real(hands[1]!!.at))
            else -> pebble.hide()
        }
    }
}

/** What the panel says during a step. */
@Composable
internal fun LessonPage(lesson: Lesson, step: Demo, trouble: String?) {
    val well = lesson.done == 10
    Column(
        Modifier.width(720.dp).background(Color(0xee0f1930), RoundedCornerShape(34.dp)).padding(horizontal = 40.dp, vertical = 30.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        BasicText("${lesson.number} of ${lesson.count}  ·  ${step.title}", style = TextStyle(color = Color(0xffffda99), fontSize = 36.sp, fontWeight = FontWeight.SemiBold))
        if (trouble != null) Line(trouble)
        else if (well) Line("Well done!")
        else step.text.forEach { Line(it) }
        val line = RoundedCornerShape(5.dp)
        Box(Modifier.fillMaxWidth().height(10.dp).background(Color(0xff3a4767), line)) {
            Box(Modifier.fillMaxWidth(lesson.done / 10f).height(10.dp).background(Color(0xffffc281), line))
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
            Choice(if (lesson.number == lesson.count) "Finish" else "Next", Modifier.weight(1f), lesson::next)
            Choice("Close", Modifier.weight(1f), lesson::close)
        }
    }
}

@Composable
private fun Line(text: String) = BasicText(text, style = TextStyle(color = Color(0xfffff5da), fontSize = 28.sp, lineHeight = 38.sp))

@Composable
private fun Choice(text: String, room: Modifier, act: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Pressable(act, room.background(Color(0xff26365c), shape), shape, text) {
        BasicText(text, Modifier.padding(22.dp), style = TextStyle(color = Color(0xffffda99), fontSize = 30.sp, textAlign = TextAlign.Center))
    }
}
