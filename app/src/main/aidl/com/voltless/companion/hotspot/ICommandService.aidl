package com.voltless.companion.hotspot;

/** Narrow bridge to commands executed as Shizuku's shell UID (same pattern as ConnectTimer). */
interface ICommandService {
    /** Returns "OK: ..." or "FAILED: ...". Verifies the real SoftAP state before reporting OK. */
    String setHotspot(boolean enabled);

    /** Returns JSON {"ssid","password","security"} or "FAILED: ...". */
    String getHotspotConfig();

    /** 0 = disabled, 1 = enabled, -1 = unknown. */
    int getHotspotState();
}
