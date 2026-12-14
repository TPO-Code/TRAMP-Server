package dev.tramp.service

import android.util.Log
import dev.tramp.core.IdentityCodec
import dev.tramp.core.IdentityPersistence
import dev.tramp.core.IdentityRecord
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Remembers hardware identities across service restarts, application updates and reboots.
 *
 * Only identity records are stored. Availability, handles, streams, leases, queued writes and
 * native ownership are runtime state and never appear in this file.
 *
 * Writes replace the document atomically (write a sibling temporary file, flush it to disk, then
 * rename it over the old one), so a crash cannot leave a truncated registry. A malformed or
 * incompatible document is discarded as an empty store with a diagnostic rather than partially
 * applied.
 */
class FileIdentityPersistence(
    private val file: File,
    private val log: (String) -> Unit = { message -> Log.w(TAG, message) },
) : IdentityPersistence {
    @Synchronized
    override fun load(): List<IdentityRecord> {
        if (!file.exists()) return emptyList()
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (e: Exception) {
            log("identity store ${file.name} could not be read: ${e.message}")
            return emptyList()
        }
        if (text.isBlank()) return emptyList()
        return IdentityCodec.decode(text) { reason -> log(reason) }
    }

    @Synchronized
    override fun save(records: List<IdentityRecord>) {
        val document = IdentityCodec.encode(records)
        val directory = file.parentFile ?: throw IllegalStateException("identity store has no directory")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("identity store directory could not be created")
        }
        val temporary = File(directory, "${file.name}.tmp")
        FileOutputStream(temporary).use { stream ->
            stream.write(document.toByteArray(StandardCharsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
        if (!temporary.renameTo(file)) {
            // Some filesystems refuse to rename over an existing file; replace explicitly.
            if (file.exists() && !file.delete()) {
                temporary.delete()
                throw IllegalStateException("identity store could not be replaced")
            }
            if (!temporary.renameTo(file)) {
                temporary.delete()
                throw IllegalStateException("identity store could not be replaced")
            }
        }
    }

    companion object {
        private const val TAG = "TrampIdentityStore"

        fun default(context: android.content.Context): FileIdentityPersistence =
            FileIdentityPersistence(File(context.filesDir, "device-identities.json"))
    }
}
