package com.bks.backend.account

import com.bks.api.WechatAuthResultContract
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class AccountSecurityBoundaryTest {
    @Test
    fun defaultProductionClockExpiresSessionWithoutTestClockAdvance() {
        val store = InMemoryAccountStore()
        val account = createAccount(store, "clockuser", "USERNAME")
        val service = AccountService(store = store)
        val deadline = System.currentTimeMillis() + 100
        store.createSession(StoredSession(hashToken("clock-token"), account.accountId, issuedAtMillis = 0, expiresAtMillis = deadline))
        assertTrue(service.verifyToken("clock-token") is AccountResult.Success)
        while (System.currentTimeMillis() <= deadline) Thread.sleep(5)
        assertEquals(AccountError.TOKEN_INVALID, service.verifyToken("clock-token").error)
        val clock = MutableClock(100)
        assertEquals(100L, clock.millis())
        clock.advanceBy(200)
        assertEquals(300L, clock.millis())
    }

    @Test
    fun delayedPasswordVerificationCannotRestoreOldSecretOrAuthenticateAfterReset() = forEachStore { store ->
        val source = createAccount(store, "source@example.test", "EMAIL")
        val old = requireNotNull(store.findPasswordCredentialByAccountId(source.accountId))
        reset(store, old)
        assertEquals(AccountError.LOGIN_FAILED, verifyPasswordWithLoginLockout(store, old, "Wrong123!", 0).error)
        assertEquals(AccountError.LOGIN_FAILED, verifyPasswordWithLoginLockout(store, old, OLD_PASSWORD, 0).error)
        val current = requireNotNull(store.findPasswordCredentialByAccountId(source.accountId))
        assertTrue(PasswordHash(current.passwordSalt, current.passwordHash).matches(NEW_PASSWORD))
        assertFalse(PasswordHash(current.passwordSalt, current.passwordHash).matches(OLD_PASSWORD))
        assertEquals(0, current.failedLoginCount)
        val service = AccountService(store = store, clock = MutableClock(0))
        assertTrue(service.loginIdentifier("source@example.test", NEW_PASSWORD) is AccountResult.Success)
        assertEquals(AccountError.LOGIN_FAILED, service.loginIdentifier("source@example.test", OLD_PASSWORD).error)
    }

    @Test
    fun resetSerializesWithSuccessfulLoginAndRevokesItsLastSession() = forEachStore { store ->
        val account = createAccount(store, "serialuser", "USERNAME")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val service = AccountService(store = store, clock = MutableClock(0), tokenGenerator = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                "old-login-token"
            })
            val login = executor.submit<AccountResult<AccountToken>> { service.loginIdentifier("serialuser", OLD_PASSWORD) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val credential = requireNotNull(store.findPasswordCredentialByAccountId(account.accountId))
            val resetting = executor.submit<AccountResult<AccountToken>> { reset(store, credential) }
            Thread.sleep(75)
            assertFalse(resetting.isDone)
            release.countDown()
            assertTrue(login.get(5, TimeUnit.SECONDS) is AccountResult.Success)
            assertTrue(resetting.get(5, TimeUnit.SECONDS) is AccountResult.Success)
            assertEquals(AccountError.TOKEN_INVALID, service.verifyToken("old-login-token").error)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun passwordAndOauthMergeAuthorizationsAreRevokedBySourceReset() = forEachStore { store ->
        val source = createAccount(store, "merge@example.test", "EMAIL")
        val target = createAccount(store, "mergetarget", "USERNAME", password = null)
        store.createSession(StoredSession(hashToken("target-token"), target.accountId, issuedAtMillis = 0))
        val service = AccountService(store = store, clock = MutableClock(0), wechatOAuthClient = FakeWechatOAuthClient(configured = true))
        val preview = (service.prepareMergeWithIdentifierPassword("target-token", "merge@example.test", OLD_PASSWORD) as AccountResult.Success).value
        store.upsertWechatIdentity(StoredWechatIdentity(source.accountId, "wx_fake_appid", "fake_openid", "fake_unionid", createdAtMillis = 0, updatedAtMillis = 0))
        val oauth = ((service.exchangeWechatCode("good_code", "target-token") as AccountResult.Success).value.result as WechatAuthResultContract.MergeRequired)
        reset(store, requireNotNull(store.findPasswordCredentialByAccountId(source.accountId)))
        assertEquals(AccountError.TICKET_EXPIRED, service.confirmMerge("target-token", preview.mergeTicket, "MERGE_ACCOUNT").error)
        assertEquals(AccountError.TICKET_EXPIRED, service.confirmMerge("target-token", oauth.mergeTicket, "MERGE_ACCOUNT").error)
        assertEquals(source.accountId, store.findAccountByIdentifier("EMAIL", "merge@example.test")?.accountId)
        val fresh = (service.prepareMergeWithIdentifierPassword("target-token", "merge@example.test", NEW_PASSWORD) as AccountResult.Success).value
        assertTrue(service.confirmMerge("target-token", fresh.mergeTicket, "MERGE_ACCOUNT") is AccountResult.Success)
        assertEquals(target.accountId, store.findAccountByIdentifier("EMAIL", "merge@example.test")?.accountId)
    }

    @Test
    fun oauthReadBeforeUnlinkCannotRecreateIdentityOrIssueSourceSession() = forEachStore { delegate ->
        val source = createAccount(delegate, "unlink@example.test", "EMAIL")
        delegate.upsertWechatIdentity(StoredWechatIdentity(source.accountId, "wx_fake_appid", "fake_openid", "fake_unionid", createdAtMillis = 0, updatedAtMillis = 0))
        var unlinkBeforeLock = true
        val store = object : AccountStore by delegate {
            override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T {
                if (unlinkBeforeLock) {
                    unlinkBeforeLock = false
                    delegate.unlinkWechatIdentity(source.accountId, null, "", "", null, 0) { "unlink-token" }
                }
                return delegate.withAccountTransaction(accountIds, action)
            }
        }
        val service = AccountService(store = store, clock = MutableClock(0), wechatOAuthClient = FakeWechatOAuthClient(configured = true))
        assertEquals(AccountError.WECHAT_AUTH_FAILED, service.exchangeWechatCode("good_code").error)
        assertNull(delegate.findWechatIdentityByAccountId(source.accountId))
        assertFalse(delegate.refreshWechatIdentity(StoredWechatIdentity(source.accountId, "wx_fake_appid", "fake_openid", createdAtMillis = 0, updatedAtMillis = 0)))
        assertTrue(service.verifyToken("unlink-token") is AccountResult.Success)
    }

    @Test
    fun registrationSessionFailureRollsBackAccountOnBothStores() = forEachStore { store ->
        val service = AccountService(store = store, tokenGenerator = { error("session failed") })
        assertTrue(runCatching { service.registerIdentifier("newuser", null, OLD_PASSWORD) }.isFailure)
        assertNull(store.findAccountByIdentifier("USERNAME", "newuser"))
        assertTrue(AccountService(store = store).registerIdentifier("newuser", null, OLD_PASSWORD) is AccountResult.Success)
    }

    @Test
    fun oauthExistingBindingCannotUpgradeItsProofAfterUnlinkAndReclaim() = forEachStore { delegate ->
        val source = createAccount(delegate, "oldowner", "USERNAME")
        val replacement = createAccount(delegate, "newowner", "USERNAME")
        val target = createAccount(delegate, "oauthtarget", "USERNAME")
        val identity = StoredWechatIdentity(source.accountId, "wx_fake_appid", "fake_openid", "fake_unionid", createdAtMillis = 0, updatedAtMillis = 0)
        delegate.upsertWechatIdentity(identity)
        delegate.createSession(StoredSession(hashToken("target-token"), target.accountId, issuedAtMillis = 0))
        var moveBeforeLock = true
        val store = object : AccountStore by delegate {
            override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T {
                if (moveBeforeLock) {
                    moveBeforeLock = false
                    assertTrue(delegate.unlinkWechatIdentity(source.accountId, null, "", "", null, 0) { "unlink-token" } is AccountResult.Success)
                    assertEquals(WechatIdentityClaimResult.Claimed, delegate.claimWechatIdentity(identity.copy(accountId = replacement.accountId, createdAtMillis = 1)))
                }
                return delegate.withAccountTransaction(accountIds, action)
            }
        }
        val service = AccountService(store = store, clock = MutableClock(0), wechatOAuthClient = FakeWechatOAuthClient(configured = true))
        assertEquals(AccountError.WECHAT_AUTH_FAILED, service.exchangeWechatCode("good_code", "target-token").error)
        assertEquals(replacement.accountId, delegate.findWechatIdentityByUnionid("fake_unionid")?.accountId)
        assertNull(delegate.findWechatIdentityByAccountId(target.accountId))
    }

    @Test
    fun oauthConcurrentProfileRefreshKeepsExistingBindingAndSignsIn() = forEachStore { delegate ->
        val source = createAccount(delegate, "profileowner", "USERNAME")
        val identity = StoredWechatIdentity(source.accountId, "wx_fake_appid", "fake_openid", "fake_unionid", createdAtMillis = 0, updatedAtMillis = 0)
        delegate.upsertWechatIdentity(identity)
        delegate.createSession(StoredSession(hashToken("source-token"), source.accountId, issuedAtMillis = 0))
        var refreshBeforeLock = true
        val store = object : AccountStore by delegate {
            override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T {
                if (refreshBeforeLock) {
                    refreshBeforeLock = false
                    assertTrue(delegate.refreshWechatIdentity(identity.copy(nickname = "concurrent profile", updatedAtMillis = 1)))
                }
                return delegate.withAccountTransaction(accountIds, action)
            }
        }
        val service = AccountService(store = store, clock = MutableClock(2), wechatOAuthClient = FakeWechatOAuthClient(configured = true))
        val response = service.exchangeWechatCode("good_code", "source-token") as AccountResult.Success
        assertTrue(response.value.result is WechatAuthResultContract.SignedIn)
        assertEquals(source.accountId, delegate.findWechatIdentityByUnionid("fake_unionid")?.accountId)
        assertTrue(service.verifyToken("source-token") is AccountResult.Success)
    }

    @Test
    fun oauthConcurrentClaimToCurrentAccountCompletesNormalSignIn() = forEachStore { delegate ->
        val current = createAccount(delegate, "claimowner", "USERNAME")
        delegate.createSession(StoredSession(hashToken("claim-token"), current.accountId, issuedAtMillis = 0))
        val identity = StoredWechatIdentity(current.accountId, "wx_fake_appid", "fake_openid", "fake_unionid", createdAtMillis = 0, updatedAtMillis = 0)
        var claimBeforeLock = true
        val store = object : AccountStore by delegate {
            override fun <T> withAccountTransaction(accountIds: List<Long>, action: () -> T): T {
                if (claimBeforeLock) {
                    claimBeforeLock = false
                    assertEquals(WechatIdentityClaimResult.Claimed, delegate.claimWechatIdentity(identity))
                }
                return delegate.withAccountTransaction(accountIds, action)
            }
        }
        val service = AccountService(store = store, clock = MutableClock(1), wechatOAuthClient = FakeWechatOAuthClient(configured = true))
        val result = service.exchangeWechatCode("good_code", "claim-token") as AccountResult.Success
        assertTrue(result.value.result is WechatAuthResultContract.SignedIn)
        assertEquals(current.accountId, delegate.findWechatIdentityByUnionid("fake_unionid")?.accountId)
        assertTrue(service.verifyToken("claim-token") is AccountResult.Success)
    }

    private fun forEachStore(test: (AccountStore) -> Unit) {
        test(InMemoryAccountStore())
        test(JdbcAccountStore("jdbc:h2:mem:boundary_${System.nanoTime()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"))
    }

    private fun createAccount(store: AccountStore, identifier: String, type: String, password: String? = OLD_PASSWORD): StoredAccount {
        val hash = password?.let(PasswordHash::create)
        return requireNotNull(store.createAccountWithIdentifier(type, identifier, identifier, hash?.salt, hash?.hash, true, 0))
    }

    private fun reset(store: AccountStore, credential: StoredPasswordCredential): AccountResult<AccountToken> {
        val hash = PasswordHash.create(NEW_PASSWORD)
        return store.resetPasswordAndRotateSession(credential.copy(passwordSalt = hash.salt, passwordHash = hash.hash),
            "EMAIL", "source@example.test", "RECOVERY", "", "", 0) { "reset-token" }
    }

    companion object {
        private const val OLD_PASSWORD = "OldPassword123!"
        private const val NEW_PASSWORD = "NewPassword456!"
    }
}
