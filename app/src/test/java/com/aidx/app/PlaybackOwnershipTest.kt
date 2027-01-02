package com.aidx.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PlaybackOwnershipTest {
    @Test fun fastReopenRetiresOldBeforeNewAndLateStopCannotClearNew() {
        val gate=PlaybackOwnership<Any>()
        val old=Any();val oldSession=Any();val next=Any();val nextSession=Any()
        val calls=mutableListOf<String>()
        val id=gate.claim(old) {
            calls += "retire"
            assertSame(oldSession,gate.session)
            assertTrue(gate.release(old,oldSession))
        }
        assertNotNull(id);assertTrue(gate.publish(old,oldSession))
        val second=gate.claim(next) { assertTrue(gate.release(next,nextSession)) }
        assertNotNull(second);assertNotEquals(id,second)
        assertEquals(listOf("retire"),calls);assertNull(gate.session)
        assertTrue(gate.publish(next,nextSession))
        assertFalse(gate.release(old,oldSession))
        assertFalse(gate.publish(old,oldSession))
        assertFalse(gate.release(next,oldSession))
        assertSame(nextSession,gate.session)
        assertTrue(gate.release(next,nextSession));assertNull(gate.session)
    }

    @Test fun failedRetirementIsFailClosedAndEachRebuildGetsAUniqueId() {
        val gate=PlaybackOwnership<Any>()
        val owner=Any();val second=Any();val value=Any()
        val first=gate.claim(owner) { /* Simulated incomplete cleanup. */ }
        assertEquals(first,gate.claim(owner){error("must not run")})
        assertTrue(gate.publish(owner,value))
        assertNull(gate.claim(second){error("never published")})
        assertSame(value,gate.session)
        assertFalse(gate.publish(second,Any()))
        assertTrue(gate.release(owner,value))
        val ids=mutableSetOf(first)
        repeat(1000){
            val id=gate.claim(owner){error("no prior owner")}
            assertTrue(ids.add(id))
            assertTrue(gate.release(owner,null))
        }
    }

    @Test fun activePlayerOwnsTheMediaSessionAndLateServiceCleanupIsIdentityChecked() {
        fun src(name:String):String {
            val p="app/src/main/java/com/aidx/app/$name.kt"
            return listOf(File(p),File("../$p")).first{it.isFile}.readText()
        }
        val player=src("PlayerActivity")
        val start=player.substringAfter("private fun start()").substringBefore("private fun repeats()")
        assertTrue(start.indexOf("SessionHolder.ownership.claim") in 0 until start.indexOf("ExoPlayer.Builder"))
        assertTrue(start.contains(".setId(sessionId)"))
        assertTrue(start.contains("SessionHolder.ownership.publish(this, created)"))
        assertTrue(start.contains("isFinishing || isDestroyed"))
        val stop=player.substringAfter("private fun stop()").substringBefore("private fun moveToChip(")
        assertTrue(stop.contains("SessionHolder.ownership.release(this, oldSession)"))
        assertTrue(stop.contains("p.removeListener(listener)"))
        assertFalse(stop.contains("SessionHolder.session = null"))
        assertTrue(player.contains("EngineStats.listener === pipelineLog"))
        assertTrue(src("PlaybackService").contains("SessionHolder.session"))
    }
}
