package org.culturalworlds.gallery.content

import android.content.res.AssetManager
import android.graphics.Bitmap
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PrimitiveType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async

/**
 * The shadows of a whole day in one bay, worked out beforehand by lapse.js for every twenty minutes.
 * The app fades from one of these times to the next. Live shadows would draw the bay once more for
 * every frame. The ground has two pictures of its shadows from above that take turns, everything
 * else a darkness at each corner that is mixed here.
 */
internal class Sweep private constructor(
    private val times: Int, private val first: Int, private val step: Int, private val tiles: Int, private val tile: Int, private val rim: Int,
    private val places: FloatArray, private val floors: List<MeshResource>, private val picture: TextureResource,
    private val mesh: MeshResource, private val corners: Int, private val dark: ByteArray, private val groups: List<Int>,
) {
    // [load] runs on any thread, but entities only come into being on the main one.
    val root by lazy { Entity().also { it.enabled = false } }
    private val sheets = ArrayList<UnlitMaterial>()
    private val shown = intArrayOf(-1, -1)
    private val values = IntArray(corners)
    private var mixing: Deferred<Unit>? = null
    private var mixed = Float.NaN

    /** Whether [bind] has given it its paints. */
    val ready get() = sheets.isNotEmpty()

    /** Takes over the paints of the resting shadows [paints], which know the outlines of the leaves. */
    fun bind(paints: List<UnlitMaterial>) {
        val black = Color4(0f, 0f, 0f, 1f)
        fun paint(like: UnlitMaterial?) = UnlitMaterial.create(like?.getBlendingMode() ?: BlendingMode.FADE).apply {
            setBaseColor(black)
            setDepthWrite(false)
            like?.let {
                setCullingMode(it.getCullingMode())
                // A paint without a picture answers with one that is closed.
                it.getBaseColorTexture()?.takeIf { leaf -> leaf.valid }?.let { leaf -> setBaseColorTexture(leaf) }
            }
        }
        for (floor in floors) paint(null).let {
            it.setBaseColorTexture(picture)
            sheets += it
            root.addChild(Entity().apply { components.set(ModelComponent(floor, it)) })
        }
        root.addChild(Entity().apply { components.set(ModelComponent(mesh, groups.map<Int, Material> { paint(paints[it]) }.toTypedArray())) })
    }

    /** Shows the shadows of an hour, or a share of them. Call it on every frame while the sun moves. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun at(hour: Float, strength: Float, worker: CoroutineScope) {
        // Before the first time and after the last one there is a time without shadows.
        val place = (hour * 60 - first) / step
        val on = ready && place > -1 && place < times && strength > 0
        if (root.enabled != on) root.enabled = on
        if (!on) return
        val k = floor(place).toInt()
        val t = place - k
        for (p in 0..1) {
            val next = (k and 1) != p
            val number = if (next) k + 1 else k
            val there = number in 0 until times
            if (there) turn(p, number)
            sheets[p].setOpacity(if (there) share((if (next) t else 1 - t) * strength) else 0f)
        }
        val wish = place + strength * times
        mixing?.let { if (!it.isCompleted) return }
        if (mixing != null) {
            mixing = null
            mesh.updateRawMeshVertexBuffer(1) { it.asIntBuffer().put(values); true }
        }
        if (abs(wish - mixed) < SMALL) return
        mixed = wish
        mixing = worker.async(Dispatchers.Default) { mix(k, (t * 256).toInt(), (share(strength) * 256).toInt()) }
    }

    /** The darkness between two times at every corner, in the last byte of a colour. */
    private fun mix(k: Int, t: Int, strength: Int) {
        val a = k * corners
        val b = a + corners
        for (i in 0 until corners) {
            val v = (if (k < 0) 0 else dark[a + i].toInt() and 255) * (256 - t) + (if (k + 1 == times) 0 else dark[b + i].toInt() and 255) * t
            values[i] = ((v * strength) shr 16) shl 24
        }
    }

    /** Lets a sheet of the ground show the picture of another time. */
    private fun turn(sheet: Int, number: Int) {
        if (shown[sheet] == number) return
        shown[sheet] = number
        val inner = tile - 2 * rim
        val (wide, high) = (tile * tiles).toFloat() to (tile * rows(times, tiles)).toFloat()
        val (x, y) = number % tiles * tile + rim to number / tiles * tile + rim
        val at = FloatArray(places.size) { if (it and 1 == 0) (places[it] * inner + x) / wide else 1 - (places[it] * inner + y) / high }
        floors[sheet].updateRawMeshVertexBuffer(1) { it.asFloatBuffer().put(at); true }
    }

    fun destroy() {
        root.destroy()
        (floors + mesh + picture).forEach { it.close() }
    }

    companion object {
        private fun rows(times: Int, tiles: Int) = (times + tiles - 1) / tiles

        // How dark a shadow at noon is, and the smallest change that is worth new corners.
        private const val DEEP = .8f
        private const val SMALL = 1 / 20f

        /**
         * The opacity of one of two shadows that lie on each other, when they fade by [part] and the
         * rest. Both together darken a place that is in the shadow of both just as one of them does.
         */
        fun share(part: Float) = (1 - (1 - DEEP).pow(part)) / DEEP

        /** Reads what lapse.js has packed. Does not touch the scene, so any thread will do. */
        fun load(assets: AssetManager, name: String): Sweep {
            DataInputStream(assets.open("gallery/$name.bin").buffered(1 shl 16)).use { return read(it) }
        }

        private fun read(file: DataInputStream): Sweep {
            fun take(n: Int) = ByteBuffer.wrap(ByteArray(n * 4).also(file::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            fun floats(n: Int) = FloatArray(n).also { take(n).asFloatBuffer().get(it) }
            fun ints(n: Int) = IntArray(n).also { take(n).asIntBuffer().get(it) }
            val (times, first, step, tiles) = ints(4)
            val (tile, rim, low, lowCount) = ints(4)
            val (corners, count, leaves, groups) = ints(4)
            val parts = List(groups) { ints(2).let { (paint, size) -> paint to size } }
            val (ground, places, lowIndex) = Triple(floats(low * 3), floats(low * 2), ints(lowCount))
            val floors = List(2) { mesh(ground, null, lowIndex, listOf(lowCount), "Shadow of the ground $it") }
            val position = floats(corners * 3)
            val uv = FloatArray(corners * 2).also { floats(leaves * 2).copyInto(it) }
            val rest = mesh(position, uv, ints(count), parts.map { it.second }, "Shadow of the bay")
            val dark = ByteArray(corners * times).also(file::readFully)
            val (wide, high) = tile * tiles to tile * rows(times, tiles)
            // The SDK takes no pictures with darkness alone, although its guide says so. Soft shadows
            // look the same without smaller copies of the picture.
            val sheet = Bitmap.createBitmap(wide, high, Bitmap.Config.ARGB_8888)
            val (bytes, row) = ByteArray(wide) to IntArray(wide)
            for (y in 0 until high) {
                file.readFully(bytes)
                for (x in 0 until wide) row[x] = bytes[x].toInt() shl 24
                sheet.setPixels(row, 0, wide, 0, y, wide, 1)
            }
            val picture = TextureResource.create(sheet, TextureCreateOption().apply { mipmapMode = TextureMipmapMode.NONE })
            sheet.recycle()
            // The SDK drops whatever no entity uses, but these wait until their stage comes into view.
            (floors + rest + picture).forEach { it.toGlobal() }
            return Sweep(times, first, step, tiles, tile, rim, places, floors, picture, rest, corners, dark, parts.map { it.first })
        }

        /** With [uv] the colours can change later, without it the places in the picture. */
        private fun mesh(position: FloatArray, uv: FloatArray?, index: IntArray, parts: List<Int>, name: String): MeshResource {
            val n = position.size / 3
            val (low, high) = FloatArray(3) { Float.MAX_VALUE } to FloatArray(3) { -Float.MAX_VALUE }
            for (i in position.indices) {
                low[i % 3] = min(low[i % 3], position[i])
                high[i % 3] = max(high[i % 3], position[i])
            }
            val still = RawMeshStreamLayout(0, 0, if (uv == null) 16 else 20)
            val descriptor = RawMeshDescriptorBuilder().use { b ->
                b.streamLayout(still).streamLayout(RawMeshStreamLayout(1, 0, if (uv == null) 8 else 4))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                // Every mesh has colours. Without them the headset takes other numbers for colours.
                if (uv == null) b.streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.UV0, MeshVertexAttributeType.FLOAT2, false, 0, 1))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 12, 0))
                else b.streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.UV0, MeshVertexAttributeType.FLOAT2, false, 12, 0))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                b.vertexCount(n).indexCount(index.size).indexType(MeshIndexSizeType.UNSIGNED_INT).isDynamic(true)
                    .boundingBox(BoundingBox(
                        Vector3((low[0] + high[0]) / 2, (low[1] + high[1]) / 2, (low[2] + high[2]) / 2),
                        Vector3((high[0] - low[0]) / 2, (high[1] - low[1]) / 2 + .01f, (high[2] - low[2]) / 2),
                    ))
                var from = 0
                parts.forEachIndexed { i, size ->
                    b.addSubMesh(from, size, i, "$name $i", PrimitiveType.TRIANGLES)
                    from += size
                }
                b.build()
            }
            return descriptor.use { d ->
                RawMesh.create(d).use { raw ->
                    check(raw.populateVertexBuffer(0) { to ->
                        for (v in 0 until n) {
                            for (k in 0..2) to.putFloat(position[v * 3 + k])
                            // Pictures stand on their head in meshes of our own, while the SDK turns those of a glTF file.
                            if (uv == null) to.putInt(-1) else to.putFloat(uv[v * 2]).putFloat(1 - uv[v * 2 + 1])
                        }
                        true
                    })
                    check(raw.populateVertexBuffer(1) { to -> while (to.remaining() >= 4) to.putInt(0); true })
                    check(raw.populateIndicesBuffer { to -> to.asIntBuffer().put(index); true })
                    MeshResource.createWithRawMesh(raw, name)
                }
            }
        }
    }
}
