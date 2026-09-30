package com.bks.backend.account

internal fun passwordLoginState(current: StoredPasswordCredential, matched: Boolean, now: Long): StoredPasswordCredential {
    val failures = if (matched) 0 else current.failedLoginCount + 1
    return current.copy(
        failedLoginCount = failures,
        lockedUntilMillis = if (matched) 0 else if (failures >= MAX_LOGIN_FAILURES) now + LOGIN_LOCK_MILLIS else current.lockedUntilMillis,
        updatedAtMillis = now
    )
}

internal fun passwordLoginResult(updated: StoredPasswordCredential, matched: Boolean, now: Long): AccountResult<Unit> =
    when {
        updated.lockedUntilMillis > now -> AccountResult.Failure(AccountError.ACCOUNT_LOCKED)
        matched -> AccountResult.Success(Unit)
        else -> AccountResult.Failure(AccountError.LOGIN_FAILED)
    }

