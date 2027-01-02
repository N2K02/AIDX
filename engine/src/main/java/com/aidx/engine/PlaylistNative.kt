package com.aidx.engine

/** Batch structural source spans, retaining original Java metadata/URI policy. */
object PlaylistNative {
    private external fun scanNative(input: String): IntArray?
    private val ready by lazy {
        try {
            System.loadLibrary("aidx")
            scanNative(" #EXTINF:-1, A\nhttp://example.test")?.contentEquals(
                intArrayOf(1,14,1,2,15,34,4,-1)) == true
        } catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    }
    fun index(input: String): IntArray? {
        if (input.length !in 4096..8_000_000 || !ready) return null
        val result = try { scanNative(input) } catch (_: LinkageError) { null } catch (_: SecurityException) { null } ?: return null
        if (result.size > 400_000 || result.size % 4 != 0) return null
        var previous = 0
        for (i in result.indices step 4) {
            val a=result[i]; val b=result[i+1]; val type=result[i+2]; val comma=result[i+3]
            if (a<previous || b<=a || b>input.length || type !in 1..4) return null
            if (type==1) {
                if (b-a<8 || comma < -1 || comma>=b-a-8) return null
            } else if (comma!=-1 || type==2 && b-a<11 || type==3 && b-a<8) return null
            previous=b
        }
        return result
    }
}
