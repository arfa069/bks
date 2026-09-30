package com.bks.view.settings

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EncryptedBackupReaderTest {
    @Test
    fun acceptsSupportedHeadersAndCountsActualBytesAtExactLimit() = runBlocking {
        (2..5).forEach { version ->
            val text = "AUTO_ACCOUNTING_BACKUP_V$version:".padEnd(64, 'A')
            val input = CountingInputStream(text.toByteArray())
            assertEquals(text, readEncryptedBackup(maxBytes = 64) { input })
            assertTrue(input.closed)
            val oversized = CountingInputStream((text + "A").toByteArray())
            assertEquals(BackupReadError.SIZE_LIMIT, (runCatching { readEncryptedBackup(maxBytes = 64) { oversized } }.exceptionOrNull() as BackupReadException).error)
            assertEquals(65, oversized.bytesRead)
            assertTrue(oversized.closed)
        }
    }

    @Test
    fun invalidUnendingStreamIsRejectedAfterHeaderAndClosed() = runBlocking {
        val input = object : InputStream() {
            var bytes = 0
            var closed = false
            override fun read(): Int { bytes++; return 'x'.code }
            override fun close() { closed = true }
        }
        assertEquals(BackupReadError.UNSUPPORTED_FORMAT, (runCatching { readEncryptedBackup { input } }.exceptionOrNull() as BackupReadException).error)
        assertEquals("AUTO_ACCOUNTING_BACKUP_V5:".length, input.bytes)
        assertTrue(input.closed)
    }

    @Test
    fun cancellingBlockedReadClosesUnderlyingStreamAndPropagatesCancellation() = runBlocking {
        val input = BlockingInputStream()
        val reading = async(Dispatchers.Default) { readEncryptedBackup { input } }
        assertTrue(input.blocked.await(5, TimeUnit.SECONDS))
        reading.cancel()
        assertTrue(runCatching { reading.await() }.exceptionOrNull() is CancellationException)
        assertTrue(input.closed.await(5, TimeUnit.SECONDS))
        assertTrue(input.completed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun ownTimeoutCancelsProviderOpenAndReportsRecoverableError() = runBlocking {
        val opened = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val failure = runCatching {
            readEncryptedBackup(timeoutMillis = 100, cancelOpen = { cancelled.countDown() }) {
                opened.countDown()
                check(cancelled.await(5, TimeUnit.SECONDS))
                ByteArrayInputStream(ByteArray(0))
            }
        }.exceptionOrNull()
        assertTrue(opened.await(5, TimeUnit.SECONDS))
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        assertTrue(failure is IllegalStateException)
        assertEquals("Backup provider timed out", failure?.message)
    }

    private class CountingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        var bytesRead = 0
        override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { if (it >= 0) bytesRead += it }
        override fun close() { closed = true; super.close() }
    }

    private class BlockingInputStream : InputStream() {
        private val header = ByteArrayInputStream("AUTO_ACCOUNTING_BACKUP_V5:".toByteArray())
        val blocked = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val completed = CountDownLatch(1)
        override fun read(): Int {
            val next = header.read()
            if (next >= 0) return next
            blocked.countDown()
            check(closed.await(5, TimeUnit.SECONDS))
            completed.countDown()
            return -1
        }
        override fun close() { closed.countDown() }
    }
}
