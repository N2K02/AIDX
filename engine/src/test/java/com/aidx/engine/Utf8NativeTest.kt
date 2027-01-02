package com.aidx.engine

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class Utf8NativeTest {
    @Test fun actualNativeWhenAvailableOrManagedFallback() {
        val valid = Utf8Native.valid(byteArrayOf(65))
        if (System.getProperty("aidx.requireNativeUtf8")=="true") assertEquals(true,valid)
        if (valid == null) {
            assertNull(Utf8Native.valid(ByteArray(5_000_001)))
            return
        }
        val random=Random(432)
        val fixtures = mutableListOf(ByteArray(0), "🧪 café字".toByteArray(), byteArrayOf(-19,-96,-128))
        repeat(1000) { fixtures += random.nextBytes(random.nextInt(100)) }
        for (i in 32764..32770) {
            fixtures += ("A".repeat(i)+"🧪").toByteArray()
            fixtures += ("A".repeat(i)+"🧪").toByteArray().dropLast(1).toByteArray()
        }
        fixtures += ByteArray(5_000_000) { 65 }
        for (b in fixtures) {
            val expected=runCatching { Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)) }.isSuccess
            assertEquals(expected,Utf8Native.valid(b))
            assertEquals(if (!expected) Utf8Native.Kind.INVALID else if (b.all { it >= 0 }) Utf8Native.Kind.ASCII else Utf8Native.Kind.UNICODE, Utf8Native.classify(b))
        }
        assertNull(Utf8Native.valid(ByteArray(5_000_001)))
    }
}
