package com.aidx.app

import java.io.IOException

/** Never concatenate bytes from unverified representations. */
internal class RangeRejected : IOException("Server range or representation changed")

/** Media3 1.11.2 ProgressiveMediaPeriod.buildDataSpec always requests ICY
 * metadata on initial progressive reads. This one exact internal header may
 * be preserved for known finite original media only; user/auth/custom headers
 * and responses carrying ICY metadata never enter the range optimizer. */
internal object ProgressiveRequestPolicy {
    const val ICY_HEADER="Icy-MetaData"
    const val ICY_VALUE="1"
    fun mayMarkOriginal(progressive:Boolean,drm:Boolean,customWishes:Boolean,hasMeter:Boolean):Boolean =
        progressive&&!drm&&!customWishes&&hasMeter
    fun exactOriginal(original:String?,request:String):Boolean = original!=null&&original==request
    fun permitted(trustedOriginal:Boolean, headers:Map<String,String>, privateAddress:Boolean, privateSession:Boolean):Boolean =
        trustedOriginal&&!privateAddress&&!privateSession&&
            (headers.isEmpty()||headers==mapOf(ICY_HEADER to ICY_VALUE))
    fun nonIcy(headers:Map<String,List<String>>):Boolean = headers.keys.none { it.startsWith("icy-",true) }
}

internal data class RangeIdentity(val total: Long, val etag: String) {
    companion object {
        private val syntax = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
        private fun single(headers: Map<String, List<String>>, key: String): String? =
            headers.entries.filter { it.key.equals(key, true) }.flatMap { it.value }.singleOrNull()
        private fun absent(headers: Map<String, List<String>>, key: String) =
            headers.keys.none { it.equals(key, true) }
        private fun strong(tag: String) = tag.length in 2..1024 && tag.first() == '"' &&
            tag.last() == '"' && tag.substring(1, tag.length - 1).all { it == '!' || it in '#'..'~' }
        fun inspect(code: Int, headers: Map<String, List<String>>, start: Long, length: Long): RangeIdentity? {
            if (code != 206 || start < 0 || length <= 0 || start > Long.MAX_VALUE - length || !ProgressiveRequestPolicy.nonIcy(headers)) return null
            val match = syntax.matchEntire(single(headers, "Content-Range") ?: return null) ?: return null
            val first = match.groupValues[1].toLongOrNull() ?: return null
            val last = match.groupValues[2].toLongOrNull() ?: return null
            val total = match.groupValues[3].toLongOrNull() ?: return null
            if (first != start || last != start + length - 1 || last >= total) return null
            val contentLength = single(headers, "Content-Length")?.toLongOrNull()
            if (contentLength != length || !absent(headers, "Transfer-Encoding")) return null
            if (!absent(headers, "Content-Encoding") && !single(headers, "Content-Encoding").equals("identity", true)) return null
            val etag = single(headers, "ETag")?.takeIf(::strong) ?: return null
            return RangeIdentity(total, etag)
        }
    }
}
