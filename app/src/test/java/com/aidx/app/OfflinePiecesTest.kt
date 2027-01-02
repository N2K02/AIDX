package com.aidx.app

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.File

class OfflinePiecesTest {
    @Test fun completedPiecesSurviveReopenAndCorruptionIsRejected() {
        val root=Files.createTempDirectory("arne-resume").toFile()
        try {
            val key=OfflinePieces.identity("https://example.org/video.mp4","\"v1\"",OfflinePieces.PIECE+1L)
            val size=OfflinePieces.PIECE+1L
            val initial=OfflinePieces(root,key,size)
            val bytes=ByteArray(OfflinePieces.PIECE){7}
            initial.write(0,bytes)
            assertNull(initial.read(OfflinePieces.PIECE.toLong()))
            val reopened=OfflinePieces(root,key,size)
            assertArrayEquals(bytes,reopened.read(0))
            val piece=File(File(root,key),"0.part")
            java.io.RandomAccessFile(piece,"rw").use { it.seek(40);it.write(8) }
            assertNull(reopened.read(0))
            val changed=OfflinePieces.identity("https://example.org/video.mp4","\"v2\"",size)
            assertNotEquals(key,changed)
            OfflinePieces(root,changed,size)
            assertFalse(File(root,key).exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun tailMustBeExact() {
        val root=Files.createTempDirectory("arne-tail").toFile()
        try {
            val p=OfflinePieces(root,OfflinePieces.identity("x","v",3),3)
            assertEquals(3,p.length(0))
            try { p.write(0,byteArrayOf(1));fail("short piece") }catch(_:IllegalArgumentException){}
            p.write(0,byteArrayOf(1,2,3))
            assertArrayEquals(byteArrayOf(1,2,3),p.read(0))
        } finally { root.deleteRecursively() }
    }
}
