package com.bks.backend.account

import com.bks.backend.runBackendMigrations
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.lang.reflect.Proxy
import java.lang.reflect.InvocationTargetException

internal class JdbcAccountStoreContext(
    private val jdbcUrl: String,
    private val username: String,
    private val password: String
) {
    private val dataSource: HikariDataSource
    private class Transaction(val connection: Connection, var rollbackOnly: Boolean = false)
    private val transaction = ThreadLocal<Transaction>()

    init {
        runBackendMigrations(jdbcUrl, username, password)
        dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = this@JdbcAccountStoreContext.jdbcUrl
                this.username = this@JdbcAccountStoreContext.username
                this.password = this@JdbcAccountStoreContext.password
                maximumPoolSize = 10
                minimumIdle = 1
                poolName = "account-store"
            }
        )
    }

    @Suppress("SpreadOperator") // Reflection's varargs invocation is required by the Connection proxy.
    fun connection(): Connection {
        val active = transaction.get() ?: return dataSource.connection
        return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "close", "commit", "setAutoCommit" -> null
                "rollback" -> if (args.isNullOrEmpty()) { active.rollbackOnly = true; null } else {
                    active.connection.rollback(args[0] as java.sql.Savepoint); null
                }
                else -> try {
                    method.invoke(active.connection, *(args ?: emptyArray()))
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
        } as Connection
    }

    fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T {
        check(transaction.get() == null) { "Account transaction locks must be acquired together" }
        return dataSource.connection.use { connection ->
            connection.autoCommit = false
            val active = Transaction(connection)
            transaction.set(active)
            try {
                accountIds.distinct().sorted().forEach { lockAccount(connection, it) }
                val result = action()
                check(!active.rollbackOnly || result !is AccountResult.Success<*>) {
                    "A rolled back account transaction cannot report success"
                }
                if (active.rollbackOnly) connection.rollback() else connection.commit()
                result
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            } finally {
                transaction.remove()
            }
        }
    }

    private fun lockAccount(connection: Connection, accountId: Long) {
        connection.prepareStatement("SELECT account_id FROM accounts WHERE account_id = ? FOR UPDATE").use {
            it.setLong(1, accountId)
            it.executeQuery().use { rows -> while (rows.next()) Unit }
        }
    }
}
