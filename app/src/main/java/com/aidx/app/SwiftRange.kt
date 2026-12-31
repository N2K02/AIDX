package com.aidx.app

import java.io.IOException

/** Never concatenate bytes from unverified representations. */
internal class RangeRejected : IOException("Server range or representation changed")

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
            if (code != 206 || start < 0 || length <= 0 || start > Long.MAX_VALUE - length) return null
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
