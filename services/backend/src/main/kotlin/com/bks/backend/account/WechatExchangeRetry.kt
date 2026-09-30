package com.bks.backend.account

import com.bks.api.WechatExchangeResponseContract

internal class WechatExchangeRetry(
    private val store: AccountStore,
    private val sessionService: AccountSessionService
) {
    fun retry(
        identity: StoredWechatIdentity,
        currentSessionAccount: AccountToken?,
        bearerToken: String?,
        complete: (StoredWechatIdentity) -> AccountResult<WechatExchangeResponseContract>
    ): AccountResult<WechatExchangeResponseContract> {
        val unionid = identity.unionid
        val current = currentSessionAccount ?: return AccountResult.Failure(AccountError.WECHAT_AUTH_FAILED)
        val sourceVersion = store.authorizationVersion(identity.accountId)
        return store.withAccountTransaction(listOf(current.accountId, identity.accountId)) {
            val fresh = unionid?.let { store.findWechatIdentityByUnionid(it) }
                ?: store.findWechatIdentityByOpenid(identity.appId, identity.openid)
            if (fresh != identity || store.authorizationVersion(identity.accountId) != sourceVersion ||
                sessionService.verifiedAccount(bearerToken.orEmpty()) == null) {
                AccountResult.Failure(AccountError.WECHAT_AUTH_FAILED)
            } else {
                complete(fresh)
            }
        }
    }
}
