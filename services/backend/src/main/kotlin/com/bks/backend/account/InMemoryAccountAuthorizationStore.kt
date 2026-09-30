package com.bks.backend.account

internal class InMemoryAccountAuthorizationStore(
    state: InMemoryAccountState
) : InMemoryAccountStoreComponent(state), AccountAuthorizationStore {
    override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T = synchronized(state.lock) {
        val restores = listOf(
            snapshot(state.accounts), snapshot(state.passwordCredentials), snapshot(state.accountIdentifiers),
            snapshot(state.verificationCodes), snapshot(state.sessions), snapshot(state.devices),
            snapshot(state.wechatIdentities), snapshot(state.profiles), snapshot(state.oneTimeTickets),
            snapshot(state.authorizationVersions)
        )
        val logs = state.verificationSendLogs.toList()
        val nextId = state.nextAccountId
        try { action() } catch (error: Throwable) {
            restores.forEach { it() }
            state.verificationSendLogs.clear(); state.verificationSendLogs.addAll(logs)
            state.nextAccountId = nextId
            throw error
        }
    }

    override fun authorizationVersion(accountId: Long): Long? = synchronized(state.lock) {
        if (accounts.containsKey(accountId)) state.authorizationVersions[accountId] ?: 0L else null
    }

    override fun revokeSensitiveAuthorizations(accountId: Long) = synchronized(state.lock) {
        state.authorizationVersions[accountId] = (state.authorizationVersions[accountId] ?: 0L) + 1
        oneTimeTickets.entries.removeAll { it.value.usedAtMillis == null && (it.value.accountId == accountId || it.value.relatedAccountId == accountId) }
        Unit
    }
}

private fun <K, V> snapshot(map: MutableMap<K, V>): () -> Unit {
    val previous = map.toMap()
    return { map.clear(); map.putAll(previous) }
}
