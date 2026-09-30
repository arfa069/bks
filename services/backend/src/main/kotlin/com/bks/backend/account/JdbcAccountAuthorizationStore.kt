package com.bks.backend.account

internal class JdbcAccountAuthorizationStore(
    private val context: JdbcAccountStoreContext
) : AccountAuthorizationStore {
    override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T =
        context.withAccountTransaction(accountIds, action)

    override fun authorizationVersion(accountId: Long): Long? = context.connection().use { connection ->
        connection.prepareStatement("SELECT authorization_version FROM accounts WHERE account_id = ?").use {
            it.setLong(1, accountId)
            it.executeQuery().use(::readVersion)
        }
    }

    private fun readVersion(rows: java.sql.ResultSet): Long? = if (rows.next()) rows.getLong(1) else null

    override fun revokeSensitiveAuthorizations(accountId: Long) = context.connection().use { connection ->
        connection.prepareStatement(
            "UPDATE accounts SET authorization_version = authorization_version + 1 WHERE account_id = ?"
        ).use { it.setLong(1, accountId); it.executeUpdate() }
        connection.prepareStatement(
            "DELETE FROM account_one_time_tickets WHERE (account_id = ? OR related_account_id = ?) AND used_at_millis IS NULL"
        ).use { it.setLong(1, accountId); it.setLong(2, accountId); it.executeUpdate() }
        Unit
    }
}
