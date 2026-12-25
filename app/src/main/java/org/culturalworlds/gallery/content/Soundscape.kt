package org.culturalworlds.gallery.content

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.util.Log
import org.json.JSONObject
import java.io.File
import kotlin.math.*
import kotlin.random.Random

private const val TAG = "CulturalWorlds"

/** The numbers of configs/sound.json. */
internal class Loudness(source: JSONObject) {
    val music = source.getDouble("music")
    val nature = source.getDouble("nature")
    val steps = source.getDouble("steps")
    val cues = source.getDouble("cues")
    val fade = source.getDouble("fade")
    val rest = source.getDouble("rest")
    val variants = source.getInt("variants")
    private val s = source.getJSONObject("stride")
    val still = s.getDouble("still")
    val base = s.getDouble("base")
    val gain = s.getDouble("gain")
    val pieces = source.getJSONObject("pieces").let { all ->
        all.keys().asSequence().associateWith { all.getJSONObject(it).getString("title") }
    }
}

// The rules of src/orchestration/soundscape.js.

/** Giants sound deep and heavy, the tiny high and faint. The ground booms under a giant. */
internal class Voice(size: Double) {
    val rate = size.pow(-.22).coerceIn(.6, 1.9)
    val volume = size.pow(.3).coerceIn(.4, 1.0)
    val boom = (log2(size) / 3).coerceIn(0.0, 1.0)
}

internal class Step(val foot: Int, val firm: Double)

/** Turns the way of a visitor into steps, measured in body sizes. */
internal class Strides(private val still: Double, private val base: Double, private val gain: Double) {
    private var x = Double.NaN
    private var z = Double.NaN
    private var speed = 0.0
    private var gone = 0.0
    private var since = 0.0
    private var foot = 1
    private var walking = false

    private fun step(firm: Double): Step {
        foot = -foot
        since = 0.0
        return Step(foot, firm)
    }

    private fun stop() {
        speed = 0.0
        gone = 0.0
        since = 0.0
        walking = false
    }

    /** After a jump the next steps count from the new place. */
    fun leap() {
        x = Double.NaN
        stop()
    }

    fun move(toX: Double, toZ: Double, size: Double, dt: Double): Step? {
        if (dt <= 0) return null
        val way = if (x.isNaN()) 0.0 else hypot(toX - x, toZ - z) / size
        x = toX
        z = toZ
        if (way > 2.5) {
            stop()
            return null
        }
        speed += (way / dt - speed) * min(1.0, dt * 12)
        val stride = base + gain * speed
        if (!walking) {
            // A head that sways does not walk.
            if (speed < still) return null
            walking = true
            gone = stride * .5
            since = 0.0
        }
        gone += way
        since += way
        if (speed < still * .6) {
            walking = false
            // The other foot follows softly.
            return if (since > stride * .25) step(.55) else null
        }
        if (gone < stride) return null
        gone = min(gone - stride, stride * .5)
        return step(1.0)
    }
}

/** A walk from a file, because the head of an emulator stands still. Debug builds only. */
internal class RehearsedWalk(file: File) {
    // Seconds, x and z in real metres.
    private val rows = file.readLines().filter { it.isNotBlank() }.map { line -> line.trim().split(' ').map(String::toDouble) }
    private var began = -1.0

    /** How far the head is from where it was, or null at the end. */
    fun read(seconds: Double): Place? {
        if (began < 0) began = seconds
        val t = seconds - began
        val i = rows.indexOfLast { it[0] <= t }
        if (i < 0 || i == rows.lastIndex) return null
        val (a, b) = rows[i] to rows[i + 1]
        val u = (t - a[0]) / (b[0] - a[0])
        return Place(a[1] + (b[1] - a[1]) * u, 0.0, a[2] + (b[2] - a[2]) * u)
    }
}

/** Music and air of a stage, steps, and the cues for throwing, landing and changing size. */
internal class Soundscape(private val context: Context, private val rules: Loudness, on: Boolean) {
    var on = on
        private set
    // The headset may be taken off or the system may show its own room.
    private var hidden = false
    private val loud = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
    private val pool = SoundPool.Builder().setMaxStreams(10)
        .setAudioAttributes(loud.setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
    private val clips = HashMap<String, Int>()
    private val tracks = ArrayList<Track>()
    private val walk = Strides(rules.still, rules.base, rules.gain)
    private var stage = ""
    private var quiet = 1.0
    private var night = 1.0
    private var hush = 0.0
    private var grown = 0.0
    private var turn = 0
    private val later = ArrayList<Pair<Double, () -> Unit>>()
    private var clock = 0.0

    init {
        for (file in context.assets.list("gallery/clips").orEmpty())
            context.assets.openFd("gallery/clips/$file").use { clips[file.substringBefore('.')] = pool.load(it, 1) }
    }

    /** One long file with a volume that moves slowly to its goal. */
    private inner class Track(val name: String, loop: Boolean, var goal: () -> Double) {
        private val player = MediaPlayer()
        private var ready = false
        private var level = 0.0
        private var rest = 0.0
        var over = false

        init {
            player.setAudioAttributes(loud.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            player.setOnPreparedListener { ready = true }
            player.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "Load failed sound $name $what $extra")
                ready = false
                true
            }
            if (!loop) player.setOnCompletionListener { rest = rules.rest }
            context.assets.openFd("gallery/sounds/$name.m4a").use { player.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            player.isLooping = loop
            player.prepareAsync()
        }

        /** Says whether the track is still needed. */
        fun drive(dt: Double): Boolean {
            // What nobody can hear does not run.
            val to = (if (on && !hidden) goal() else 0.0).let { if (it < .002) 0.0 else it }
            val pace = dt / rules.fade
            level = if (to > level) min(to, level + pace) else max(to, level - pace)
            if (rest > 0) rest -= dt
            if (ready && rest <= 0) {
                player.setVolume(level.toFloat(), level.toFloat())
                if (level > 0 && !player.isPlaying) {
                    player.start()
                    Log.i(TAG, "Playing $name")
                } else if (level == 0.0 && player.isPlaying) player.pause()
            }
            return !(over && level == 0.0)
        }

        fun pause() {
            level = 0.0
            if (ready && player.isPlaying) player.pause()
        }

        fun release() = player.release()
    }

    private fun clip(name: String, volume: Double = 1.0, rate: Double = 1.0, pan: Double = 0.0) {
        if (!on || hidden) return
        Log.i(TAG, "Heard $name")
        val side = (pan.coerceIn(-1.0, 1.0) + 1) * PI / 4
        val id = clips[name] ?: return
        pool.play(id, (volume * cos(side)).toFloat(), (volume * sin(side)).toFloat(), 1, 0, rate.toFloat().coerceIn(.5f, 2f))
    }

    private fun after(delay: Double, action: () -> Unit) {
        if (delay <= 0) action() else later += clock + delay to action
    }

    private fun foot(surface: String, size: Double, step: Step, delay: Double = 0.0) = after(delay) {
        val voice = Voice(size)
        turn = (turn + 1 + Random.nextInt(rules.variants - 1)) % rules.variants
        clip("$surface-${turn + 1}", rules.steps * voice.volume * step.firm * Random.nextDouble(.85, 1.0),
            voice.rate * Random.nextDouble(.96, 1.04), step.foot * .16)
        if (voice.boom > 0) clip("boom", rules.steps * voice.boom * step.firm, .8 + .4 * voice.rate)
    }

    fun title(id: String) = rules.pieces[id].orEmpty()

    fun toggle(): Boolean {
        on = !on
        return on
    }

    /** Each stage has a piece of music and its own air. */
    fun enter(id: String, volume: Double) {
        quiet = volume
        if (stage == id) return
        stage = id
        for (t in tracks) {
            t.over = true
            t.goal = { 0.0 }
        }
        try {
            tracks += Track(id, false) { rules.music * quiet * if (hush > 0) .25 else 1.0 }
            tracks += Track("$id-day", true) { rules.nature * quiet * cos(night * PI / 2) }
            tracks += Track("$id-night", true) { rules.nature * quiet * sin(night * PI / 2) }
        } catch (e: java.io.IOException) {
            Log.e(TAG, "Load failed sound $id", e)
        }
    }

    fun fly(size: Double) = clip("throw", rules.cues, Voice(size).rate)

    fun land(surface: String, size: Double, delay: Double = 0.0) {
        walk.leap()
        val voice = Voice(size)
        after(delay) { clip("land", rules.cues * voice.volume, voice.rate) }
        foot(surface, size, Step(-1, 1.0), delay)
        foot(surface, size, Step(1, .7), delay + .07)
    }

    /** The way to another stage. */
    fun travel(surface: String, size: Double) {
        clip("throw", rules.cues * .6, .8)
        land(surface, size, .25)
    }

    fun leap() = walk.leap()

    /** An instrument sounds from the side where it stands. */
    fun exhibit(action: String, far: Double, pan: Double) {
        if (action !in clips) return
        hush = 6.5
        clip(action, .9 * min(1.0, 4 / max(.1, far)), 1.0, pan)
    }

    /** Runs on every frame. [surface] names the floor under the visitor. */
    fun frame(dt: Double, x: Double, z: Double, size: Double, wanted: Double, dark: Double, idle: Boolean, surface: () -> String) {
        clock += dt
        night = dark
        hush = max(0.0, hush - dt)
        grown = max(0.0, grown - dt)
        tracks.removeAll { t -> !t.drive(dt).also { if (!it) t.release() } }
        later.filter { it.first <= clock }.forEach {
            later -= it
            it.second()
        }
        if (idle) return walk.leap()
        val change = log2(wanted / size)
        if (abs(change) > .12 && grown == 0.0) {
            grown = .9
            clip(if (change > 0) "grow" else "shrink", rules.cues * abs(change).coerceIn(.4, 1.0))
        }
        walk.move(x, z, size, dt)?.let { foot(surface(), size, it) }
    }

    /** Frames stop with the view, so everything has to fall silent at once. */
    fun hide(away: Boolean) {
        hidden = away
        if (!away) return
        later.clear()
        tracks.forEach { it.pause() }
        pool.autoPause()
    }

    fun release() {
        tracks.forEach { it.release() }
        tracks.clear()
        pool.release()
    }
}
