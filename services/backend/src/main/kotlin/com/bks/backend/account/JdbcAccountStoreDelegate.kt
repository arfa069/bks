package com.bks.backend.account

@Suppress("LongParameterList")
internal class JdbcAccountStoreDelegate private constructor(
    authorizationStore: JdbcAccountAuthorizationStore,
    lifecycleProfileStore: JdbcAccountLifecycleProfileStore,
    identifierStore: JdbcAccountIdentifierStore,
    verificationStore: JdbcAccountVerificationStore,
    sessionStore: JdbcAccountSessionStore,
    wechatStore: JdbcAccountWechatStore,
    transactionStore: JdbcAccountTransactionStore
) : AccountStore,
    AccountAuthorizationStore by authorizationStore,
    AccountLifecycleStore by lifecycleProfileStore,
    AccountIdentifierStore by identifierStore,
    AccountProfileStore by lifecycleProfileStore,
    AccountVerificationStore by verificationStore,
    AccountSessionStore by sessionStore,
    AccountWechatStore by wechatStore,
    AccountWechatTransactionStore by transactionStore {

    private constructor(context: JdbcAccountStoreContext) : this(
        authorizationStore = JdbcAccountAuthorizationStore(context),
        lifecycleProfileStore = JdbcAccountLifecycleProfileStore(context),
        identifierStore = JdbcAccountIdentifierStore(context),
        verificationStore = JdbcAccountVerificationStore(context),
        sessionStore = JdbcAccountSessionStore(context),
        wechatStore = JdbcAccountWechatStore(context),
        transactionStore = JdbcAccountTransactionStore(
            credentialTransactions = JdbcWechatCredentialTransactions(context),
            mergeTransaction = JdbcAccountMergeTransaction(context)
        )
    )

    constructor(jdbcUrl: String, username: String = "", password: String = "") : this(
        JdbcAccountStoreContext(jdbcUrl, username, password)
    )
}
