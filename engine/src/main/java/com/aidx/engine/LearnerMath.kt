package com.aidx.engine

import kotlin.math.abs
import kotlin.math.sqrt

/** Float state with bounded double intermediates. Reference fallback for unsupported JNI. */
internal object LearnerMath {
    const val MAX = 8
    private const val LIMIT = 1_000_000f
    fun valid(x: FloatArray, n: Int): Boolean = x.size == n && x.all { it.isFinite() && abs(it) <= LIMIT }
    fun covariance(p: FloatArray, n: Int, psd: Boolean = false): Boolean {
        if (n !in 1..MAX || p.size != n*n || p.any { !it.isFinite() || abs(it) > 10f }) return false
        for (i in 0 until n) {
            if (p[i*n+i] < 0f) return false
            for (j in 0 until i) if (abs(p[i*n+j]-p[j*n+i]) > 1e-5f) return false
        }
        if (!psd) return true
        // A persisted covariance must be PSD: Cholesky with tiny tolerance for
        // float-rounding of semidefinite states, never a negative uncertainty.
        val l = DoubleArray(n*n)
        for (i in 0 until n) for (j in 0..i) {
            var v = (p[i*n+j].toDouble() + p[j*n+i]) * 0.5
            if (i == j) v += 1e-6
            for (k in 0 until j) v -= l[i*n+k]*l[j*n+k]
            if (i == j) {
                if (v <= 0 || !v.isFinite()) return false
                l[i*n+j] = sqrt(v)
            } else {
                l[i*n+j] = v/l[j*n+j]
            }
        }
        return true
    }
    fun update(w: FloatArray, p: FloatArray, x: FloatArray, y: Float,
               noise: Float, drift: Float): FloatArray? =
        LearnerNative.update(w,p,x,y,noise,drift) ?: reference(w,p,x,y,noise,drift)

    fun reference(w: FloatArray, p: FloatArray, x: FloatArray, y: Float,
                  noise: Float, drift: Float): FloatArray? {
        val n = w.size
        if (n !in 1..MAX || !valid(w,n) || !valid(x,n) || !covariance(p,n) ||
            !y.isFinite() || abs(y)>LIMIT || !noise.isFinite() || noise < 1e-9f || noise>10f ||
            !drift.isFinite() || drift !in 0f..1f) return null
        val px = DoubleArray(n)
        var prediction = 0.0
        for (i in 0 until n) {
            prediction += w[i].toDouble()*x[i]
            for (j in 0 until n) px[i] += p[i*n+j].toDouble()*x[j]
        }
        var variance = noise.toDouble()
        for (i in 0 until n) variance += x[i].toDouble()*px[i]
        if (!variance.isFinite() || variance < noise*0.5) return null
        val error = y-prediction
        val out = FloatArray(n+n*n)
        for (i in 0 until n) {
            val next = w[i]+px[i]/variance*error
            if (!next.isFinite() || abs(next)>LIMIT) return null
            out[i] = next.toFloat()
            for (j in 0 until n) {
                var cov = (p[i*n+j].toDouble()+p[j*n+i])*0.5-px[i]*px[j]/variance
                if (i==j) cov = (cov+drift).coerceIn(1e-6,10.0)
                if (!cov.isFinite() || abs(cov)>10) return null
                out[n+i*n+j]=cov.toFloat()
            }
        }
        return out
    }
}
