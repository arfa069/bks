package com.bks.view.settings

import com.bks.model.domain.settings.MAX_LOCAL_BACKUP_BYTES
import com.bks.model.domain.settings.isEncryptedLocalDataBackup
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private val backupReadActive = AtomicBoolean(false)

internal enum class BackupReadError { UNSUPPORTED_FORMAT, SIZE_LIMIT, TIMED_OUT }

internal class BackupReadException(val error: BackupReadError) : IllegalStateException(when (error) {
    BackupReadError.UNSUPPORTED_FORMAT -> "Unsupported backup format"
    BackupReadError.SIZE_LIMIT -> "Backup exceeds supported size"
    BackupReadError.TIMED_OUT -> "Backup provider timed out"
})

internal fun backupReadErrorMessage(error: Throwable): String = when ((error as? BackupReadException)?.error) {
    BackupReadError.UNSUPPORTED_FORMAT -> "所选文件不是受支持的加密备份"
    BackupReadError.SIZE_LIMIT -> "备份文件超过支持的 16 MiB 上限"
    BackupReadError.TIMED_OUT -> "备份文件读取超时，请重试或选择其他文件来源"
    null -> "备份文件读取失败"
}

internal suspend fun readEncryptedBackup(
    maxBytes: Int = MAX_LOCAL_BACKUP_BYTES,
    timeoutMillis: Long = 30_000,
    cancelOpen: () -> Unit = {},
    openStream: () -> InputStream
): String = withTimeoutOrNull(timeoutMillis) {
    check(backupReadActive.compareAndSet(false, true)) { "A backup read is already in progress" }
    suspendCancellableCoroutine { continuation ->
        val opened = AtomicReference<InputStream?>()
        CoroutineScope(Dispatchers.IO).launch {
            val result = runCatching {
                openStream().use { input ->
                    opened.set(input)
                    if (!continuation.isActive) throw kotlinx.coroutines.CancellationException()
                    val header = ByteArray("AUTO_ACCOUNTING_BACKUP_V5:".length)
                    var count = 0
                    while (count < header.size) {
                        val next = input.read()
                        checkBackupRead(next >= 0, BackupReadError.UNSUPPORTED_FORMAT)
                        header[count++] = next.toByte()
                    }
                    checkBackupRead(isEncryptedLocalDataBackup(header.toString(Charsets.US_ASCII)), BackupReadError.UNSUPPORTED_FORMAT)
                    checkBackupRead(count <= maxBytes, BackupReadError.SIZE_LIMIT)
                    val output = ByteArrayOutputStream()
                    output.write(header)
                    val buffer = ByteArray(8192)
                    while (continuation.isActive) {
                        val length = input.read(buffer, 0, minOf(buffer.size, maxBytes - count + 1))
                        if (length < 0) break
                        count += length
                        checkBackupRead(count <= maxBytes, BackupReadError.SIZE_LIMIT)
                        checkBackupRead((0 until length).all { buffer[it] >= 0 }, BackupReadError.UNSUPPORTED_FORMAT)
                        output.write(buffer, 0, length)
                    }
                    output.toString(Charsets.US_ASCII.name())
                }
            }
            opened.set(null)
            backupReadActive.set(false)
            if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
        }
        continuation.invokeOnCancellation {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { cancelOpen() }
                runCatching { opened.getAndSet(null)?.close() }
            }
        }
    }
} ?: throw BackupReadException(BackupReadError.TIMED_OUT)

private fun checkBackupRead(condition: Boolean, error: BackupReadError) {
    if (!condition) throw BackupReadException(error)
}
