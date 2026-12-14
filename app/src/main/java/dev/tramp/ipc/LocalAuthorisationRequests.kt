package dev.tramp.ipc

import dev.tramp.core.*
import java.util.UUID

/** Local consent uses verified Android identities; no protocol credential or hardware lease.
 * The existing gate bounds requests, expires them and rate-limits denied identities.
 */
class LocalAuthorisationRequests(
    private val gate: AuthorisationGate,
    private val candidates: (Int) -> List<IpcAuthorization.CandidateClient>,
    private val isCurrent: (Int, String) -> Boolean,
    private val grant: (String) -> Unit,
    private val deny: (String) -> Unit,
    private val isDenied: (String) -> Boolean,
    private val serverId: () -> String,
    private val serverName: () -> String,
) {
    private class Pending { @Volatile var decided = false }
    private val requests = LinkedHashMap<String, Pending>()

    @Synchronized
    fun request(uid: Int) {
        requests.entries.removeAll { it.value.decided }
        for (candidate in candidates(uid)) {
            if (candidate.authorized || isDenied(candidate.key) || requests.containsKey(candidate.key)) continue
            val spec = AuthorisationRequestSpec(
                pendingId = "local-${UUID.randomUUID()}", clientName = candidate.label,
                clientHost = null, clientVersion = null, transport = TransportKind.LOCAL_IPC,
                transportIdentity = candidate.key, verificationCode = "", channelBinding = "",
                serverId = serverId(), serverName = serverName(), expiresInMs = 120_000,
            )
            val pending = Pending()
            requests[candidate.key] = pending
            try {
                gate.request(spec) { decision ->
                    // Never take the coordinator lock from a gate callback: expiry can run
                    // while the gate holds its own lock. Keep the record until persistence ends.
                    try {
                        if (isCurrent(uid, candidate.key)) {
                            when (decision) {
                                AuthorisationDecision.Approved -> grant(candidate.key)
                                AuthorisationDecision.Denied -> deny(candidate.key)
                                else -> Unit
                            }
                        }
                    } finally { pending.decided = true }
                }
            } catch (failure: Exception) {
                requests.remove(candidate.key)
                throw failure
            }
        }
    }
}
