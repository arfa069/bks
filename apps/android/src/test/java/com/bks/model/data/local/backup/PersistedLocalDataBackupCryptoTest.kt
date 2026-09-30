package com.bks.model.data.local.backup

import com.bks.model.data.security.PassphraseAesGcm
import com.bks.model.data.local.database.LocalSettingsEntity
import com.bks.model.domain.settings.MAX_LOCAL_BACKUP_BYTES
import com.bks.view.settings.readEncryptedBackup
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PersistedLocalDataBackupCryptoTest {
    @Test
    fun supportedV2ThroughV5EncryptedBackupsPassBoundedReaderAndDecrypt() = runBlocking {
        val snapshot = PersistedLocalDataSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
        val expected = snapshot.copy(settings = LocalSettingsEntity(
            aiConsentGranted = false, enhancedContextGranted = false, activeLedgerId = "default-ledger",
            defaultFundingAccountSyncId = null, automaticBookkeepingEnabled = false
        ))
        val current = encryptPersistedLocalData(snapshot, "Password123!")
        assertEquals(expected, decryptPersistedLocalData(readEncryptedBackup { ByteArrayInputStream(current.toByteArray()) }, "Password123!"))
        val oldBytes = snapshot.toBytes()
        ByteBuffer.wrap(oldBytes).putInt(4, 4)
        val legacy = BACKUP_PREFIX_V4 + Base64.getEncoder().encodeToString(PassphraseAesGcm.encrypt(oldBytes, "Password123!".toCharArray()))
        assertEquals(expected, decryptPersistedLocalData(readEncryptedBackup { ByteArrayInputStream(legacy.toByteArray()) }, "Password123!"))
        (2..3).forEach { version ->
            val output = ByteArrayOutputStream()
            DataOutputStream(output).use { data ->
                data.writeInt(BACKUP_MAGIC)
                data.writeInt(version)
                repeat(6) { data.writeInt(0) }
                data.writeBoolean(false)
            }
            val text = "AUTO_ACCOUNTING_BACKUP_V$version:" + Base64.getEncoder().encodeToString(
                PassphraseAesGcm.encrypt(output.toByteArray(), "Password123!".toCharArray())
            )
            assertEquals(expected, decryptPersistedLocalData(readEncryptedBackup { ByteArrayInputStream(text.toByteArray()) }, "Password123!"))
        }
    }

    @Test
    fun directDecryptRejectsOversizedAndNonAsciiBeforeBase64Allocation() {
        assertThrows(IllegalArgumentException::class.java) {
            decryptPersistedLocalData(BACKUP_PREFIX_V5 + "A".repeat(MAX_LOCAL_BACKUP_BYTES), "Password123!")
        }
        assertThrows(IllegalArgumentException::class.java) {
            decryptPersistedLocalData(BACKUP_PREFIX_V5 + "\u0100", "Password123!")
        }
    }

    @Test
    fun exportFailsExplicitlyBeforeCreatingAnUnreadableBackup() {
        val snapshot = PersistedLocalDataSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null,
            listOf(com.bks.model.data.local.database.LedgerBookEntity("book", "x".repeat(MAX_LOCAL_BACKUP_BYTES), 0)))
        assertThrows(IllegalArgumentException::class.java) { encryptPersistedLocalData(snapshot, "Password123!") }
    }
}
