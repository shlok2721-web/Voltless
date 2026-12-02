use serde::{Deserialize, Serialize};

/// Where to reach a TCP listener: either the sender's existing network IP
/// (fast path) or an Android-hosted hotspot's IP (fallback path). Both ends
/// of this protocol speak the same JSON shape so a future Android app only
/// needs to implement this one struct + enum.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Endpoint {
    pub ip: Option<String>,
    pub port: u16,
}

/// Every message is one line of JSON, newline-terminated, sent over the
/// already-paired/bonded RFCOMM link (which BlueZ encrypts at the link layer
/// for bonded devices). `key` fields are per-transfer random AEAD keys that
/// only ever travel over this already-trusted channel, never over Wi-Fi.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum ControlMsg {
    /// "I have a file for you."
    SendOffer {
        session_id: String,
        filename: String,
        size: u64,
        sha256: String,
        /// Some(..) if the sender is already on a usable network (fast path).
        endpoint: Endpoint,
        key: [u8; 32],
    },
    Accept {
        session_id: String,
    },
    Reject {
        session_id: String,
        reason: String,
    },
    /// Sent by the receiver only when it could NOT reach `endpoint` directly
    /// and had to stand up a temporary hotspot instead (fallback path).
    HotspotInfo {
        session_id: String,
        ssid: String,
        password: String,
        endpoint: Endpoint,
    },
    /// "I want to pull a file from you" (Android -> Linux direction).
    ReceiveRequest {
        session_id: String,
    },
    ReceiveReady {
        session_id: String,
        endpoint: Endpoint,
        key: [u8; 32],
    },
    Cancel {
        session_id: String,
    },
    Done {
        session_id: String,
        ok: bool,
        message: String,
    },
}
