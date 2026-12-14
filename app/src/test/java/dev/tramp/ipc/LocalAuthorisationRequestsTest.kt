package dev.tramp.ipc

import dev.tramp.core.*
import org.junit.Assert.*
import org.junit.Test

class LocalAuthorisationRequestsTest {
    private class Gate : AuthorisationGate {
        val entries = ArrayList<Entry>()
        class Entry(val spec: AuthorisationRequestSpec, val decision: (AuthorisationDecision) -> Unit) : AuthorisationHandle {
            var status = AuthorisationState.PENDING
            override fun cancel() { status = AuthorisationState.CANCELLED }
            override fun state() = status
            fun decide(value: AuthorisationDecision) {
                status = when (value) {
                    AuthorisationDecision.Approved -> AuthorisationState.APPROVED
                    AuthorisationDecision.Denied -> AuthorisationState.DENIED
                    AuthorisationDecision.Expired -> AuthorisationState.EXPIRED
                    else -> AuthorisationState.CANCELLED
                }
                decision(value)
            }
        }
        override fun request(spec: AuthorisationRequestSpec, decided: (AuthorisationDecision) -> Unit): AuthorisationHandle =
            Entry(spec, decided).also { entries += it }
    }
    private class Fixture {
        val gate = Gate()
        val granted = mutableSetOf<String>()
        val denied = mutableSetOf<String>()
        var current = true
        val candidate = IpcAuthorization.CandidateClient("example.app", "Verified app", "example.app:signer", false)
        val requests = LocalAuthorisationRequests(gate,
            { uid -> if (uid == 42) listOf(candidate.copy(authorized = candidate.key in granted)) else emptyList() },
            { uid, key -> current && uid == 42 && key == candidate.key }, { granted += it }, { denied += it }, { it in denied }, { "server" }, { "Phone" })
    }
    @Test fun unknownCallerCannotCreatePrompt() {
        val f = Fixture(); f.requests.request(99)
        assertTrue(f.gate.entries.isEmpty()); assertTrue(f.granted.isEmpty())
    }
    @Test fun retriesReuseOnePendingPromptWithoutGrantingAccess() {
        val f = Fixture(); repeat(20) { f.requests.request(42) }
        assertEquals(1, f.gate.entries.size); assertTrue(f.granted.isEmpty())
        val spec = f.gate.entries.single().spec
        assertEquals(TransportKind.LOCAL_IPC, spec.transport)
        assertEquals("example.app:signer", spec.transportIdentity)
        assertEquals("Verified app", spec.clientName)
        assertEquals(120_000L, spec.expiresInMs)
    }
    @Test fun explicitApprovalPersistsExactIdentityAndSubsequentRequestsDoNotPrompt() {
        val f = Fixture(); f.requests.request(42)
        f.gate.entries.single().decide(AuthorisationDecision.Approved)
        assertEquals(setOf(f.candidate.key), f.granted)
        f.requests.request(42)
        assertEquals(1, f.gate.entries.size)
    }
    @Test fun denyNeverGrantsAccess() {
        val f = Fixture(); f.requests.request(42)
        f.gate.entries.single().decide(AuthorisationDecision.Denied)
        assertTrue(f.granted.isEmpty())
        repeat(20) { f.requests.request(42) }
        assertEquals(1, f.gate.entries.size)
        assertTrue(f.candidate.key in f.denied)
    }
    @Test fun expiredAndCancelledRequestsNeverGrantAccessAndCanBeRequestedAgain() {
        for (decision in listOf(AuthorisationDecision.Expired, AuthorisationDecision.Cancelled)) {
            val f = Fixture(); f.requests.request(42)
            f.gate.entries.single().decide(decision)
            assertTrue(f.granted.isEmpty()); f.requests.request(42)
            assertEquals(2, f.gate.entries.size)
        }
    }
    @Test fun replacementPackageOrUidCannotInheritOutstandingApproval() {
        val f = Fixture(); f.requests.request(42); f.current = false
        f.gate.entries.single().decide(AuthorisationDecision.Approved)
        assertTrue(f.granted.isEmpty())
    }
    @Test fun retryBetweenDecisionAndPersistenceCannotCreateSecondPrompt() {
        val f = Fixture(); f.requests.request(42)
        f.gate.entries.single().status = AuthorisationState.APPROVED
        f.requests.request(42)
        assertEquals(1, f.gate.entries.size)
        f.gate.entries.single().decide(AuthorisationDecision.Approved)
        assertEquals(setOf(f.candidate.key), f.granted)
    }
    @Test fun revokedIdentityMustObtainFreshApproval() {
        val f = Fixture(); f.requests.request(42)
        f.gate.entries.single().decide(AuthorisationDecision.Approved)
        f.granted.clear(); f.requests.request(42)
        assertEquals(2, f.gate.entries.size); assertTrue(f.granted.isEmpty())
    }
}
