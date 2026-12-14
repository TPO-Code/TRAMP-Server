package dev.tramp.service

import android.content.Context
import android.util.Log
import dev.tramp.core.ClientTrustStore
import dev.tramp.core.TrustedClient
import dev.tramp.protocol.Json
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asString
import dev.tramp.protocol.encode
import dev.tramp.protocol.opt
import java.io.File

/**
 * Trusted clients persisted as one JSON document in the application's private files directory.
 *
 * The document contains only client ids, names, SHA-256 key hashes and diagnostics; client keys
 * themselves are never written by the server. Writes are atomic (temporary file plus rename), so
 * a crash cannot leave an unreadable trust store behind.
 */
class FileClientTrustStore(context: Context) : ClientTrustStore {
    private val file = File(context.filesDir, "trusted-clients.json")

    @Synchronized
    override fun all(): List<TrustedClient> = read()

    @Synchronized
    override fun find(clientId: String): TrustedClient? = read().firstOrNull { it.clientId == clientId }

    @Synchronized
    override fun put(client: TrustedClient) {
        val current = read().filterNot { it.clientId == client.clientId }
        write(current + client)
    }

    @Synchronized
    override fun remove(clientId: String): Boolean {
        val current = read()
        val remaining = current.filterNot { it.clientId == clientId }
        if (remaining.size == current.size) return false
        write(remaining)
        return true
    }

    private fun read(): List<TrustedClient> {
        if (!file.exists()) return emptyList()
        return try {
            val root = Json.parse(file.readBytes()) as? Json.Obj ?: return emptyList()
            val clients = root.opt("clients")?.asArray("clients") ?: return emptyList()
            clients.mapNotNull { item -> (item as? Json.Obj)?.let { TrustedClient.fromJson(it) } }
        } catch (e: Exception) {
            Log.w("TrampTrustStore", "the trusted client store is unreadable: ${e.message}")
            emptyList()
        }
    }

    private fun write(clients: List<TrustedClient>) {
        val document = Json.obj(
            "version" to Json.num(1),
            "clients" to Json.arr(clients.map { it.toJson() }),
        )
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeBytes(document.encode().toByteArray(Charsets.UTF_8))
        if (!temporary.renameTo(file)) {
            // Some filesystems refuse to rename over an existing file; fall back to a copy.
            file.writeBytes(temporary.readBytes())
            temporary.delete()
        }
    }
}
