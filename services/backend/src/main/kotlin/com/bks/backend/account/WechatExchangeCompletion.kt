package com.bks.backend.account

import com.bks.api.AccountDeletionStatusContract
import com.bks.api.AccountSessionResponseContract
import com.bks.api.TICKET_VALIDITY_MILLIS
import com.bks.api.WechatAuthResultContract
import com.bks.api.WechatExchangeResponseContract
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class WechatClaimRace(val identity: StoredWechatIdentity) : RuntimeException()

internal class WechatExchangeCompletion(context: AccountServiceContext, private val sessionService: AccountSessionService) : AccountServiceComponent(context) {
    fun finishWechatExchange(
        tokenResp: WechatTokenResponse, userInfoResp: WechatUserInfoResponse?,
        bearerToken: String?, deviceId: String, ipAddress: String
    ): AccountResult<WechatExchangeResponseContract> {
        val unionid = tokenResp.unionid ?: userInfoResp?.unionid
        val nickname = userInfoResp?.nickname
        val avatarUrl = userInfoResp?.avatarUrl

        val existingIdentity = (unionid?.let { store.findWechatIdentityByUnionid(it) })
            ?: store.findWechatIdentityByOpenid(wechatOAuthClient.appId, tokenResp.openid)

        val currentSessionAccount = bearerToken?.takeIf { it.isNotBlank() }?.let { sessionService.verifiedAccount(it) }

        val existingVersion = existingIdentity?.let { store.authorizationVersion(it.accountId) }
        return try {
            store.withAccountTransaction(listOfNotNull(existingIdentity?.accountId, currentSessionAccount?.accountId)) {
                val freshIdentity = store.findOauthWechatIdentity(wechatOAuthClient.appId, tokenResp.openid, unionid)
                if (!store.isStableWechatIdentity(existingIdentity, freshIdentity, existingVersion)) {
                    return@withAccountTransaction AccountResult.Failure(AccountError.WECHAT_AUTH_FAILED)
                }
                if (currentSessionAccount != null && sessionService.verifiedAccount(bearerToken.orEmpty()) == null) {
                    return@withAccountTransaction AccountResult.Failure(AccountError.TOKEN_INVALID)
                }
                if (currentSessionAccount == null) {
                    return@withAccountTransaction exchangeWithoutVerifiedAccount(
                        existingIdentity = freshIdentity,
                        tokenResponse = tokenResp,
                        userInfoResponse = userInfoResp,
                        deviceId = deviceId,
                        ipAddress = ipAddress
                    )
                }
                val now = clock.millis()
                exchangeForVerifiedAccount(
                    candidateIdentity = StoredWechatIdentity(
                        accountId = currentSessionAccount.accountId,
                        appId = wechatOAuthClient.appId,
                        openid = tokenResp.openid,
                        unionid = unionid,
                        nickname = nickname,
                        avatarUrl = avatarUrl,
                        createdAtMillis = now,
                        updatedAtMillis = now
                    ),
                    existingIdentity = freshIdentity,
                    bearerToken = bearerToken,
                    deviceId = deviceId,
                    ipAddress = ipAddress
                )
            }
        } catch (race: WechatClaimRace) {
            WechatExchangeRetry(store, sessionService).retry(race.identity, currentSessionAccount, bearerToken) { fresh ->
                exchangeForVerifiedAccount(
                    candidateIdentity = fresh.copy(
                        accountId = requireNotNull(currentSessionAccount).accountId,
                        nickname = nickname, avatarUrl = avatarUrl, updatedAtMillis = clock.millis()
                    ),
                    existingIdentity = fresh,
                    bearerToken = bearerToken,
                    deviceId = deviceId,
                    ipAddress = ipAddress
                )
            }
        }
    }

    private fun exchangeForVerifiedAccount(
        candidateIdentity: StoredWechatIdentity,
        existingIdentity: StoredWechatIdentity?,
        bearerToken: String?,
        deviceId: String,
        ipAddress: String
    ): AccountResult<WechatExchangeResponseContract> {
        val currentAccountId = candidateIdentity.accountId
        val currentIdentity = store.findWechatIdentityByAccountId(currentAccountId)
        val matchesCurrentIdentity = currentIdentity?.matchesWechatIdentity(
            appId = wechatOAuthClient.appId,
            openid = candidateIdentity.openid,
            unionid = candidateIdentity.unionid
        ) ?: true
        if (!matchesCurrentIdentity) {
            return AccountResult.Failure(AccountError.WECHAT_ALREADY_LINKED)
        }

        val resolvedIdentity = existingIdentity ?: when (val claim = store.claimWechatIdentity(candidateIdentity)) {
            WechatIdentityClaimResult.Claimed -> candidateIdentity
            is WechatIdentityClaimResult.Conflict -> throw WechatClaimRace(claim.existingIdentity)
        }
        if (resolvedIdentity.accountId != currentAccountId) {
            return mergeRequiredResult(
                store = store,
                existingIdentity = resolvedIdentity,
                currentAccountId = currentAccountId,
                fallbackNickname = candidateIdentity.nickname,
                now = candidateIdentity.updatedAtMillis
            )
        }
        if (!resolvedIdentity.matchesWechatIdentity(wechatOAuthClient.appId, candidateIdentity.openid, candidateIdentity.unionid)) {
            return AccountResult.Failure(AccountError.WECHAT_ALREADY_LINKED)
        }

        val updatedNickname = candidateIdentity.nickname ?: resolvedIdentity.nickname
        val updatedAvatarUrl = candidateIdentity.avatarUrl ?: resolvedIdentity.avatarUrl
        val refreshed = store.refreshWechatIdentity(
            resolvedIdentity.copy(
                nickname = updatedNickname,
                avatarUrl = updatedAvatarUrl,
                updatedAtMillis = candidateIdentity.updatedAtMillis
            )
        )
        if (!refreshed) return AccountResult.Failure(AccountError.WECHAT_AUTH_FAILED)
        sessionService.registerDevice(currentAccountId, deviceId, ipAddress, candidateIdentity.updatedAtMillis)
        val phone = sessionService.phoneIdentifier(currentAccountId)
        val account = store.findAccount(currentAccountId)
        val deletionStatus = account?.deletionRequestedAtMillis?.let { account.deletionStatus(phone, it) }
        val sessionContract = AccountSessionResponseContract(
            accountId = currentAccountId,
            accountUuid = account?.publicId,
            primaryIdentifier = sessionService.primaryIdentifierForAccount(currentAccountId),
            identifiers = sessionService.identifierContracts(currentAccountId),
            token = bearerToken,
            wechatLinked = true,
            nickname = updatedNickname,
            avatarUrl = updatedAvatarUrl,
            deletionStatus = deletionStatus?.toSessionContract() ?: AccountDeletionStatusContract()
        )
        return signedInWechatResult(sessionContract)
    }

    private fun exchangeWithoutVerifiedAccount(
        existingIdentity: StoredWechatIdentity?,
        tokenResponse: WechatTokenResponse,
        userInfoResponse: WechatUserInfoResponse?,
        deviceId: String,
        ipAddress: String
    ): AccountResult<WechatExchangeResponseContract> {
        val now = clock.millis()
        if (existingIdentity != null) {
            val identity = existingIdentity.copy(
                nickname = userInfoResponse?.nickname ?: existingIdentity.nickname,
                avatarUrl = userInfoResponse?.avatarUrl ?: existingIdentity.avatarUrl,
                updatedAtMillis = now
            )
            if (!store.refreshWechatIdentity(identity)) return AccountResult.Failure(AccountError.WECHAT_AUTH_FAILED)
            sessionService.registerDevice(identity.accountId, deviceId, ipAddress, now)
            val phone = sessionService.phoneIdentifier(identity.accountId)
            val sessionResult = sessionService.issueSession(
                accountId = identity.accountId,
                phone = phone,
                deviceId = deviceId,
                now = now
            )
            val sessionToken = when (sessionResult) {
                is AccountResult.Success -> sessionResult.value
                is AccountResult.Failure -> return sessionResult
            }
            val sessionContract = AccountSessionResponseContract(
                accountId = sessionToken.accountId,
                accountUuid = sessionToken.accountUuid,
                primaryIdentifier = sessionToken.primaryIdentifier,
                identifiers = sessionToken.identifiers,
                token = sessionToken.token,
                wechatLinked = true,
                nickname = identity.nickname,
                avatarUrl = identity.avatarUrl,
                deletionStatus = sessionToken.deletionStatus?.toSessionContract() ?: AccountDeletionStatusContract()
            )
            return signedInWechatResult(sessionContract)
        }

        val wechatTicketPlain = secureToken()
        val wechatTicketHash = hashToken(wechatTicketPlain)
        val ticketExpiresAt = now + TICKET_VALIDITY_MILLIS
        val unionid = tokenResponse.unionid ?: userInfoResponse?.unionid
        val nickname = userInfoResponse?.nickname
        val avatarUrl = userInfoResponse?.avatarUrl
        val payload = buildJsonObject {
            put("appId", wechatOAuthClient.appId)
            put("openid", tokenResponse.openid)
            if (unionid != null) put("unionid", unionid) else put("unionid", JsonNull)
            if (nickname != null) put("nickname", nickname) else put("nickname", JsonNull)
            if (avatarUrl != null) put("avatarUrl", avatarUrl) else put("avatarUrl", JsonNull)
        }.toString()
        store.createOneTimeTicket(
            StoredOneTimeTicket(
                ticketHash = wechatTicketHash,
                ticketType = "WECHAT_AUTH",
                payloadJson = payload,
                expiresAtMillis = ticketExpiresAt
            )
        )
        return AccountResult.Success(
            WechatExchangeResponseContract(
                result = WechatAuthResultContract.RegistrationRequired(
                    wechatTicket = wechatTicketPlain,
                    nickname = nickname,
                    avatarUrl = avatarUrl,
                    ticketExpiresAtMillis = ticketExpiresAt
                )
            )
        )
    }
}

private fun AccountStore.findOauthWechatIdentity(appId: String, openid: String, unionid: String?): StoredWechatIdentity? =
    unionid?.let { findWechatIdentityByUnionid(it) } ?: findWechatIdentityByOpenid(appId, openid)

private fun AccountStore.isStableWechatIdentity(existing: StoredWechatIdentity?, fresh: StoredWechatIdentity?, version: Long?): Boolean {
    if (existing == null) {
        if (fresh != null) throw WechatClaimRace(fresh)
        return true
    }
    if (fresh == null) return false
    val stableIdentity = existing.copy(nickname = fresh.nickname, avatarUrl = fresh.avatarUrl, updatedAtMillis = fresh.updatedAtMillis)
    return fresh == stableIdentity && authorizationVersion(existing.accountId) == version
}
