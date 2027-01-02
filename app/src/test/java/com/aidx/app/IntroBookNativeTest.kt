package com.aidx.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class IntroBookNativeTest {
    @Test fun actualNativeWhenRequestedAndJniBoundary() {
        val result = IntroBookNative.lookup("k\t-2\t9", "k")
        if (System.getProperty("aidx.intro.native.required", "false").toBoolean()) assertNotNull(result)
        if (result == null) return // normal Android JVM-only suite has no host JNI library
        assertArrayEquals(longArrayOf(-2L,9L),result)
        val method=IntroBookNative::class.java.getDeclaredMethod("findNative",String::class.java,String::class.java)
        method.isAccessible=true
        fun call(book:String?,key:String?) = method.invoke(null,book,key) as LongArray?
        assertNull(call(null,"k"))
        assertNull(call("k\t1\t2",null))
        assertNull(call("x".repeat(131073),"k"))
        assertNull(call("k\t1\t2","k".repeat(4097)))
        assertArrayEquals(LongArray(0),call("k\tbad\t2\nk\t3\t4","k"))
        assertArrayEquals(LongArray(0),call("k\t1\t2","K"))
        assertNull(call("k\t١\t2","k"))
        assertArrayEquals(longArrayOf(Long.MIN_VALUE,Long.MAX_VALUE),call("k\t${Long.MIN_VALUE}\t${Long.MAX_VALUE}","k"))
    }

    @Test fun preservesFirstMatchingRowSignedBoundsAndUnicode() {
        val random=Random(817)
        val rows=listOf("k\t1\t2","k\t3\t4\t5","k\t-2\t+9","k\tbad\t2","k\t 1\t2",
            "k\t${Long.MIN_VALUE}\t${Long.MAX_VALUE}","k\t9223372036854775808\t2","k\t١\t2",
            "é\t0\t-1","\t7\t8","\ud800\t2\t3","x\t\t","x")
        val keys=listOf("k","K","é","É","\ud800","","missing","x")
        repeat(5000) {
            val book=buildString {
                repeat(random.nextInt(0,30)) {
                    append(rows.random(random));append(listOf("\r","\n","\r\n").random(random))
                }
            }
            val key=keys.random(random)
            assertEquals(IntroBook.find(book,key,false),IntroBook.find(book,key))
        }
        var book=""
        repeat(500){book=IntroBook.add(book,"k$it",if(it%2==0) 100L..200L else null)}
        assertEquals(400,book.lines().size)
        for(key in listOf("k0","k100","k101","k499","missing"))
            assertEquals(IntroBook.find(book,key,false),IntroBook.find(book,key))
    }
}
