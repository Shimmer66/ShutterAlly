package dev.aicamera.jvm

import dev.aicamera.core.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable private data class Envelope(val checksum: String, val payload: String)
/** Atomic snapshots and a lifetime OS lock: one writer process, no Android SDK. Not a power-loss guarantee. */
class FileStateStore(private val directory: Path): StateStore, AutoCloseable {
    private val json=Json { encodeDefaults=true }
    private val monitor=Any()
    private val identity: Path
    private val file=directory.resolve("state.json")
    private val marker=directory.resolve("initialized")
    private val lockChannel: FileChannel
    private val writerLock: java.nio.channels.FileLock
    private var closed=false
    companion object { private val openWriters=java.util.concurrent.ConcurrentHashMap.newKeySet<Path>() }
    init {
        Files.createDirectories(directory)
        identity=directory.toRealPath()
        check(openWriters.add(identity)) { "Media state already has a writer" }
        lockChannel=try { FileChannel.open(directory.resolve("writer.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE) }
            catch(t: Throwable) { openWriters.remove(identity);throw t }
        try {
            writerLock=lockChannel.tryLock() ?: error("Media state already has a writer")
            if (!Files.exists(file)) {
                check(!Files.exists(marker)) { "Initialized media state is missing; recovery required" }
                writeState(MediaSnapshot());AtomicFiles.write(marker,"1".toByteArray())
            }
            readState()
        } catch(t: Throwable) { lockChannel.close();openWriters.remove(identity);throw t }
    }
    private fun readEnvelope(): Envelope {
        val envelope=try { json.decodeFromString<Envelope>(Files.readString(file)) }
            catch(e: Exception) { throw IllegalStateException("Media state unreadable; refusing to reset or overwrite",e) }
        check(sha256(envelope.payload.toByteArray())==envelope.checksum) { "Media state checksum mismatch; recovery required" }
        return envelope
    }
    private fun decodeState(envelope: Envelope): MediaSnapshot =
        json.decodeFromString<MediaSnapshot>(envelope.payload).also { it.validate() }
    private fun readState(): MediaSnapshot = decodeState(readEnvelope())
    private fun writePayload(payload: String) {
        val envelope=Envelope(sha256(payload.toByteArray()),payload)
        AtomicFiles.write(file,json.encodeToString(envelope).toByteArray())
    }
    private fun writeState(state: MediaSnapshot) {
        state.validate();writePayload(json.encodeToString(state))
    }
    override fun read(): MediaSnapshot = synchronized(monitor) { check(!closed);readState() }
    override fun <T> transaction(change: (MediaSnapshot)->Pair<MediaSnapshot,T>): T = synchronized(monitor) {
        check(!closed)
        val before=readEnvelope()
        val (next,result)=change(decodeState(before))
        next.validate()
        val payload=json.encodeToString(next)
        // Compare serialized data, not object identity: callbacks may retain mutable collections.
        if(payload!=before.payload) writePayload(payload)
        result
    }
    override fun close() = synchronized(monitor) {
        if (!closed) { closed=true;try { writerLock.release() } finally { try { lockChannel.close() } finally { openWriters.remove(identity) } } };Unit
    }
}
