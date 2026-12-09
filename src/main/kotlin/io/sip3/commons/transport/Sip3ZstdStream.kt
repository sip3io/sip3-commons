package io.sip3.commons.transport

import com.github.luben.zstd.EndDirective
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import io.sip3.commons.PacketTypes
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * One continuous Zstd frame per TCP connection. FLUSH makes bytes available
 * without ending the frame or discarding its compression history.
 * All instances are confined to their owning connection/context.
 */
object Sip3ZstdStream {
    const val BATCH_BYTES = 64 * 1024
    const val WINDOW_LOG = 20
    const val RECORD_HEADER_BYTES = 4
    const val MAX_RECORD_BYTES = 0xFFFF

    class Compressor : AutoCloseable {
        private val context = ZstdCompressCtx().setLevel(1).setWindowLog(WINDOW_LOG)
        private val source = ByteBuffer.allocateDirect(BATCH_BYTES)
        private val target = ByteBuffer.allocateDirect(BATCH_BYTES)
        private val chunk = ByteArray(BATCH_BYTES)

        // The output belongs to this connection only; never queue it for replay.
        fun compress(bytes: ByteArray): ByteArray {
            require(bytes.isNotEmpty() && bytes.size <= BATCH_BYTES)
            source.clear()
            source.put(bytes)
            source.flip()
            val output = ByteArrayOutputStream(bytes.size)
            do {
                val before = source.position()
                target.clear()
                val done = context.compressDirectByteBufferStream(target, source, EndDirective.FLUSH)
                val count = target.position()
                target.flip()
                target.get(chunk, 0, count)
                output.write(chunk, 0, count)
                check(done || count > 0 || source.position() != before) { "Zstd compressor made no progress" }
                if (done) {
                    check(!source.hasRemaining()) { "Zstd flush did not consume its input" }
                    break
                }
            } while (true)
            return output.toByteArray()
        }

        // Connection teardown intentionally abandons the unfinished frame.
        // Every successful compress() has already flushed all its input.
        override fun close() = context.close()
    }

    class Decompressor : AutoCloseable {
        private val context = ZstdDecompressCtx().setLongMax(WINDOW_LOG)
        private val source = ByteBuffer.allocateDirect(BATCH_BYTES)
        private val target = ByteBuffer.allocateDirect(BATCH_BYTES)
        private val chunk = ByteArray(BATCH_BYTES)

        /**
         * Input boundaries are arbitrary. The callback must consume/copy bytes
         * synchronously; its backing array is reused.
         */
        fun accept(bytes: ByteArray, output: (ByteArray, Int) -> Unit) {
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(source.capacity(), bytes.size - offset)
                source.clear()
                source.put(bytes, offset, count)
                source.flip()
                offset += count
                do {
                    val before = source.position()
                    target.clear()
                    context.decompressDirectByteBufferStream(target, source)
                    val produced = target.position()
                    if (produced > 0) {
                        target.flip()
                        target.get(chunk, 0, produced)
                        output(chunk, produced)
                    }
                    if (before == source.position() && produced == 0) {
                        check(!source.hasRemaining()) { "Zstd decompressor made no progress" }
                        break
                    }
                    // Drain native output even when the last input byte was consumed.
                } while (source.hasRemaining() || produced == target.capacity())
            }
        }

        override fun close() = context.close()
    }

    /**
     * Reassembles existing SIP3 v2 inner records after decompression, including
     * a header split across TCP reads. No delimiter scanning or unbounded buffer.
     */
    class Records {
        private val record = ByteArray(MAX_RECORD_BYTES)
        private var position = 0
        private var length = 0

        val pendingBytes: Int get() = position

        fun accept(bytes: ByteArray, count: Int, output: (ByteArray) -> Unit) {
            require(count in 0..bytes.size)
            var offset = 0
            while (offset < count) {
                val expected = if (length == 0) RECORD_HEADER_BYTES else length
                val copy = minOf(expected - position, count - offset)
                bytes.copyInto(record, position, offset, offset + copy)
                position += copy
                offset += copy
                if (length == 0 && position == RECORD_HEADER_BYTES) {
                    require(record[0] == PacketTypes.SIP3 || record[0] == PacketTypes.RAW) { "Invalid SIP3 stream record type" }
                    require(record[1].toInt() == 1) { "Invalid SIP3 stream record version" }
                    length = ((record[2].toInt() and 0xFF) shl 8) or (record[3].toInt() and 0xFF)
                    require(length in RECORD_HEADER_BYTES..MAX_RECORD_BYTES) { "Invalid SIP3 stream record length: $length" }
                }
                if (length != 0 && position == length) {
                    val completed = record.copyOf(length)
                    position = 0
                    length = 0
                    output(completed)
                }
            }
        }
    }
}
