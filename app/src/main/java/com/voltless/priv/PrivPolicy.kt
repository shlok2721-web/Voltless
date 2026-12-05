package com.voltless.priv

/**
 * Everything that decides what the privileged server will and won't do. Keeping it in one file
 * makes it auditable — this is the file to read before trusting a build of PrivServer.
 */
object PrivPolicy {
    /** Bump when IPrivService or PrivServiceImpl's behaviour changes incompatibly. */
    const val SERVER_VERSION = "voltless-priv-3-clipboard"

    /** authority of PrivProvider, the handoff point other apps and our own UI talk to. */
    fun providerAuthority(applicationId: String) = "$applicationId.priv"

    /** Action used for the one-shot explicit broadcast that hands the server's binder to the app. */
    const val ACTION_BINDER_HANDOFF = "com.voltless.priv.ACTION_BINDER_HANDOFF"
    const val EXTRA_BINDER = "binder"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_UID = "uid"

    /** PrivProvider method the server (shell/root only) uses to re-attach itself to the app process. */
    const val METHOD_ATTACH_SERVER = "attachServer"

    /** Exact strings accepted by IPrivService.exec(). Never pass a caller-built string through. */
    val EXEC_ALLOWLIST: Set<String> = setOf(
        "svc bluetooth enable",
        "svc bluetooth disable",
    )

    /** ServiceManager names transactRemote() is allowed to reach. Everything else is refused. */
    val SERVICE_ALLOWLIST: Set<String> = setOf(
        "wifi",
        "tethering",
        "bluetooth_manager",
    )

    /** How long a third-party call blocks waiting for the user to answer a consent prompt. */
    const val CONSENT_TIMEOUT_MS = 45_000L

    /** How long PrivProvider waits for PrivServerReceiver to have a live server binder. */
    const val ATTACH_TIMEOUT_MS = 8_000L
}

/** What a granted third-party app may call. Chosen by the user in ConsentActivity. */
enum class PrivScope(val id: String) {
    /** Read-only: getHotspotState, getHotspotConfig, getVersion, getUid. */
    READ_ONLY("read_only"),

    /** Everything READ_ONLY allows, plus setHotspot, exec and transactRemote. */
    FULL("full");

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: READ_ONLY
    }
}
