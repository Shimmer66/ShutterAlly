package dev.aicamera.jvm

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.io.OutputStream
import java.nio.channels.Channels

internal object AtomicFiles {
    fun write(path: Path, bytes: ByteArray) {
        write(path) { it.write(bytes) }
    }
    /** The producer must finish validation before returning; failure never replaces the target. */
    fun write(path: Path, produce: (OutputStream) -> Unit) {
        withTemporaryFile(path) { temp ->
            FileChannel.open(temp,StandardOpenOption.WRITE).use { ch ->
                val output=Channels.newOutputStream(ch)
                produce(output)
                output.flush()
                ch.force(true)
            }
            // Fail rather than silently pretending a non-atomic fallback has the same guarantee.
            Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }
    }
    fun <T> withTemporaryFile(path: Path, action: (Path) -> T): T {
        Files.createDirectories(path.parent)
        val temp=Files.createTempFile(path.parent,".write-",".tmp")
        try {
            return action(temp)
        } finally { Files.deleteIfExists(temp) }
    }
}
private val hexDigits="0123456789abcdef".toCharArray()
internal fun digestHex(bytes: ByteArray): String {
    val text=CharArray(bytes.size*2)
    for(i in bytes.indices) {
        val value=bytes[i].toInt() and 255
        text[i*2]=hexDigits[value ushr 4]
        text[i*2+1]=hexDigits[value and 15]
    }
    return String(text)
}
fun sha256(bytes: ByteArray): String = digestHex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun sha256(path: Path): String = Files.newInputStream(path).use { input ->
    val digest=MessageDigest.getInstance("SHA-256")
    val buffer=ByteArray(64*1024)
    while(true) {
        val count=input.read(buffer)
        if(count<0) break
        if(count>0) digest.update(buffer,0,count)
    }
    digestHex(digest.digest())
}
