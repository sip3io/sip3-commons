package io.sip3.commons.transport

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class Sip3ZstdStreamTest {
    private fun record(payload: ByteArray): ByteArray =
        ByteBuffer.allocate(payload.size + 4).put(1.toByte()).put(1.toByte())
            .putShort((payload.size + 4).toShort()).put(payload).array()

    @Test
    fun `Continuous compression flushes each batch and preserves history across arbitrary reads`() {
        val records = Sip3ZstdStream.Records()
        val decoded = mutableListOf<ByteArray>()
        val data = Random(42).nextBytes(32000)
        val first = record(data)
        val second = record(data)
        Sip3ZstdStream.Compressor().use { compressor ->
            Sip3ZstdStream.Decompressor().use { decompressor ->
                val a = compressor.compress(first)
                val b = compressor.compress(second)
                fun feed(bytes: ByteArray) {
                    bytes.forEach { byte ->
                        decompressor.accept(byteArrayOf(byte)) { chunk, size ->
                            records.accept(chunk, size) { decoded.add(it) }
                        }
                    }
                }
                feed(a)
                assertEquals(1, decoded.size)
                assertArrayEquals(first, decoded[0])
                feed(b)
                assertEquals(2, decoded.size)
                assertArrayEquals(second, decoded[1])
                // Random data repeated in a later flush can only compress this
                // well if the previous batch's history was retained.
                org.junit.jupiter.api.Assertions.assertTrue(b.size < a.size / 4)
                assertEquals(0, records.pendingBytes)
            }
        }
    }

    @Test
    fun `Records span decompression chunks and multiple records share a chunk`() {
        val a = record(Random(7).nextBytes(65531))
        val b = record(byteArrayOf(13, 10, 13, 10, 51, 80, 73, 83, 13, 10, 13, 10))
        val raw = a + b
        val decoded = mutableListOf<ByteArray>()
        val records = Sip3ZstdStream.Records()
        Sip3ZstdStream.Compressor().use { compressor ->
            Sip3ZstdStream.Decompressor().use { decompressor ->
                val wire = compressor.compress(raw.copyOfRange(0, 3)) +
                    compressor.compress(raw.copyOfRange(3, 65536)) +
                    compressor.compress(raw.copyOfRange(65536, raw.size))
                decompressor.accept(wire) { bytes, size ->
                    records.accept(bytes, size) { decoded.add(it) }
                }
            }
        }
        assertEquals(2, decoded.size)
        assertArrayEquals(a, decoded[0])
        assertArrayEquals(b, decoded[1])
        assertEquals(0, records.pendingBytes)
    }

    @Test
    fun `New connection starts with new compression history`() {
        val input = record(Random(3).nextBytes(4096))
        repeat(2) {
            val decoded = mutableListOf<ByteArray>()
            val records = Sip3ZstdStream.Records()
            Sip3ZstdStream.Compressor().use { compressor ->
                Sip3ZstdStream.Decompressor().use { decompressor ->
                    decompressor.accept(compressor.compress(input)) { chunk, size ->
                        records.accept(chunk, size) { decoded.add(it) }
                    }
                }
            }
            assertEquals(1, decoded.size)
            assertArrayEquals(input, decoded.single())
        }
    }

    @Test
    fun `Invalid record header is rejected before allocating payload`() {
        assertThrows(IllegalArgumentException::class.java) {
            Sip3ZstdStream.Records().accept(byteArrayOf(1, 1, 0, 3), 4) {}
        }
    }
}
