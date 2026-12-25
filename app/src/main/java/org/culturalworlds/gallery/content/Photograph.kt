package org.culturalworlds.gallery.content

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.*
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "CulturalWorlds"

/**
 * The photo of a stage. It hangs behind the visitor, opposite the landmark, and unfolds into a
 * scene of Gaussians around the head. All lengths are real metres of the room of the visitor.
 */
internal class Photograph(private val context: Context, private val space: Entity) {
    /** Where the card hangs, how large it is there, and the head it belongs to. */
    var card = Place(0.0, 1.55, AWAY)
        private set
    var size = 1.0
        private set
    private var eye = Place(0.0, 1.6, 0.0)
    private val holder = Entity().also(space::addChild)
    private var splats: Entity? = null
    private var resource: GaussianSplattingResource? = null
    private var reach = .6
    /** The corners of the open scene and the points halfway between them, in the room. */
    private var bounds = emptyList<Place>()

    val unfolded get() = splats != null
    var progress = 0.0
        private set

    /** Hangs the card behind [head]. [free] tells whether a point of the room lies in the open. */
    fun hang(head: Place, free: (Place) -> Boolean) {
        eye = head
        fun fits(far: Double) = listOf(.55, 1.0).all { t ->
            listOf(-1.1, 0.0, 1.1).all { x -> listOf(-.7, .65).all { y -> free(Place(head.x + x * far / AWAY * t, head.y + y * far / AWAY * t, head.z + far * t)) } }
        }
        // Where a wall is close the card comes closer too, and looks as large as ever.
        val far = generateSequence(AWAY) { it - .15 }.takeWhile { it > .8 }.firstOrNull(::fits) ?: .8
        card = Place(head.x, head.y - .03 * far, head.z + far)
        size = far / AWAY
        // The open scene keeps its angle, so a smaller one only lies nearer.
        reach = generateSequence(.72) { it - .06 }.takeWhile { it > .3 }.firstOrNull { k ->
            listOf(NEAR, FAR).all { z -> listOf(-.7, 0.0, .7).all { x -> listOf(-.5, .42).all { y -> free(Place(head.x + x * z * k, head.y + y * z * k, head.z + z * k)) } } }
        } ?: .3
    }

    /** The button that folds the photo floats below it. */
    fun button(): Place {
        val far = min(1.2, NEAR * reach * .9)
        return Place(eye.x, eye.y - .58 * far, eye.z + far)
    }

    /** Reads the Gaussians of a stage. Only one photo is ever in memory. */
    suspend fun open(id: String) {
        close()
        var pending: GaussianSplattingResource? = null
        try {
            val start = System.nanoTime()
            // A started load always comes back here and can be closed.
            withContext(NonCancellable + Dispatchers.IO) { pending = GaussianSplattingResource.load("gallery/photos/$id.spz") }
            currentCoroutineContext().ensureActive()
            val component = GaussianSplattingComponent()
            component.gaussianSplattingResource = pending!!
            component.enablePerformanceMode = true
            splats = Entity().also {
                it.components.set(component)
                it.components.set(TransformComponent().also { t -> t.setQuaternion(EulerAngles(0f, 0f, 180f).toQuat()) })
                spread(0.0)
                holder.addChild(it)
            }
            resource = pending
            pending = null
            android.util.Log.i(TAG, "Photo open $id in ${(System.nanoTime() - start) / 1_000_000} ms")
        } finally {
            pending?.close()
        }
    }

    /** From the size of the card at 0 to a scene around the head at 1. */
    fun spread(t: Double) {
        progress = t
        val (dx, dy, dz) = Triple(card.x - eye.x, card.y - eye.y, card.z - eye.z)
        val flat = hypot(dx, dz).coerceAtLeast(.01)
        // The middle of the picture lies three metres deep and begins right on the card.
        val small = WIDE / 2 * size / (SIDE * MIDDLE)
        val back = 1 - MIDDLE * small / flat
        val scale = small + (reach - small) * t
        val from = Place(eye.x + dx * back * (1 - t), eye.y + dy * (1 - t), eye.z + dz * back * (1 - t))
        val pose = TransformComponent()
        pose.position = Vector3(from.x.toFloat(), from.y.toFloat(), from.z.toFloat())
        pose.scaleVector = Vector3(scale.toFloat(), scale.toFloat(), scale.toFloat())
        pose.setQuaternion(EulerAngles(0f, Math.toDegrees(atan2(dx, dz)).toFloat(), 0f).toQuat())
        holder.components.set(pose)
        bounds = listOf(NEAR, FAR).flatMap { z ->
            listOf(-SIDE, 0.0, SIDE).flatMap { x ->
                listOf(-TALL, 0.0, TALL).map { y ->
                    val (ahead, aside) = z * scale / flat to x * z * scale / flat
                    Place(from.x + dx * ahead + dz * aside, from.y + y * z * scale, from.z + dz * ahead - dx * aside)
                }
            }
        }
    }

    /**
     * Shows the open scene only while [head] may see any of it. Nobody should pay for Gaussians
     * behind the back. It stays in memory and is there again before the eye gets to it, so call this
     * on every frame.
     */
    fun watch(head: Head) {
        val scene = splats ?: return
        if (!head.fixed) return
        val edge = if (scene.enabled) LEAVE else ENTER
        val on = bounds.any { p ->
            val (x, y, z) = Triple(p.x - head.at.x, p.y - head.at.y, p.z - head.at.z)
            x * head.forward.x + y * head.forward.y + z * head.forward.z > edge * sqrt(x * x + y * y + z * z)
        }
        if (on == scene.enabled) return
        scene.enabled = on
        android.util.Log.i(TAG, if (on) "Photo back in view" else "Photo out of view")
    }

    fun close() {
        if (splats == null) return
        // The entity goes first, because it still refers to the resource.
        splats?.destroy()
        resource?.close()
        splats = null
        resource = null
        bounds = emptyList()
        android.util.Log.i(TAG, "Photo closed")
    }

    suspend fun picture(id: String): ImageBitmap = withContext(Dispatchers.IO) {
        context.assets.open("gallery/photos/$id.jpg").use { BitmapFactory.decodeStream(it).asImageBitmap() }
    }

    companion object {
        /** Distance of the card and its width there. */
        const val AWAY = 2.3
        const val WIDE = 2.1
        /** A panel may not measure more than 1080 by 720 dp, so the card is enlarged in space. */
        const val ENLARGED = 1.99
        // The Gaussians lie between these depths, see tools/portals/photos.py.
        private const val NEAR = 2.35
        private const val FAR = 4.8
        private const val MIDDLE = 3.2
        // How far they reach to each side and up and down, for each metre of depth.
        private const val SIDE = .973
        private const val TALL = .608
        // Cosines of the angles between the line of sight and the scene at which it goes and comes
        // back, 80 and 75 degrees. A headset shows about 60, the rest is for a head that turns fast.
        private const val LEAVE = .17
        private const val ENTER = .26
    }
}

/** What the card shows, with the name of the photographer. The whole of it can be touched. */
@Composable
internal fun PhotoCard(picture: ImageBitmap?, label: String, credit: String, open: Boolean, act: () -> Unit) {
    val shape = RoundedCornerShape(34.dp)
    // A light over the whole of it would tint the photo.
    Pressable(act, shape = shape, fill = Color.Transparent) {
        Column(Modifier.background(Color(0xee0f1930), shape).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!open) Box(Modifier.size(912.dp, 570.dp).clip(RoundedCornerShape(22.dp))) {
                picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
            BasicText(
                label, modifier = Modifier.padding(26.dp, 16.dp, 26.dp, if (open) 16.dp else 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = Color(0xffffda99), fontSize = 30.sp, textAlign = TextAlign.Center),
            )
            if (!open) BasicText(
                credit, modifier = Modifier.padding(horizontal = 26.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = Color(0xffb9c4dd), fontSize = 19.sp, textAlign = TextAlign.Center),
            )
        }
    }
}
