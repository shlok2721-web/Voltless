package com.voltless.priv;

/**
 * Exposed by the privileged background process (shell UID 2000, or root) that Voltless starts
 * once via "Setup privilege". This is the server-side contract — see PrivServiceImpl.
 *
 * This binder is never handed to a third-party app directly. Voltless's own PrivProvider wraps
 * it in a per-caller RestrictedPrivService that enforces the allow-list and can be revoked
 * instantly, so every method below should assume its caller is either Voltless itself or that
 * wrapper — never an arbitrary app.
 */
interface IPrivService {

    /** Server build identifier, so the client can detect a stale server after an app update. */
    String getVersion();

    /** The uid the server process is actually running as (2000 = shell, 0 = root). */
    int getUid();

    /** Returns "OK: ..." or "FAILED: ...". Verifies the real SoftAP state before reporting OK. */
    String setHotspot(boolean enabled);

    /** Returns JSON {"ssid","password","security"} or "FAILED: ...". */
    String getHotspotConfig();

    /** 0 = disabled, 1 = enabled, -1 = unknown. */
    int getHotspotState();

    /** Runs one of a small allow-list of radio commands (see PrivPolicy.EXEC_ALLOWLIST). */
    String exec(String command);

    /**
     * Generic pass-through to a system service obtained from ServiceManager by [serviceName],
     * restricted to PrivPolicy.SERVICE_ALLOWLIST. [data] and the return value are produced with
     * Parcel.marshall()/unmarshall(): plain value data survives the hop, but this cannot carry a
     * live Binder (e.g. a callback) embedded inside the parcel — use a named method above for
     * anything that needs one. Returns null on failure; check getLastError() for detail.
     */
    byte[] transactRemote(String serviceName, int code, in byte[] data, int flags);

    /** Human-readable detail for the most recent transactRemote() failure on this call's thread. */
    String getLastError();

    // ---- Shizuku compatibility layer (used only by Voltless's own UI) -------------------------

    /** JSON {"package","uid"} for a pending Shizuku permission request, or "" if unknown/expired. */
    String shizukuPendingInfo(String nonce);

    /** The user's answer to a pending Shizuku permission request. */
    void shizukuResolve(String nonce, boolean allowed, boolean onetime);

    /** JSON array of {"uid","packages","allowed","denied","connected"} for Shizuku client apps. */
    String shizukuListClients();

    /** Allow (true) or block (false) a Shizuku client uid for good. */
    void shizukuSetAllowed(int uid, boolean allowed);

    /** Forget the stored decision for a uid, so the app is asked again. */
    void shizukuForget(int uid);

    /** Push the Shizuku binder to every client app again. */
    void shizukuResendBinders();
}
