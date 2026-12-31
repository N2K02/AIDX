package com.aidx.engine

import android.util.Log
import kotlin.math.abs

/** Runtime parity self-check once, then one allocation-bounded JNI call per measurement.
 * Any absent or incompatible native implementation uses the exact reference instead. */
internal object LearnerNative {
    private external fun stepNative(w: FloatArray, p: FloatArray, x: FloatArray, y: Float,
                                    noise: Float, drift: Float, output: FloatArray): Boolean
    private external fun speechCutNative(pcm: FloatArray, count: Int): Int
    private val ready: Boolean by lazy {
        runCatching {
            System.loadLibrary("aidx")
            val w = floatArrayOf(0.3f,1.5f); val p = floatArrayOf(1f,0f,0f,1f); val x = floatArrayOf(1f,2f)
            val expected = checkNotNull(LearnerMath.reference(w,p,x,2f,0.02f,0.0001f))
            val out = FloatArray(expected.size)
            val pcm=FloatArray(19200) { if(it in 14400..17600) 0f else 0.5f }
            val cut=SpeechRules.cutReference(pcm,pcm.size)
            val ok = stepNative(w,p,x,2f,0.02f,0.0001f,out) &&
                out.indices.all { out[it].isFinite() && abs(out[it]-expected[it]) < 1e-5f } &&
                speechCutNative(pcm,pcm.size)==cut
            if (ok) runCatching { Log.i("AIDX-AI","RUST_LEARNER_PARITY_OK") }
            ok
        }.getOrDefault(false)
    }
    fun ensureReady(): Boolean = ready
    fun cut(pcm:FloatArray,count:Int):Int? = if (!ready) null else
        runCatching { speechCutNative(pcm,count).takeIf { it in count*2/3..count } }.getOrNull()
    fun update(w: FloatArray, p: FloatArray, x: FloatArray, y: Float, noise: Float, drift: Float): FloatArray? {
        val n=w.size
        if (n !in 1..LearnerMath.MAX || x.size!=n || p.size!=n*n || !ready) return null
        return runCatching {
            val out=FloatArray(n+n*n)
            out.takeIf { stepNative(w,p,x,y,noise,drift,it) && it.all(Float::isFinite) }
        }.getOrNull()
    }
}
