@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's video chip decodes, and AIDX's GPU stage draws: Android's own renderer hands its pictures to
 * [ChipScreen] instead of the screen. Where that makes no sense or the GPU is too slow, the chip gets the screen.
 */
internal class ChipRenderer(builder: MediaCodecVideoRenderer.Builder, private val tuning: Tuning) : MediaCodecVideoRenderer(builder) {
    private var real: Surface? = null
    private var output: Surface? = null
    private var screen: ChipScreen? = null
    private var format: Format? = null
    private var guard = ChipGuard(ChipWork.FULL)
    private var fresh = false
    private var nextLookMs = 0L

    override fun getName() = "AidxChipRenderer"

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType != Renderer.MSG_SET_VIDEO_OUTPUT) { super.handleMessage(messageType, message); return }
        real = message as? Surface
        if (real == null) {
            give(null)
            screen?.detach() // before this returns, because the surface disappears right after
        } else route()
    }

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        super.onEnabled(joining, mayRenderStartOfStream)
        fresh = true
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        formatHolder.format?.let { f ->
            val before = format
            format = f
            if (fresh) { fresh = false; EngineStats.reset(); EngineStats.video = "${f.sampleMimeType?.substringAfter('/')} ${f.width}x${f.height}" }
            if (before == null || before.width != f.width || before.height != f.height || before.frameRate != f.frameRate) guard = ChipGuard(tuning.chip.start(f.width, f.height, f.frameRate))
            route() // the chip's decoder is about to be created and asks where to draw
        }
        return super.onInputFormatChanged(formatHolder)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now >= nextLookMs) { nextLookMs = now + 400
            val f = format
            if (real != null && f != null) {
                if (guard.recover(now, state == Renderer.STATE_STARTED)) {
                    if (tuning.thermal < 3) tuning.chip.learn(f.width, f.height, f.frameRate, guard.work)
                    EngineStats.event(now, if (guard.work == ChipWork.FULL) "Brain: clean-up and sharpening are back" else "Brain: the GPU improves the chip's pictures again")
                }
                route()
            }
        }
        super.render(positionUs, elapsedRealtimeUs)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        guard.settle()
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
    }
    override fun onStarted() { guard.settle(); super.onStarted() }

    private fun route() {
        val f = format
        val to = real ?: return
        val work = if (f == null) ChipWork.DIRECT else ChipRoute.work(
            guard.work, ChipRoute.hdr(f.colorInfo?.colorTransfer ?: -1), f.drmInitData != null, tuning.brainOn || tuning.look.changed, tuning.chipSaving, tuning.thermal, tuning.plannedChip,
        )
        EngineStats.chipCeiling = if (f == null || ChipRoute.hdr(f.colorInfo?.colorTransfer ?: -1) || f.drmInitData != null || guard.refused) ChipWork.DIRECT else guard.work
        if (work != ChipWork.DIRECT && f != null) {
            val s = screen ?: ChipScreen.open(tuning).also { screen = it }
            if (s != null && !s.broken) {
                give(s.input)
                s.attach(to, f, guard, work)
                return
            }
            guard.giveUp()
        }
        if (output !== to) { screen?.detach(forget = true); give(to) }
        EngineStats.chip = null
        EngineStats.upscaleMs = 0f
        if (f == null) return
        val why = ChipRoute.why(guard.refused, ChipRoute.hdr(f.colorInfo?.colorTransfer ?: -1), f.drmInitData != null, tuning.brainOn || tuning.look.changed, tuning.chipSaving, tuning.thermal)
        if (tuning.plannedChip == ChipWork.DIRECT && !tuning.chipSaving && !guard.refused && tuning.thermal < 4) { EngineStats.gpuNote = "AI energy plan"; return }
        if (why != EngineStats.gpuNote) { EngineStats.gpuNote = why; EngineStats.event(SystemClock.elapsedRealtime(), "Brain: video chip draws alone, $why") }
    }

    private fun give(next: Surface?) {
        if (output === next) return
        output = next
        super.handleMessage(Renderer.MSG_SET_VIDEO_OUTPUT, next)
    }

    override fun onDisabled() {
        super.onDisabled()
        format = null
        screen?.detach() // AIDX's own decoder may need the screen next
        EngineStats.chip = null
        EngineStats.chipCeiling = ChipWork.FULL
    }

    override fun onReset() {
        super.onReset()
        give(null)
        screen?.release()
        screen = null
    }

    override fun onRelease() {
        super.onRelease()
        screen?.release()
        screen = null
    }
}

/** Receives the chip's pictures as GPU textures and draws them at the moment they are due. Has its own thread. */
internal class ChipScreen private constructor(private val tuning: Tuning) {
    private val thread = HandlerThread("AIDX screen", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private var native = 0L
    private var name = 0
    private lateinit var texture: SurfaceTexture
    lateinit var input: Surface; private set
    @Volatile var broken = false; private set

    // Used on the thread only.
    private var target: Surface? = null
    private var format: Format? = null
    private var guard: ChipGuard? = null
    private var work = ChipWork.FULL
    private val place = FloatArray(16)
    private var pictures = 0L
    private var filled = false
    private var failures = 0
    private var skipped = 0
    private val matcher = ScreenMatcher()
    private val size = IntArray(2)
    private val upscaler = FloatArray(3)
    private val gate = UpscaleGate(NpuJobs.SHARE) { EngineStats.event(SystemClock.elapsedRealtime(), it) }
    private var task = NpuTask.SHARPEN

    private fun prepare() {
        native = AidxNative.screenCreate()
        name = AidxNative.chipOpen(native)
        if (name == 0) { broken = true; return }
        texture = SurfaceTexture(name)
        input = Surface(texture)
        texture.setOnFrameAvailableListener({ arrived() }, handler)
    }

    /** Draws on [surface] from now on. Cheap when nothing changed. */
    fun attach(surface: Surface, format: Format, guard: ChipGuard, work: ChipWork) {
        handler.post {
            val new = target !== surface
            target = surface; this.format = format; this.guard = guard; this.work = work
            EngineStats.chip = work
            if (new) { guard.settle(); failures = 0; if (filled) draw(0) } // a paused video shows its picture again
        }
    }

    /** Lets go of the screen before it returns. [forget]: the next picture here comes later in the video, so the last one must not be shown again. */
    fun detach(forget: Boolean = false) = wait {
        if (forget) filled = false
        if (target == null) return@wait
        target = null
        matcher.forget()
        AidxNative.chipPark(native)
    }

    fun release() {
        wait {
            target = null
            if (native != 0L) {
                if (name != 0) { texture.setOnFrameAvailableListener(null); input.release(); texture.release() }
                AidxNative.screenDestroy(native)
            }
            native = 0; name = 0; broken = true
        }
        thread.quitSafely()
    }

    private fun wait(what: () -> Unit) {
        val done = CountDownLatch(1)
        if (handler.post { try { what() } finally { done.countDown() } }) done.await(2, TimeUnit.SECONDS)
    }

    private fun arrived() {
        if (native == 0L || broken) return
        try {
            texture.updateTexImage()
            texture.getTransformMatrix(place)
            filled = true
        } catch (e: RuntimeException) { fail("the picture did not arrive: ${e.message}"); return }
        if (target == null) return
        val due = texture.timestamp
        val frameNs = (Processors.frameMs(format?.frameRate ?: 0f) * 1e6f).toLong()
        val g = guard ?: return
        // Far behind: leaving a picture out catches up, drawing it would only make the next ones late too.
        if (System.nanoTime() > due + 2 * frameNs && skipped < 3) { skipped++; judge(g, true); return }
        skipped = 0
        val began = System.nanoTime()
        if (!draw(due)) return
        val ms = (System.nanoTime() - began) / 1e6f
        EngineStats.screenMs = if (EngineStats.screenMs == 0f) ms else EngineStats.screenMs * 0.95f + ms * 0.05f
        judge(g, System.nanoTime() > due + maxOf(frameNs / 2, 8_000_000L))
    }

    private fun judge(g: ChipGuard, late: Boolean) {
        val enlarged = g.enlarging
        if (!g.shown(SystemClock.elapsedRealtime(), late)) return
        val f = format ?: return
        if (enlarged && !g.enlarging) { gate.late(SystemClock.elapsedRealtime()); EngineStats.upscaleMs = 0f; return }
        if (tuning.thermal < 3) tuning.chip.learn(f.width, f.height, f.frameRate, g.work)
        work = ChipWork.entries[maxOf(g.work.ordinal, tuning.plannedChip?.ordinal ?: 0)]
        EngineStats.event(SystemClock.elapsedRealtime(), if (g.work == ChipWork.LIGHT) "Brain: fewer extras, the GPU ran late" else "Brain: video chip draws directly, the GPU ran late")
    }

    /** What the NPU does with this picture: 0 nothing, 1 times itself with it, 2 enlarges it. Only where the screen shows more pixels than the video has. */
    private fun enlarge(f: Format, g: ChipGuard, wanted: Boolean, due: Long): Int {
        if (due <= 0) return 0
        task = if (!wanted || Processors.npuName.isEmpty() || tuning.saveBattery || tuning.thermal >= 2) NpuTask.SHARPEN
            else NpuJobs.shared.pick(f.width, f.height, false, EngineStats.screenWidth, EngineStats.screenHeight, task)
        AidxNative.screenUpscaler(native, upscaler)
        val step = gate.step(SystemClock.elapsedRealtime(), f.width, f.height, Processors.frameMs(f.frameRate), task == NpuTask.DETAIL, upscaler[0].toInt(), upscaler[1], upscaler[2].toInt())
        g.enlarging = gate.using
        if (upscaler[0] == 1f) g.settle() // preparing the NPU keeps the phone busy for a moment, which says nothing about the GPU
        EngineStats.upscaleMs = if (gate.using) upscaler[1] else 0f
        return step.ordinal
    }

    private fun draw(due: Long): Boolean {
        val to = target ?: return false
        val f = format ?: return false
        val upright = f.rotationDegrees % 180 == 0
        val full = work == ChipWork.FULL
        val extras = full && !tuning.rest
        val larger = guard?.let { enlarge(f, it, extras && tuning.brainOn, due) } ?: 0
        val note = AidxNative.chipDraw(native, name, place, if (upright) f.width else f.height, if (upright) f.height else f.width, to,
            // The network already adds what sharpening would only guess.
            if (!extras) 0f else if (EngineStats.upscaleMs > 0f) tuning.sharpness * 0.5f else tuning.sharpness, tuning.look.values(tuning.compare, tuning.crop), due, extras, larger)
        EngineStats.gpuNote = note.orEmpty()
        if (note != null) { if (++failures >= 5) fail(note); return false }
        failures = 0
        if (pictures++ % 12 == 0L) lookAtScreen(native, size)
        matcher.match(to, f.frameRate)
        return true
    }

    private fun fail(why: String) {
        broken = true
        EngineStats.event(SystemClock.elapsedRealtime(), "Brain: video chip draws directly, $why")
    }

    companion object {
        /** Null when the GPU cannot be used this way. */
        fun open(tuning: Tuning): ChipScreen? {
            if (!AidxNative.available) return null
            val s = ChipScreen(tuning)
            s.wait { runCatching { s.prepare() }.onFailure { s.broken = true } }
            if (!s.broken && s.name != 0) return s
            s.release()
            return null
        }
    }
}

/** Reads what the GPU stage saw and decided, for the interface and the brain. */
internal fun lookAtScreen(screen: Long, size: IntArray) {
    val scene = FloatArray(11)
    val bars = FloatArray(5)
    val judge = FloatArray(3)
    val seen = AidxNative.screenSeen(screen, size, scene, bars)
    AidxNative.screenJudge(screen, judge)
    EngineStats.bars = bars
    EngineStats.judge = judge
    EngineStats.colour = FloatArray(5).also { AidxNative.screenColour(screen, it) }
    EngineStats.screenWidth = size[0]; EngineStats.screenHeight = size[1]
    if (seen) EngineStats.scene = scene
}

/** Tells Android how many pictures a second are coming, so the screen can refresh in step with them. */
internal class ScreenMatcher {
    private var matched: Surface? = null
    private var matchedFps = 0f
    fun forget() { matched = null }
    fun match(surface: Surface, fps: Float) {
        if (Build.VERSION.SDK_INT < 30 || !(fps >= 1f) || fps == matchedFps && surface === matched) return
        matched = surface; matchedFps = fps
        runCatching { surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
    }
}
