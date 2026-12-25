package org.culturalworlds.gallery.content

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.AssetManager
import android.content.res.Configuration
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.ecs.*
import com.pico.spatial.core.ecs.light.ShadowProjectionType
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.ImageBasedLightingGenerationOption
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap

private const val TAG = "CulturalWorlds"
private const val LINEAR = 0
private const val MAP = 2
// Entered in place of a stage while the table is shown.
private const val MAP_ROOM = -2

private fun Entity.place(x: Float, y: Float, z: Float, scale: Float = 1f) {
    val transform = TransformComponent()
    transform.position = Vector3(x, y, z)
    transform.scaleVector = Vector3(scale, scale, scale)
    components.set(transform)
}

/** How many stages the headset can hold beside the one in view. Each takes about 100 MB. */
private fun spare(context: Context) = ActivityManager.MemoryInfo().let {
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    if (it.lowMemory) 0 else if (it.availMem < 1L shl 30) 1 else 2
}

private fun JSONObject.float(name: String) = getDouble(name).toFloat()

private fun JSONArray.float(i: Int) = getDouble(i).toFloat()
private fun FloatArray.mix(to: FloatArray, t: Float) = FloatArray(size) { this[it] + (to[it] - this[it]) * t }
// Shared colours are linear, while this renderer expects sRGB.
private fun color(r: Float, g: Float, b: Float): Color4 {
    fun encode(v: Float) = v.coerceIn(0f, 1f).pow(1 / 2.2f)
    return Color4(encode(r), encode(g), encode(b), 1f)
}

/** Turns an entity so that its light, or its back, points away from the given direction. */
private fun aim(x: Float, y: Float, z: Float) =
    EulerAngles(-Math.toDegrees(asin(y.coerceIn(-1f, 1f)).toDouble()).toFloat(),
        Math.toDegrees(atan2(x, z).toDouble()).toFloat(), 0f).toQuat()

/** The same day as in the browser, read from the table that sync.js writes. */
private class Daylight(source: JSONObject) {
    private val rows = source.getJSONArray("rows").let { all ->
        List(all.length()) { i -> all.getJSONArray(i).let { row -> FloatArray(row.length()) { row.float(it) } } }
    }
    val night = source.getJSONObject("hours").float("night")
    val noon = source.getJSONObject("hours").float("day")
    val cycle = source.float("cycle")
    private val peak = source.float("peak")

    /** [still] is the hour of the day whose shadows are painted, [peak] the brightness that glow.js divided by. */
    class Moment(private val v: FloatArray, val hour: Float, val still: Boolean, private val peak: Float) {
        val morning get() = hour < 12f
        val key get() = floatArrayOf(v[0], v[1], v[2])
        val keyColor get() = color(v[3], v[4], v[5])
        val keyLight get() = v[6]
        val ambient get() = v[7]
        val lamps get() = v[8]
        // Colours of a material may be brighter than white.
        val glow get() = (peak * lamps).pow(1 / 2.2f).let { Color4(it, it, it, 1f) }
        val dusk get() = v[9]
        val disc get() = floatArrayOf(v[10], v[11], v[12])
        val discColor get() = color(v[13], v[14], v[15])
        val elevation get() = v[16]
        val day get() = elevation > -.5f
    }

    fun at(hour: Float): Moment {
        val place = (hour.mod(24f) / 24f) * (rows.size - 1)
        val i = place.toInt().coerceAtMost(rows.size - 2)
        val (a, b) = rows[i] to rows[i + 1]
        val v = a.mix(b, place - i)
        // The key jumps from sun to moon while it is dark. Never blend the two places.
        if (a[6] == 0f || b[6] == 0f) (if (a[6] == 0f) b else a).copyInto(v, 0, 0, 6)
        return Moment(v, hour.mod(24f), hour == noon, peak)
    }
}

/** Owns every loaded model, so nothing outlives the stage that asked for it. */
private class Exhibition(private val stages: JSONArray, private val assets: AssetManager, private val spare: () -> Int) {
    val root = Entity()
    private val models = HashMap<String, Entity>()
    // The shadows of a moving sun by their file, see Shadows.kt. Their entities are among the models.
    private val sweeps = HashMap<String, Sweep>()
    private var shown = emptySet<String>()
    // The files of the stage that was asked for last, which stage that is, and the way there.
    private var asked = emptySet<String>()
    private var goal = -1
    private var layoutGoal = LINEAR
    private var way = 1
    // The files that somebody waits for, and with them those that are kept if they are there.
    private var wanted = emptySet<String>()
    private var needed = emptySet<String>()
    // Loads by file, those that have begun, and a number that changes when one of them ends.
    private val loads = HashMap<String, Deferred<Unit>>()
    private val busy = HashSet<String>()
    private val turn = MutableStateFlow(0)
    private val loader = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Sun, moon and lamps used to light every pixel together, which took the headset four times
    // as long as it has. Only the sun and the lamp over the table still do. The rest is
    // painted on the models beforehand by glow.js and brightens with the hour.
    private var glow = emptyList<Pair<Entity, List<UnlitMaterial>>>()
    // The shadows of the sun at the hour of the day, from shade.js, and those of a moving sun. Only
    // the table, and a bay whose file is still on its way, have live ones.
    private var veil: Entity? = null
    private var veils = emptyList<UnlitMaterial>()
    private var sweep: Sweep? = null
    /** Whether the sun moves, so that a stage needs the shadows of a whole day. */
    private var moves = false
    // How far the shadows have settled from the moving to the resting ones.
    private var calm = 1f
    // What throws and catches live shadows, and whether it does. The mark alone costs the headset
    // six percent of a frame, even when the sun throws none.
    private var solid = emptyList<Entity>()
    private var live: Boolean? = null
    // The sun moves on every frame of a time-lapse, but most of what hangs on the hour stands still
    // for long. What was written last is not written again.
    private val written = HashMap<Any, Any>()
    // What the hour colours: the material, and its tint at night and at dusk.
    private var tints = emptyList<Triple<UnlitMaterial, FloatArray, FloatArray>>()
    private val reading = Entity().also(root::addChild)
    private val key = Entity().also(root::addChild)
    private val heaven = DrawOrderGroup.create()
    private var stage = stages.getJSONObject(0)
    private var layout = LINEAR
    private var backdrop = emptyMap<String, Pair<Entity, UnlitMaterial>>()
    private var waves = emptyList<Pair<Waves, Entity>>()
    var studio: StageEnvironmentLightingComponent? = null
    // The stage grows and shrinks around the visitor, who always measures real metres.
    private var scale = 1f
    private var moment: Daylight.Moment? = null
    private val shadows get() = ShadowProjectionType.Fixed(1f * scale, 70f * scale, 30f * scale, 30f * scale)

    /** A file and its place. Nobody waits for a [late] one, it joins the stage when it is there. */
    private class Wish(val file: String, val x: Float, val y: Float, val z: Float, val scale: Float = 1f, val late: Boolean = false)

    // The late files of the stage in view, and the order in which files are read.
    private var joining = emptyMap<String, Wish>()
    private var order = emptyList<String>()
    private val waiting = HashSet<String>()
    // Moving shadows that could not be read. Only then live ones take their place.
    private val broken = HashSet<String>()
    // How far moving shadows have come out since they are there.
    private var dawn = 1f

    private fun wishes(index: Int, layout: Int): List<Wish> {
        val stage = stages.getJSONObject(index)
        if (layout == MAP) return buildList {
            // The sky sits lower, because the table brings its own floor.
            add(Wish(stage.getString("id") + "-sky", 0f, 0f, 0f))
            add(Wish("sun", 0f, 0f, 0f))
            add(Wish("table", 0f, 0f, 0f))
            add(Wish("marker", stage.float("mapX"), stage.float("mapY"), stage.float("mapZ"), stage.float("mapScale")))
            for (i in 0 until stages.length()) stages.getJSONObject(i).let {
                add(Wish(it.getString("id") + "-far", it.float("mapX"), it.float("mapY"), it.float("mapZ"), it.float("mapScale")))
            }
        }
        val z = -stage.float("viewZ")
        return buildList {
            // What takes longest comes first.
            add(Wish(stage.getString("id"), 0f, 0f, z))
            add(Wish(stage.getString("id") + "-sky", 0f, 0f, z))
            add(Wish("sun", 0f, 0f, z))
            // Hides what lies behind it, so that the headset need not light it. See core.js.
            add(Wish(stage.getString("id") + CORE, 0f, 0f, z, late = true))
            if (moves) add(Wish(stage.getString("id") + LAPSE, 0f, 0f, z, late = true))
            if (layout == LINEAR) for (i in listOf(index + 1, index - 1)) if (i in 0 until stages.length()) {
                val next = stages.getJSONObject(i)
                add(Wish(next.getString("id") + "-far", next.float("x") - stage.float("x"), 0f, next.float("z") - stage.float("z") + z, late = true))
            }
        }
    }

    /**
     * Loads one file, together with others. A load that has begun cannot be stopped. If the visitor
     * has gone on by then, it holds up nobody, and its model is kept only for a stage next door.
     */
    private fun fetch(file: String): Deferred<Unit> = loads.getOrPut(file) {
        loader.async<Unit> {
            try {
                waiting += file
                try {
                    turn.first { file !in wanted || busy.count { it in wanted } < room && foremost(file) }
                } finally {
                    waiting -= file
                }
                if (file !in wanted) return@async
                busy += file
                turn.value++
                val model = try {
                    if (file.endsWith(LAPSE)) withContext(Dispatchers.IO) { Sweep.load(assets, file) }.let { sweeps[file] = it; it.root }
                    else withContext(Dispatchers.IO) { Entity.load("asset://gallery/$file.glb") }
                } catch (e: Exception) {
                    // Whoever waits for the file says so too. A stage next door tries again when it is entered.
                    if (e !is CancellationException) {
                        android.util.Log.w(TAG, "Not loaded $file", e)
                        if (file.endsWith(LAPSE)) broken += file
                    }
                    throw e
                } finally {
                    busy -= file
                    turn.value++
                }
                model.enabled = false
                if (file in needed) {
                    models[file] = model
                    if (file.endsWith(CORE) || file.length == 2) shade(model)
                    root.addChild(model)
                    joining[file]?.let(::join)
                    // The time-lapse may have begun while the stage was already in view.
                    if (file.endsWith(LAPSE) && sweep == null) {
                        follow()
                        prepare()
                        turn.value++
                    }
                } else drop(file, model)
            } finally {
                loads.remove(file)
            }
        }
    }

    /** How many files may load side by side. While nobody waits for them, one, so that the picture stays smooth. */
    private val room get() = if (shown.isNotEmpty() && shown == asked) 1 else LOADS

    /** Whether no other file that waits comes before this one. */
    private fun foremost(file: String): Boolean {
        fun place(it: String) = order.indexOf(it).let { i -> if (i < 0) order.size else i }
        val mine = place(file)
        return waiting.none { it != file && it in wanted && place(it) < mine }
    }

    /** Puts a model in its place and shows it. */
    private fun join(wish: Wish) {
        val model = models[wish.file] ?: return
        model.place(wish.x, wish.y, wish.z, wish.scale)
        // Moving shadows show themselves.
        if (!wish.file.endsWith(LAPSE)) model.enabled = true
        // The paving in front of a bay has no room on the table.
        model.findEntity("Forecourt")?.let { it.enabled = layoutGoal != MAP }
    }

    private fun files(index: Int, layout: Int, late: Boolean? = null) =
        wishes(index, layout).filter { late == null || it.late == late }.map { it.file }

    /** The stage that the visitor most likely enters next, and the one behind if there is room. */
    private fun beside(): List<Int> =
        if (goal == -1 || layoutGoal == MAP) emptyList()
        else listOf(way, -way).take(spare()).map { (goal + it).mod(stages.length()) }

    /** Whether a stage can be shown without loading anything. */
    fun holds(index: Int, layout: Int) = files(index, layout, false).all { it in models }

    /** Begins to load a stage and keeps it out of sight until [show] asks for it. */
    fun prepare(index: Int, layout: Int) {
        if (goal == -1) order = files(index, layout, false) + files(index, layout, true)
        val files = files(index, layout)
        wanted = wanted + files
        needed = needed + files
        for (file in files) if (file !in models) fetch(file)
    }

    /** Fetches the stages next door, so that a change of stage need not wait for its files. */
    fun prepare() {
        if (goal == -1 || shown != asked) return
        val next = beside()
        // Whoever goes on quickly waits only for the first files of the next stage, so they lead.
        order = next.take(1).flatMap { files(it, layoutGoal, false) } + files(goal, layoutGoal, true) +
            next.flatMap { files(it, layoutGoal, false) } + next.flatMap { files(it, layoutGoal, true) }
        next.forEach { prepare(it, layoutGoal) }
    }

    /** Gives back all that is neither in view nor on its way there. */
    fun slim() {
        needed = shown + asked
        wanted = wanted.intersect(needed)
        turn.value++
        clear()
    }

    /** Destroys every model that is neither in view nor needed. */
    private fun clear() {
        // Moving shadows borrow the outlines of the leaves from their bay, so they go before it.
        for (name in models.keys.filter { it !in needed && it !in shown }.sortedBy { !it.endsWith(LAPSE) }) {
            models.remove(name)?.let { drop(name, it) }
        }
    }

    private fun drop(file: String, model: Entity) = sweeps.remove(file)?.destroy() ?: model.destroy()

    /** Begins or ends the time in which the sun moves. */
    fun move(on: Boolean) {
        if (moves == on) return
        moves = on
        if (goal == -1 || layoutGoal == MAP) return
        val file = stages.getJSONObject(goal).getString("id") + LAPSE
        val settled = shown == asked
        if (on) {
            asked = asked + file
            wanted = wanted + file
            needed = needed + file
            order = listOf(file) + order
            broken -= file
            if (file !in models) fetch(file)
        } else {
            sweep = null
            fun Set<String>.rest() = filterTo(HashSet()) { !it.endsWith(LAPSE) }
            asked = asked.rest()
            wanted = wanted.rest()
            needed = needed.rest()
            shown = shown.rest()
        }
        if (settled) shown = asked
        clear()
        turn.value++
    }

    /** Takes the moving shadows of the stage in view into use, once they are there. */
    private fun follow() {
        sweep = sweeps[stage.getString("id") + LAPSE]?.takeIf { layout != MAP && veils.isNotEmpty() }?.also {
            if (!it.ready) it.bind(veils)
            dawn = 0f
            it.root.place(0f, 0f, -stage.float("viewZ"))
        }
    }

    /** Waits for the moving shadows of the stage in view, so that no live ones have to step in. */
    suspend fun await() = withTimeoutOrNull(3000) { turn.first { layout == MAP || sweep != null } }

    /** Whether the resting shadows are still on their way. */
    val settling get() = sweep != null && moment?.still == true && calm < 1

    /** Loads first and swaps afterwards, so the previous stage stays until the next is ready. */
    suspend fun show(index: Int, layout: Int, arrive: () -> Unit): List<String> {
        val wishes = wishes(index, layout)
        val failed = ArrayList<String>()
        val names = wishes.mapTo(LinkedHashSet()) { it.file }
        if (goal != -1 && index != goal) way = if ((index - goal).mod(stages.length()) == stages.length() - 1) -1 else 1
        goal = index
        layoutGoal = layout
        asked = names
        wanted = names
        // The way back is short as long as the stage behind stays.
        needed = names + beside().flatMap { files(it, layout) }
        turn.value++
        // Quick taps must not pile up the stages that they pass.
        clear()
        joining = emptyMap()
        order = wishes.sortedBy { it.late }.map { it.file }
        broken -= names
        val late = wishes.filter { it.late }.associateBy { it.file }
        for ((file, load) in names.filter { it !in models && it !in late }.map { it to fetch(it) }) try {
            load.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed += file
            android.util.Log.e(TAG, "Load failed $file", e)
        }
        currentCoroutineContext().ensureActive()
        arrive()
        joining = late
        wishes.forEach(::join)
        for (file in late.keys) if (file !in models) fetch(file)
        for (name in models.keys.filter { it !in names }) models[name]?.enabled = false
        shown = asked
        clear()
        stage = stages.getJSONObject(index)
        this.layout = layout
        glow = names.mapNotNull { models[it]?.findEntity("Glow") }.map { it to skin(it) }
        val bay = models[stage.getString("id")]
        veil = bay?.findEntity("Shade")
        veils = veil?.let(::skins).orEmpty()
        solid = bay?.let(::solids).orEmpty()
        live = null
        follow()
        dawn = 1f
        backdrop = models["${stage.getString("id")}-sky"]?.let(::painted).orEmpty() + models["sun"]?.let(::painted).orEmpty()
        written.clear()
        tints = stage.getJSONObject("tints").let { all ->
            all.keys().asSequence().mapNotNull { name ->
                val tone = all.getJSONObject(name)
                fun shade(time: String) = tone.getJSONArray(time).let { c -> FloatArray(3) { c.float(it) } }
                backdrop[name]?.let { Triple(it.second, shade("night"), shade("dusk")) }
            }.toList()
        }
        waves = stage.getJSONArray("flow").let { all -> List(all.length()) { Waves(all.getJSONObject(it)) } }
            .mapNotNull { wave -> backdrop[wave.name]?.let { wave to it.first } }
        // All of these are transparent and lie one behind the other. Still water shows the
        // sky again, so it comes after everything that is far away, and its waves on top.
        bay?.findEntity("Basin")?.components?.set(DrawOrderGroupComponent(heaven, LAYERS.indexOf("Basin")))
        LAYERS.forEachIndexed { order, name ->
            backdrop[name]?.let { (entity, paint) ->
                paint.setDepthWrite(false)
                entity.components.set(DrawOrderGroupComponent(heaven, order))
            }
        }
        android.util.Log.i(TAG, "Showing ${stages.getJSONObject(index).getString("id")} layout $layout models ${models.size}")
        return failed
    }

    /** Moves the waves of the stage in view. */
    fun flow(seconds: Double) {
        for ((wave, entity) in waves) {
            val (x, _, z) = wave.at(seconds)
            entity.place(x.toFloat(), 0f, z.toFloat())
        }
    }

    /** Puts the origin of the stage at x, y and z and gives it a size. */
    fun stand(x: Double, y: Double, z: Double, scale: Float) {
        root.place(x.toFloat(), y.toFloat(), z.toFloat(), scale)
        if (scale == this.scale) return
        this.scale = scale
        key.components[DirectionalLightComponent::class.java]?.shadowProjectionType = shadows
        moment?.let { shine(it, 0f) }
    }

    /** Everything in a bay but its painted skins. */
    private fun solids(entity: Entity): List<Entity> = buildList {
        if (entity.getName() == "Glow" || entity.getName() == "Shade") return@buildList
        if (entity.components[ModelComponent::class.java] != null) add(entity)
        entity.getChildren().forEach { addAll(solids(it)) }
    }

    /** Nothing in a new bay throws a shadow before [shine] says so. */
    private fun shade(entity: Entity, above: Boolean = false) {
        val skin = above || entity.getName() == "Glow" || entity.getName() == "Shade"
        entity.components[ModelComponent::class.java]?.materials?.let { paints ->
            entity.components.set(DynamicShadowComponent(false, false, false))
            // Soft shadows must not hide the twilight that is drawn after them.
            if (skin || entity.getName().startsWith("Contact")) paints.forEach { (it as? UnlitMaterial)?.setDepthWrite(false) }
        }
        entity.getChildren().forEach { shade(it, skin) }
    }

    private fun painted(root: Entity): Map<String, Pair<Entity, UnlitMaterial>> {
        val found = HashMap<String, Pair<Entity, UnlitMaterial>>()
        fun visit(e: Entity) {
            e.components[ModelComponent::class.java]?.materials?.forEach { m ->
                if (m is UnlitMaterial) found[e.getName()] = e to m
            }
            e.getChildren().forEach(::visit)
        }
        visit(root)
        return found
    }

    private fun skins(entity: Entity): List<UnlitMaterial> = buildList {
        entity.components[ModelComponent::class.java]?.materials?.forEach { if (it is UnlitMaterial) add(it) }
        entity.getChildren().forEach { addAll(skins(it)) }
    }

    /** The painted light lies on the surface below it and only ever adds to the picture. */
    private fun skin(entity: Entity) = skins(entity).onEach {
        it.setBlendingMode(BlendingMode.ADD)
        it.setDepthWrite(false)
    }

    /** Everything that changes with the hour. Cheap enough to run on every frame. */
    private fun see(entity: Entity, on: Boolean) {
        if (entity.enabled != on) entity.enabled = on
    }

    /** Calls [act] only for a value that differs from the one before. See [written]. */
    private inline fun write(to: Any, value: Any, act: () -> Unit) {
        if (written.put(to, value) != value) act()
    }

    /** [settle] is how far moving shadows turn into resting ones with this call, or back. */
    fun shine(now: Daylight.Moment, settle: Float = 1f) {
        moment = now
        val (x, y, z) = now.key
        val transform = TransformComponent()
        transform.setQuaternion(aim(x, y, z))
        // The shadow box is centred on the bay in view.
        val centre = if (layout == MAP) 0f else -stage.float("viewZ")
        transform.position = Vector3(x * 32f, y * 32f, z * 32f + centre)
        key.components.set(transform)
        // Moonlight is painted as well.
        key.enabled = now.elevation > -3f && now.keyLight > .001f
        // Shadows are only live where no others exist. Those that are still on their way fade in.
        val moving = key.enabled && (veil == null || !now.still && sweep == null && stage.getString("id") + LAPSE in broken)
        dawn = (dawn + settle).coerceAtMost(1f)
        if (live != moving) {
            live = moving
            solid.forEach { it.components.set(DynamicShadowComponent(moving, moving, false)) }
        }
        key.components[DirectionalLightComponent::class.java]?.apply {
            color = now.keyColor
            intensity = now.keyLight * stage.float("sun") * SUN
            if (castsShadowEnabled != moving) castsShadowEnabled = moving
        } ?: key.components.set(DirectionalLightComponent(now.keyColor, now.keyLight * stage.float("sun") * SUN, true).apply {
            shadowProjectionType = shadows
        })
        calm = if (sweep == null) if (now.still) 1f else 0f else (calm + if (now.still) settle else -settle).coerceIn(0f, 1f)
        veil?.let {
            see(it, calm > 0)
            write(it, calm) { veils.forEach { paint -> paint.setOpacity(Sweep.share(calm)) } }
        }
        sweep?.at(now.hour, (1 - calm) * dawn, loader)
        studio?.let { write(it, now.ambient) { it.intensityExponent = log2(now.ambient * stage.float("sky") * SKY) } }
        for ((entity, paints) in glow) {
            see(entity, now.lamps > .001f)
            write(entity, now.lamps) { now.glow.let { light -> paints.forEach { it.setBaseColor(light) } } }
        }
        reading.enabled = layout == MAP && now.lamps > .001f
        if (reading.enabled) {
            reading.place(0f, 2.3f, -.9f)
            reading.components.set(PointLightComponent(Color4(1f, .86f, .66f, 1f), .8f * LAMP * now.lamps, 6f))
        }
        fun see(name: String, on: Boolean) = backdrop[name]?.first?.let { see(it, on) }
        for (name in listOf("Night sky", "Moon", "Faint stars", "Stars", "Bright stars")) see(name, !now.day)
        see("Day sky", now.day)
        see("Twilight", now.dusk > .002f)
        see("Lit windows 1", now.lamps > .35f)
        see("Lit windows 2", now.lamps > .75f)
        backdrop["Twilight"]?.let { (dome, paint) ->
            write(paint, now.dusk) { paint.setOpacity(now.dusk) }
            write(dome, now.morning) {
                val turn = TransformComponent()
                turn.setQuaternion(EulerAngles(0f, if (now.morning) 180f else 0f, 0f).toQuat())
                dome.components.set(turn)
            }
        }
        for ((paint, night, dusk) in tints) write(paint, now.day to now.dusk) {
            val c = (if (now.day) floatArrayOf(1f, 1f, 1f) else night).mix(dusk, now.dusk)
            paint.setBaseColor(color(c[0], c[1], c[2]))
        }
        backdrop["Sun"]?.let { (disc, paint) ->
            val (dx, dy, dz) = now.disc
            val pose = TransformComponent()
            pose.position = Vector3(dx * DISC, dy * DISC, dz * DISC)
            pose.setQuaternion(aim(-dx, -dy, -dz))
            disc.components.set(pose)
            see(disc, now.elevation > -9f)
            paint.setBaseColor(now.discColor)
        }
    }

    fun release() {
        wanted = emptySet()
        needed = emptySet()
        turn.value++
        sweep = null
        shown = emptySet()
        clear()
        root.destroy()
    }

    companion object {
        // Browser units to the units of this renderer, matched by eye on the emulator.
        const val SUN = 620f
        const val SKY = 170f
        const val LAMP = 42000f
        const val DISC = 76f
        const val CORE = "-core"
        const val LAPSE = "-lapse"
        // Files that load side by side. Four were no faster, and threw away more after quick taps.
        const val LOADS = 2
        // From far to near, the order of src/platform/bays.js.
        val LAYERS = listOf(
            "Twilight", "Sun", "Near ground", "Ripples 1", "Ripples 2", "Ground detail",
            "Skyline 1", "Skyline 2", "Skyline 3", "Skyline 4", "Lit windows 1", "Lit windows 2",
            "Grove", "Basin", "Pool 1", "Pool 2",
        )
    }
}

@Composable
private fun Control(
    text: String, width: Int? = null, chosen: Boolean = false, room: Modifier = Modifier, said: String? = null,
    lit: Boolean = true, action: () -> Unit
) {
    val size = if (width == null) room else room.width(width.dp)
    val shape = RoundedCornerShape(30.dp)
    // What is [said] to those who listen instead of looking differs if the text itself changes all the time.
    Pressable(action, if (chosen) size.background(Color(0xffffc281), shape) else size, shape, said ?: text, lit) {
        BasicText(
            text, modifier = Modifier.padding(26.dp),
            style = TextStyle(color = Color(if (chosen) 0xff172831 else 0xffffda99), fontSize = 30.sp, textAlign = TextAlign.Center),
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/** Leads to the stage next door and shows its landmark. */
@Composable
private fun Door(id: String, name: String, way: Int, action: () -> Unit) {
    val context = LocalContext.current
    val picture = remember(id) {
        runCatching { context.assets.open("gallery/signs/$id.png").use(BitmapFactory::decodeStream).asImageBitmap() }.getOrNull()
    }
    @Composable
    fun Arrow() = Canvas(Modifier.size(16.dp, 34.dp)) {
        val (near, tip) = if (way < 0) size.width to 0f else 0f to size.width
        val line = Path().apply {
            moveTo(near, 0f)
            lineTo(tip, size.height / 2)
            lineTo(near, size.height)
        }
        drawPath(line, Color(0xffffda99), style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    Pressable(action, shape = RoundedCornerShape(36.dp), said = (if (way < 0) "Previous" else "Next") + "  ·  " + name) {
        Row(Modifier.padding(horizontal = 26.dp, vertical = 12.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            if (way < 0) Arrow()
            picture?.let { Image(it, null, Modifier.size(84.dp)) }
            if (way > 0) Arrow()
        }
    }
}

/** Tells whether something is pressed. A press on which a hand was a fist, however shortly, is no click. */
private suspend fun PointerInputScope.touches(fisted: BooleanArray, tell: (Boolean) -> Unit) = awaitPointerEventScope {
    var spoiled = false
    while (true) {
        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
        val pressed = changes.any { it.pressed }
        tell(pressed)
        spoiled = spoiled || fisted[0]
        if (spoiled) changes.forEach { it.consume() }
        if (!pressed) spoiled = false
    }
}

@Composable
private fun Exit(asked: Boolean, act: () -> Unit) = Control(if (asked) "Tap again to exit" else "Exit", 320, asked, action = act)

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) = BasicText(
    text, modifier = modifier, maxLines = 1, overflow = TextOverflow.Ellipsis,
    style = TextStyle(color = Color(0xfffff5da), fontSize = 26.sp, textAlign = TextAlign.Center),
)

/** A bar from tiny to giant. Any place on it can be touched or dragged to. */
@Composable
private fun SizeBar(at: Float, pick: (Float) -> Unit) {
    val choose by rememberUpdatedState(pick)
    val inset = 30.dp
    Box(Modifier.width(BAR.dp).height(76.dp)) {
        Box(
            Modifier.matchParentSize().pointerInput(Unit) {
                val (edge, room) = inset.toPx() to size.width - 2 * inset.toPx()
                awaitEachGesture {
                    var x = awaitFirstDown().position.x
                    do {
                        choose(((x - edge) / room).coerceIn(0f, 1f))
                        val event = awaitPointerEvent()
                        event.changes.firstOrNull()?.let { x = it.position.x; it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }.padding(horizontal = inset),
            contentAlignment = Alignment.CenterStart
        ) {
            val line = RoundedCornerShape(6.dp)
            Box(Modifier.fillMaxWidth().height(12.dp).background(Color(0xff3a4767), line))
            Box(Modifier.fillMaxWidth(at.coerceIn(0f, 1f)).height(12.dp).background(Color(0xffffc281), line))
            Box(Modifier.fillMaxWidth(at.coerceIn(0f, 1f)), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.offset(x = 17.dp).size(34.dp).background(Color(0xfffff5da), RoundedCornerShape(17.dp)))
            }
        }
        Light(RoundedCornerShape(38.dp))
    }
}

// Stage names differ in length. Fixed widths keep the arrows under a finger that taps quickly.
private const val LABEL = 760
private const val VIEW = 160
private const val BAR = 700
private const val PANEL = 1210
// The panel hangs this far ahead of the eyes and below them.
private const val AWAY = 1.75
// Taps less than QUICK apart belong together. PAUSE is the shortest wait for another one. Milliseconds.
private const val QUICK = 700L
private const val PAUSE = 160L
private const val BELOW = .62
// The small sign hangs lower and leaves the view of the stage free.
private const val LOW = .95
// The introduction hangs straight ahead and a little above the eyes, over the hands that show something.
private const val LEVEL = -.12
// Below the photo, for the step that is about it.
private const val UNDER = .95
// How the hands move the visitor.
private const val SWING = "swing"
private const val THROW = "throw"
// How long the hands of glass stay away after the visitor closed a hand. Seconds.
private const val TRY = 1.5
// How long the question before the exit stays. Milliseconds.
private const val SURE = 4000L
// A stage ends this far from its middle, and the way next door leads past here.
private const val EDGE = 9.0
private const val AISLE = 4.5
private const val HALF = .7

@Composable
fun HomeStage() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("gallery", 0) }
    val stages = remember {
        context.assets.open("gallery/route.json").bufferedReader().use { JSONArray(it.readText()) }
    }
    val count = stages.length()
    var index by remember { mutableIntStateOf(prefs.getInt("stage", 0).coerceIn(0, count - 1)) }
    var layout by remember { mutableIntStateOf(prefs.getInt("layout", 0).coerceIn(0, 2)) }
    var details by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf<Entity?>(null) }
    var ready by remember { mutableStateOf(false) }
    // Every start shows the panel, so nobody has to look for it.
    var open by remember { mutableStateOf(true) }
    var mode by remember { mutableStateOf(prefs.getString("mode", SWING)!!) }
    // The way out asks once more.
    var leaving by remember { mutableStateOf(false) }
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    // The last fist was too short to throw anything.
    var hurried by remember { mutableStateOf(false) }
    val rules = remember {
        context.assets.open("gallery/movement.json").bufferedReader().use { Rules(JSONObject(it.readText())) }
    }
    val visitor = remember { Visitor(rules) }
    var sizes by remember { mutableStateOf<Sizes?>(null) }
    var size by remember { mutableDoubleStateOf(1.0) }
    val head = remember { Head() }
    val space = remember { Entity() }
    val thrower = remember { lazy { Thrower(space, rules) } }
    // Throwing also asks once whether the eyes may aim. Whoever refuses aims with the head.
    fun allow(mode: String) {
        val eyes = mode == THROW && !HandPermission.look(context) && !prefs.getBoolean("eyes", false)
        if (eyes) prefs.edit().putBoolean("eyes", true).apply()
        if (eyes || mode.isNotEmpty() && HandPermission.granted != true) HandPermission.ask(context, eyes)
    }
    fun choose(next: String) {
        mode = next
        hurried = false
        prefs.edit().putString("mode", next).apply()
        android.util.Log.i(TAG, "Hands ${next.ifEmpty { "rest" }}")
        allow(next)
    }
    // The introduction. Whoever has seen it, or closed it, can walk on by swinging the arms.
    val lesson = remember {
        val source = context.assets.open("gallery/lessons.json").bufferedReader().use { JSONObject(it.readText()) }
        Lesson(source) { step ->
            android.util.Log.i(TAG, "Lesson ${step?.id ?: "over"}")
            choose(step?.mode ?: SWING)
            open = true
            if (step == null) prefs.edit().putBoolean("taught", true).apply()
        }
    }
    val guide = remember { lazy { Guide(space, rules, lesson.near) } }
    // Where the visitor walked over from the stage next door: x and z there.
    val crossing = remember { arrayOfNulls<Place>(1) }
    // When the first stage was asked for.
    val began = remember { longArrayOf(-1) }
    // When a stage was asked for, to tell how long it took.
    val asked = remember { longArrayOf(0) }
    // The origin of the stage in the room of the visitor, and its distance to the best view.
    val origin = remember { doubleArrayOf(0.0, 0.0, 0.0, 0.0) }
    // Fingers on the panel and on the photo.
    val touching = remember { booleanArrayOf(false, false) }
    // Whether two fists hold the scene.
    val gripping = remember { booleanArrayOf(false) }
    // Whether any hand is a fist. The headset may take it for a pinch, so no panel must listen.
    val fisted = remember { booleanArrayOf(false) }
    val photograph = remember { Photograph(context, space) }
    var card by remember { mutableStateOf<Entity?>(null) }
    var picture by remember { mutableStateOf<ImageBitmap?>(null) }
    var unfold by remember { mutableStateOf(false) }
    var spread by remember { mutableStateOf(false) }
    var lost by remember { mutableStateOf(false) }
    // A new place or size asks for a new place behind the visitor.
    val rehang = remember { booleanArrayOf(true) }
    val seen = remember { booleanArrayOf(false) }
    // How far a debug build has turned the world.
    val turned = remember { doubleArrayOf(0.0) }
    val room = remember { Entity() }
    var entered by remember { mutableIntStateOf(-1) }
    val sound = remember {
        val numbers = context.assets.open("gallery/sound.json").bufferedReader().use { Loudness(JSONObject(it.readText())) }
        Soundscape(context, numbers, prefs.getBoolean("sound", true))
    }
    var audible by remember { mutableStateOf(sound.on) }
    val exhibition = remember { Exhibition(stages, context.assets) { spare(context) } }
    // The feet stay where they are, whatever happens to the scale.
    fun settle() {
        val at = visitor.at
        origin[0] = head.at.x - at.x / visitor.size
        origin[1] = -at.y / visitor.size
        origin[2] = head.at.z - (at.z - origin[3]) / visitor.size
        exhibition.stand(origin[0], origin[1], origin[2], (1 / visitor.size).toFloat())
    }
    val studio = remember { mutableStateOf<TextureResource?>(null) }
    val daylight = remember {
        context.assets.open("gallery/daylight.json").bufferedReader().use { Daylight(JSONObject(it.readText())) }
    }
    val times = listOf("Night", "Day", "Time-lapse")
    // Night is the default. The time-lapse runs a whole day in under a minute.
    var time by remember { mutableIntStateOf(prefs.getInt("time", 0).coerceIn(0, 2)) }
    // The first stage takes longer than anything else at the start, so it begins before the view is there.
    remember {
        exhibition.move(time == 2)
        exhibition.prepare(index, layout)
    }
    var clock by remember { mutableStateOf("") }
    val hour = remember { floatArrayOf(if (time == 1) daylight.noon else daylight.night) }
    val layouts = listOf("Linear", "Single", "Map")
    val stage = stages.getJSONObject(index)

    fun leave(next: Int) {
        index = next
        asked[0] = SystemClock.uptimeMillis()
        prefs.edit().putInt("stage", index).apply()
        failure = ""
        details = false
    }
    fun move(delta: Int) {
        crossing[0] = null
        leave((index + delta + count) % count)
    }

    val life = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(life) {
        val watch = LifecycleEventObserver { _, event ->
            android.util.Log.i(TAG, "Stage $event")
            if (event == Lifecycle.Event.ON_STOP) sound.hide(true)
            if (event == Lifecycle.Event.ON_START) {
                sound.hide(false)
                exhibition.prepare()
            }
        }
        life.addObserver(watch)
        onDispose { life.removeObserver(watch) }
    }
    DisposableEffect(Unit) {
        // Stages that wait out of sight are the first to go when memory runs short, or when the
        // application itself is out of sight. They are fetched again when it comes back.
        val short = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) onLowMemory()
            }
            override fun onLowMemory() {
                android.util.Log.i(TAG, "Only the stage in view stays")
                exhibition.slim()
            }
            override fun onConfigurationChanged(now: Configuration) {}
        }
        context.registerComponentCallbacks(short)
        onDispose {
            context.unregisterComponentCallbacks(short)
            photograph.close()
            exhibition.release()
            sound.release()
            head.stop()
            space.destroy()
            room.destroy()
            studio.value?.close()
        }
    }
    LaunchedEffect(Unit) {
        try {
            guide.value.load()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "No hands for the introduction", e)
        }
        if (HandPermission.has(context)) HandPermission.granted = true
        if (prefs.getBoolean("taught", false)) allow(mode)
    }
    val tapped = remember { longArrayOf(0) }
    // The panel never leaves the scene. Quick taps only move the goal.
    LaunchedEffect(ready, index, layout, retry) {
        if (!ready) return@LaunchedEffect
        if (layout == MAP) {
            lesson.close()
            panel?.place(0f, 1.56f, -2.2f, 1.3f)
        }
        // Someone who taps through the stages means the last one, unless they are all at hand. So a
        // stage waits a little longer than the last two taps lay apart before it begins to load.
        val now = SystemClock.uptimeMillis()
        val pace = now - tapped[0]
        if (tapped[0] == 0L) began[0] = now
        tapped[0] = now
        val held = exhibition.holds(index, layout)
        if (entered != -1 && !held) {
            // A touch has an answer, even if the stage is still on its way.
            if (layout != MAP) thrower.value.blink.dim = .6
            delay(if (pace < QUICK) max(PAUSE, pace * 6 / 5) else PAUSE)
        }
        val floor = if (layout == MAP) null else withContext(Dispatchers.IO) {
            Ground(context.assets.open("gallery/${stage.getString("id")}-ground.bin").use { it.readBytes() }, rules)
        }
        val failed = exhibition.show(index, layout) {
            thrower.value.blink.dim = 0.0
            if (asked[0] != 0L) android.util.Log.i(TAG, "Changed in ${SystemClock.uptimeMillis() - asked[0]} ms${if (held) ", held" else ""}")
            asked[0] = 0
            val over = crossing[0]
            crossing[0] = null
            // The table has one size. Every stage is entered at its best view.
            val place = if (layout == MAP) MAP_ROOM else index
            rehang[0] = true
            if (place == MAP_ROOM) {
                sizes = null
                exhibition.stand(0.0, 0.0, 0.0, 1f)
                sound.leap()
            } else if (place != entered) {
                val next = Sizes(rules, stage.getDouble("height"), stage.getDouble("lifeSize"))
                origin[3] = stage.getDouble("viewZ")
                visitor.enter(floor!!, next, over?.x ?: 0.0, over?.z ?: origin[3])
                sizes = next
                size = visitor.wanted
                settle()
                if (entered == -1) sound.leap() else if (over == null) sound.travel(visitor.floor(), visitor.size)
            }
            sound.enter(stage.getString("id"), if (layout == MAP) .5 else 1.0)
            entered = place
        }
        exhibition.shine(daylight.at(hour[0]))
        failure = if (failed.isEmpty()) "" else "Load failed ${failed.first()} · Tap to retry"
        // The first visit begins with the introduction.
        if (now == began[0] && layout != MAP && !prefs.getBoolean("taught", false)) lesson.start()
        delay(100)
        exhibition.prepare()
    }
    LaunchedEffect(ready, time) {
        if (!ready) return@LaunchedEffect
        clock = ""
        val goal = if (time == 1) daylight.noon else daylight.night
        if (time == 2 || hour[0] != goal) {
            exhibition.move(true)
            exhibition.await()
        }
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val passed = ((now - last) / 1e9f).coerceAtMost(.1f)
            val step = passed * 24f / daylight.cycle
            // Resting shadows take the place of moving ones within half a second.
            val settle = passed * 2
            last = now
            if (time == 2) {
                hour[0] = (hour[0] + step).mod(24f)
                "%02d:%02d".format(hour[0].toInt(), (hour[0] * 6).toInt() % 6 * 10).let { if (it != clock) clock = it }
            } else {
                // Changing between night and day passes quickly through the hours between.
                val left = (goal - hour[0]).mod(24f)
                if (left < step * 6 || left > 23.99f) {
                    hour[0] = goal
                    exhibition.shine(daylight.at(goal), settle)
                    if (exhibition.settling) continue
                    exhibition.move(false)
                    break
                }
                hour[0] = (hour[0] + step * 6).mod(24f)
            }
            exhibition.shine(daylight.at(hour[0]), settle)
        }
    }
    // The photo belongs to the stage in view. Leaving the stage gives its memory back.
    LaunchedEffect(ready, entered, unfold) {
        if (!ready || entered == -1) return@LaunchedEffect
        val id = stages.getJSONObject(index).getString("id")
        suspend fun glide(to: Double) {
            // A second touch turns round halfway.
            val from = photograph.progress
            val start = withFrameNanos { it }
            do {
                val t = ((withFrameNanos { it } - start) / 1.1e9).coerceIn(0.0, 1.0)
                photograph.spread(from + (to - from) * t * t * (3 - 2 * t))
            } while (t < 1)
        }
        if (unfold) try {
            photograph.open(id)
            spread = true
            lesson.hear("unfolded")
            glide(1.0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lost = true
            unfold = false
            android.util.Log.e(TAG, "No photo $id", e)
        } else if (photograph.unfolded) {
            glide(0.0)
            photograph.close()
            spread = false
        }
    }
    LaunchedEffect(ready, index) {
        if (!ready) return@LaunchedEffect
        photograph.close()
        unfold = false
        spread = false
        lost = false
        picture = null
        val id = stages.getJSONObject(index).getString("id")
        picture = try {
            photograph.picture(id)
        } catch (e: java.io.IOException) {
            android.util.Log.e(TAG, "No picture $id", e)
            null
        }
    }
    LaunchedEffect(ready, card, spread, layout) {
        val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val turn = File(context.filesDir, "turn.txt")
        while (ready) {
            val hall = sizes != null
            // An emulator cannot look round, so debug builds can turn the world instead.
            if (debug && turn.exists()) {
                turned[0] = turn.readText().trim().toDoubleOrNull() ?: 0.0
                room.components.set(TransformComponent().also { it.setQuaternion(EulerAngles(0f, turned[0].toFloat(), 0f).toQuat()) })
                turn.delete()
            }
            val away = photograph.card.let { hypot(it.x - head.at.x, it.z - head.at.z) }
            if (hall && (!seen[0] && head.fixed || away !in .5..3.8)) {
                seen[0] = seen[0] || head.fixed
                rehang[0] = true
            }
            if (rehang[0] && !photograph.unfolded && !gripping[0] && visitor.size == visitor.wanted) {
                rehang[0] = false
                if (hall) photograph.hang(head.at) { p ->
                    visitor.free(Place((p.x - origin[0]) * visitor.size, (p.y - origin[1]) * visitor.size, (p.z - origin[2]) * visitor.size + origin[3]))
                } else photograph.hang(Place(0.0, 1.6, 0.0)) { true }
                photograph.card.let { android.util.Log.i(TAG, "Photo hangs %.2f %.2f %.2f".format(java.util.Locale.ROOT, it.x, it.y, it.z)) }
            }
            card?.let { board ->
                val at = if (spread) photograph.button() else photograph.card
                val eye = if (hall) head.at else Place(0.0, 1.6, 0.0)
                val (x, y, z) = Triple(eye.x - at.x, if (spread) eye.y - at.y else 0.0, eye.z - at.z)
                val far = sqrt(x * x + y * y + z * z).coerceAtLeast(.1)
                val pose = TransformComponent()
                pose.position = Vector3(at.x.toFloat(), at.y.toFloat(), at.z.toFloat())
                pose.setQuaternion(aim((x / far).toFloat(), (y / far).toFloat(), (z / far).toFloat()))
                val size = (if (spread) .75 else photograph.size * Photograph.ENLARGED).toFloat()
                pose.scaleVector = Vector3(size, size, size)
                board.components.set(pose)
                board.enabled = true
            }
            delay(250)
        }
    }
    // Water and sound go on in every layout.
    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1e9).coerceAtMost(.1)
            last = now
            val idle = sizes == null
            if (!idle) exhibition.flow(now / 1e9)
            sound.frame(
                dt, visitor.at.x, visitor.at.z, visitor.size, visitor.wanted,
                daylight.at(hour[0]).lamps.toDouble(), idle, visitor::floor,
            )
        }
    }
    LaunchedEffect(ready, layout) {
        if (!ready || layout == MAP) return@LaunchedEffect
        val trail = Follower(rules.panel, AWAY)
        // Whether the visitor looks at the photo.
        var admiring = false
        // Size of the panel at its goal. A closer panel is smaller and looks the same.
        var near = 1.0
        // What the panel shows: everything, the small sign or a step of the introduction.
        var page = 0
        val arms = Swinging(rules.swing)
        // Real steps already move the visitor.
        val steps = Walking(rules.swing.head, rules.pick.span)
        // Metres since the arms began to swing, and since the photo was opened.
        var walked = 0.0
        // When a hand was a fist last.
        var practised = -TRY
        var strayed = 0.0
        var hands: Hands? = null
        // When the panel last heard of a size from the fists.
        var told = 0L
        // The size when they took hold.
        var gripped = 1.0
        // Debug builds can replay a movement, because an emulator has no hands.
        val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val rehearsal = File(context.filesDir, "gesture.txt")
        val path = File(context.filesDir, "walk.txt")
        val glance = File(context.filesDir, "look.txt")
        var walk: RehearsedWalk? = null
        // The eyes are only read while throwing is on.
        var gaze: Gaze? = null
        fun release() {
            hands?.stop()
            hands = null
            gaze?.close()
            gaze = null
        }
        head.start()
        try {
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val dt = ((now - last) / 1e9).coerceAtMost(.1)
                val seconds = now / 1e9
                last = now
                if (sizes == null) continue
                head.read()
                if (turned[0] != 0.0) head.turn(turned[0])
                if (debug && walk == null && path.exists()) walk = RehearsedWalk(path).also { path.delete() }
                walk?.let { w -> w.read(seconds)?.let(head::lead) ?: run { walk = null } }
                photograph.watch(head)
                lesson.tick(dt)
                thrower.value.blink.frame(dt, head.at)
                visitor.follow((head.at.x - origin[0]) * visitor.size, (head.at.z - origin[2]) * visitor.size + origin[3])
                val grew = visitor.tick(dt)
                val sole = -visitor.at.y / visitor.size
                // Stairs lift the visitor smoothly.
                if (grew) {
                    settle()
                    rehang[0] = true
                }
                else if (abs(sole - origin[1]) > .002) {
                    origin[1] += (sole - origin[1]) * (1 - exp(-dt * 9))
                    exhibition.stand(origin[0], origin[1], origin[2], (1 / visitor.size).toFloat())
                }
                if (mode.isEmpty()) {
                    if (hands != null) release()
                } else if (debug && rehearsal.exists()) {
                    thrower.value.drop()
                    release()
                    hands = RehearsedHands(rehearsal, rules).also { rehearsal.delete() }
                } else if (hands == null) {
                    if (HandPermission.granted == true) hands = try {
                        TrackedHands(rules)
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "Hand input unavailable", e)
                        HandPermission.granted = false
                        null
                    }
                }
                val flat = hypot(head.forward.x, head.forward.z).coerceAtLeast(.01)
                val (ahead, aside) = head.forward.x / flat to head.forward.z / flat
                if (mode != THROW) {
                    gaze?.close()
                    gaze = null
                } else {
                    val eyes = gaze ?: Gaze(rules.look).also { gaze = it }
                    if (HandPermission.eyes) eyes.open()
                    if (debug && glance.exists()) {
                        eyes.rehearse(glance)
                        glance.delete()
                    }
                    eyes.read(head, seconds, dt)
                }
                fun inside(p: Place) = Place((p.x - origin[0]) * visitor.size, (p.y - origin[1]) * visitor.size, (p.z - origin[2]) * visitor.size + origin[3])
                fun looked() = gaze?.let { visitor.look(inside(it.from), it.ahead) }
                fun shown(p: Place) = Place(origin[0] + p.x / visitor.size, origin[1] + p.y / visitor.size, origin[2] + (p.z - origin[3]) / visitor.size)
                steps.add(head.at, seconds)
                var pace = 0.0
                val gone = hands
                if (mode == SWING && gone != null) {
                    val stop = steps.now || touching.any { it } || visitor.size != visitor.wanted || crossing[0] != null
                    pace = arms.frame(gone.palms(seconds), head.at, ahead, aside, seconds, dt, stop)
                } else arms.stop()
                if (pace > 0) {
                    val way = pace * legs(visitor.size) * dt
                    val x = visitor.at.x + ahead * way
                    val next = index + sign(x).toInt()
                    if (layout == LINEAR && abs(x) > EDGE - .1 && next in 0 until count && visitor.at.z > AISLE) {
                        // The stage next door begins where this one ends.
                        crossing[0] = Place(-sign(x) * (EDGE - .25), 0.0, visitor.at.z + aside * way)
                        android.util.Log.i(TAG, "Crossed to ${next + 1}")
                        leave(next)
                    } else {
                        val gone = visitor.walk(ahead * way, aside * way)
                        origin[0] -= gone.x / visitor.size
                        origin[2] -= gone.z / visitor.size
                        exhibition.stand(origin[0], origin[1], origin[2], (1 / visitor.size).toFloat())
                        val real = hypot(gone.x, gone.z) / visitor.size
                        if (walked == 0.0) android.util.Log.i(TAG, "Arms swing")
                        walked += real
                        strayed += real
                        lesson.hear("walked", real)
                    }
                } else if (walked > 0) {
                    val at = visitor.at
                    android.util.Log.i(TAG, "Arms rest after %.2f m at %.3f %.3f %.3f".format(java.util.Locale.ROOT, walked, at.x, at.y, at.z))
                    walked = 0.0
                    rehang[0] = true
                }
                // An open photo stays with the head. Whoever walks off wants to see the place again.
                if (!unfold) strayed = 0.0 else if (strayed > 1) unfold = false
                thrower.value.frame(
                    seconds, dt, if (mode == THROW) hands else null, head, visitor,
                    look = ::looked,
                    show = ::shown,
                    fly = {
                        hurried = false
                        sound.fly(visitor.size)
                    },
                    hurried = { hurried = true },
                    grow = { next ->
                        visitor.grow(next)
                        // Drawing the panel anew on every frame would cost too much.
                        if (now - told > 100_000_000L) {
                            told = now
                            size = visitor.wanted
                        }
                    },
                    tell = { android.util.Log.i(TAG, "Fist $it") },
                ) { to ->
                    visitor.place(to)
                    settle()
                    rehang[0] = true
                    unfold = false
                    lesson.hear("landed")
                    sound.land(visitor.floor(), visitor.size)
                    val at = visitor.at
                    android.util.Log.i(TAG, "Landed %.3f %.3f %.3f size %.4f".format(java.util.Locale.ROOT, at.x, at.y, at.z, visitor.size))
                }
                if (thrower.value.gripping && !gripping[0]) gripped = visitor.wanted
                if (gripping[0] && !thrower.value.gripping) {
                    size = visitor.wanted
                    lesson.hear("sized", abs(ln(visitor.wanted / gripped)))
                    android.util.Log.i(TAG, "Fists let go at size %.4f".format(java.util.Locale.ROOT, visitor.wanted))
                }
                gripping[0] = thrower.value.gripping
                if (thrower.value.closed) practised = seconds
                // Many people walk with fists. It only matters while something is pressed.
                fisted[0] = thrower.value.closed ||
                    mode == SWING && touching.any { it } && hands?.fists(seconds)?.any { it?.closed == true } == true
                val step = lesson.step
                val about = step?.id == "photo"
                panel?.let { board ->
                    // Giants stand close to a tower. Their panel hangs before it, as large as ever to the eye.
                    // Nor should a wall swallow it.
                    var (dx, dz) = ahead to aside
                    // Nobody wants it before the photo. It waits on the other side until the visitor turns away.
                    val (px, pz) = photograph.card.x - head.at.x to photograph.card.z - head.at.z
                    val apart = hypot(px, pz).coerceAtLeast(.01)
                    admiring = (dx * px + dz * pz) / apart > if (admiring) .5 else .7
                    if (admiring && step == null) {
                        dx = -px / apart
                        dz = -pz / apart
                    }
                    val below = if (step != null) if (admiring && about) UNDER else LEVEL else if (open) BELOW else LOW
                    fun clear(scale: Double) = listOf(.6, 1.0).all { t ->
                        listOf(-HALF, 0.0, HALF).all { side ->
                            listOf(-.2, .2).all { up ->
                                val x = head.at.x + (dx * AWAY - dz * side) * scale * t
                                val y = head.at.y + (up - below) * scale * t
                                val z = head.at.z + (dz * AWAY + dx * side) * scale * t
                                visitor.free(inside(Place(x, y, z)))
                            }
                        }
                    }
                    val best = generateSequence(visitor.size.pow(-.35).coerceIn(.5, 1.0)) { it - .06 }
                        .takeWhile { it > .4 }.firstOrNull(::clear) ?: .4
                    val nearer = abs(best - near) > .1
                    if (nearer || trail.moving) near = best
                    // It stays put while it is read and comes along when the visitor turns away.
                    val now = if (step != null) if (about && admiring) 3 else 2 else if (open) 1 else 0
                    val goal = Follower.Spot(head.at.x, head.at.y, head.at.z, atan2(-dx, -dz), near, below)
                    // The introduction stays straight ahead, so it follows every turn.
                    val slack = if (step != null) rules.panel.ahead else rules.panel.start
                    if (trail.frame(goal, dt, hold = touching[0], come = nearer || now != page, slack = slack)) {
                        val spot = trail.place
                        val (x, z) = sin(trail.yaw) to cos(trail.yaw)
                        val slope = hypot(AWAY, trail.drop)
                        val pose = TransformComponent()
                        pose.position = Vector3(spot.x.toFloat(), spot.y.toFloat(), spot.z.toFloat())
                        pose.setQuaternion(aim((x * AWAY / slope).toFloat(), (trail.drop / slope).toFloat(), (z * AWAY / slope).toFloat()))
                        val shown = trail.near.toFloat()
                        pose.scaleVector = Vector3(shown, shown, shown)
                        board.components.set(pose)
                    }
                    page = now
                    // It makes room while a throw is aimed.
                    if (board.enabled == thrower.value.busy) board.enabled = !thrower.value.busy
                }
                if (step != null) {
                    // Nobody needs to be shown what they are doing, nor anything else before the photo.
                    // The hands of glass also make room for a visitor who tries it, or theirs would mingle.
                    if (pace > 0 || thrower.value.busy || seconds - practised < TRY || lesson.done == 10 || admiring && !about || unfold) guide.value.hide()
                    else guide.value.frame(step, dt, head, atan2(-ahead, -aside), ::looked, ::shown)
                } else if (guide.isInitialized()) guide.value.hide()
            }
        } finally {
            thrower.value.drop()
            thrower.value.blink.clear()
            if (guide.isInitialized()) guide.value.hide()
            release()
            if (gripping[0]) size = visitor.wanted
            gripping[0] = false
            fisted[0] = false
            head.stop()
            panel?.enabled = true
        }
    }
    // Nobody walks round the table. There the head only matters while the photo is open.
    LaunchedEffect(ready, layout, spread) {
        if (!ready || layout != MAP || !spread) return@LaunchedEffect
        head.start()
        try {
            while (true) {
                withFrameNanos { }
                head.read()
                if (turned[0] != 0.0) head.turn(turned[0])
                photograph.watch(head)
            }
        } finally {
            head.stop()
        }
    }

    // Nobody should fall out of the scene by a careless touch, so it takes a second one.
    fun exit() {
        if (leaving) {
            android.util.Log.i(TAG, "Exit")
            scope.launch { navigator.closeStage() }
            return
        }
        leaving = true
        scope.launch {
            delay(SURE)
            leaving = false
        }
    }

    SpatialView(
        attachments = {
            AttachmentPanel(id = "photo") {
                Box(Modifier.pointerInput(Unit) { touches(fisted) { touching[1] = it } }) {
                    PhotoCard(
                        picture,
                        if (lost) "The photo did not load  ·  Tap to try again"
                        else if (unfold) (if (spread) "Fold the photo" else "Unfolding")
                        else if (spread) "Folding" else stage.getString("photo") + "  ·  Tap to unfold",
                        stage.getString("credit"),
                        spread,
                    ) {
                        lost = false
                        unfold = !unfold
                    }
                }
            }
            AttachmentPanel(id = "route") {
                val step = lesson.step
                val trouble = if (HandPermission.granted == false && mode.isNotEmpty()) "Hand tracking is not allowed. Turn it on in the settings of the headset." else null
                Column(
                    // One width for every content, or buttons would move away from a quick finger.
                    (if (open && step == null) Modifier.width(PANEL.dp) else Modifier)
                        .background(Color(0xee0f1930), RoundedCornerShape(36.dp)).pointerInput(Unit) { touches(fisted) { touching[0] = it } },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (step != null) LessonPage(lesson, step, trouble)
                    else if (!open) {
                        // With the panel out of the way two pictures lead to the stages next door.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            for (way in listOf(-1, 1)) {
                                if (way == 1) Control("Panel") { open = true }
                                val next = stages.getJSONObject((index + way).mod(count))
                                Door(next.getString("id"), next.getString("photo"), way) { move(way) }
                            }
                        }
                        val hint = trouble ?: if (mode == SWING) "Swing your arms to walk"
                        else if (mode != THROW) null
                        else if (hurried) "Too short. Keep the hand closed until the light is where you want it"
                        else (if (HandPermission.eyes) "Look at a place" else "Turn your head to a place") + ", close a hand, open it"
                        hint?.let { Note(it, Modifier.padding(start = 30.dp, end = 30.dp, bottom = 22.dp)) }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Control("←") { move(-1) }
                            Control(failure.ifEmpty { stage.getString("label") }, LABEL, lit = failure.isNotEmpty()) { if (failure.isNotEmpty()) retry++ }
                            Control(layouts[layout], VIEW) {
                                layout = (layout + 1) % layouts.size
                                prefs.edit().putInt("layout", layout).apply()
                            }
                            Control("→") { move(1) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Control(
                                if (details) stage.getString("interior") else stage.getString("feature"),
                                room = Modifier.weight(1f, false)
                            ) {
                                details = !details
                                // The instrument stands somewhere in the hall. On the table it is right here.
                                val spot = stage.getJSONArray("voice")
                                val (x, z) = if (sizes == null) 0.0 to -1.0
                                else (spot.getDouble(0) - visitor.at.x) / visitor.size to (spot.getDouble(1) - visitor.at.z) / visitor.size
                                val far = hypot(x, z).coerceAtLeast(.1)
                                val flat = hypot(head.forward.x, head.forward.z).coerceAtLeast(.01)
                                sound.exhibit(stage.getString("action"), far, (z * head.forward.x - x * head.forward.z) / far / flat)
                            }
                            Control("☀ " + times[time] + if (clock.isEmpty()) "" else "  $clock", said = "☀ " + times[time]) {
                                time = (time + 1) % times.size
                                prefs.edit().putInt("time", time).apply()
                            }
                            Control(if (audible) "♪ " + sound.title(stage.getString("id")) else "♪ Sound is off") {
                                audible = sound.toggle()
                                prefs.edit().putBoolean("sound", audible).apply()
                            }
                        }
                        sizes?.let { all ->
                            fun grow(next: Double) {
                                visitor.grow(next)
                                size = visitor.wanted
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Note(all.describe(size) + "  ·  " + all.against(size), Modifier.width(470.dp))
                                SizeBar(all.toSlider(size).toFloat()) { grow(all.fromSlider(it.toDouble())) }
                            }
                            Row(
                                Modifier.padding(bottom = 10.dp), Arrangement.spacedBy(6.dp),
                                Alignment.CenterVertically
                            ) {
                                for (p in all.presets) Control(p.label, 176, abs(ln(p.size / size)) < .02) { grow(p.size) }
                                Control("Hide", 130) { open = false }
                                Exit(leaving) { exit() }
                            }
                            Row(
                                Modifier.padding(bottom = 22.dp), Arrangement.spacedBy(6.dp),
                                Alignment.CenterVertically
                            ) {
                                // The sign that is left does not stand between the hand and the world.
                                fun pick(next: String) {
                                    choose(if (mode == next) "" else next)
                                    if (mode.isNotEmpty()) open = false
                                }
                                Control(if (mode == SWING) "Swing to walk  ·  on" else "Swing to walk", 388, mode == SWING) { pick(SWING) }
                                Control(if (mode == THROW) "Throwing  ·  on" else "Throw to teleport", 388, mode == THROW) { pick(THROW) }
                                Control("Show me how", 388) { lesson.start() }
                            }
                            trouble?.let { Note(it, Modifier.padding(bottom = 26.dp)) }
                        }
                        if (sizes == null) Exit(leaving) { exit() }
                    }
                }
            }
        },
        initial = { content, attachments ->
            attachments.entity("photo")?.let {
                it.enabled = false
                room.addChild(it)
                card = it
            }
            try {
                val map = withContext(NonCancellable + Dispatchers.IO) {
                    TextureResource.load("gallery/studio.exr", LoadType.FROM_ASSETS, ImageBasedLightingGenerationOption())
                }
                studio.value = map
                exhibition.studio = StageEnvironmentLightingComponent(ImageBasedLightSource.Single(map), 0f)
                    .also(exhibition.root.components::set)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e(TAG, "No studio light", e)
            }
            content.addEntity(room)
            room.addChild(exhibition.root)
            room.addChild(space)
            attachments.entity("route")?.let {
                it.place(0f, 1.02f, -1.75f)
                room.addChild(it)
                panel = it
            }
            ready = true
        }
    )
}
