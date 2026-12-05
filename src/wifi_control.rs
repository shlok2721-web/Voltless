//! The Wi-Fi control channel's transport: a plain TCP connection carrying
//! the exact same newline-delimited JSON `ControlMsg` stream the Bluetooth
//! RFCOMM link in `bluetooth.rs` carries.
//!
//! This module only opens/accepts the TCP connection. Authentication (the
//! `Hello`/`HelloAck` exchange comparing persistent device IDs from
//! `identity.rs`) lives in `controller.rs`'s `client_handshake` /
//! `server_handshake`, so it applies uniformly to *both* transports: a bare
//! TCP socket proves nothing about who is on the other end the way BlueZ
//! pairing/bonding does, but running the same handshake over Bluetooth too
//! means both sides learn each other's device ID exactly once, regardless
//! of which transport happens to connect first.

use anyhow::{anyhow, Context, Result};
use std::net::{IpAddr, SocketAddr};
use std::time::Duration;
use tokio::net::{TcpListener, TcpStream};

/// Fixed local port for the Wi-Fi control channel. Separate from
/// `controller::TRANSFER_PORT` (file bytes) and from Android's identical
/// constant in `wifi/WifiControlManager.kt` -- keep all three in lock-step.
pub const CONTROL_PORT: u16 = 51118;

/// How long a single TCP connect attempt may take. Short, because by the
/// time we dial we have already confirmed (via mDNS) that the peer is
/// present on the network -- a slow connect past this means something is
/// wrong, not just "still associating".
const CONNECT_TIMEOUT: Duration = Duration::from_secs(4);

/// Listens for incoming Wi-Fi control connections. One accept loop serves
/// the whole app lifetime, exactly like `BtControl::accept_incoming`.
pub struct WifiListener {
    listener: TcpListener,
}

impl WifiListener {
    pub async fn bind() -> Result<Self> {
        let listener = TcpListener::bind(("0.0.0.0", CONTROL_PORT))
            .await
            .with_context(|| format!("failed to listen on 0.0.0.0:{CONTROL_PORT}"))?;
        Ok(Self { listener })
    }

    /// Accepts one incoming TCP connection. The caller (`controller.rs`)
    /// still has to run `server_handshake` on it before trusting it.
    pub async fn accept(&self) -> Result<(TcpStream, SocketAddr)> {
        let (stream, peer_addr) = self
            .listener
            .accept()
            .await
            .context("Wi-Fi control listener failed")?;
        let _ = stream.set_nodelay(true);
        enable_keepalive(&stream);
        Ok((stream, peer_addr))
    }
}

/// Dials `addr`. The caller still has to run `client_handshake` on the
/// result before trusting it.
pub async fn connect(addr: SocketAddr) -> Result<TcpStream> {
    let stream = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(addr))
        .await
        .map_err(|_| anyhow!("timed out connecting to {addr}"))?
        .with_context(|| format!("failed to connect to {addr}"))?;
    let _ = stream.set_nodelay(true);
    enable_keepalive(&stream);
    Ok(stream)
}

/// Turns on TCP keepalive: the first probe after 25 s idle, then every 10 s,
/// dropped after 3 misses (~55 s). Without it an idle control link whose peer
/// vanished stays "up" until the next write fails with `Connection timed out
/// (os error 110)`. `TCP_USER_TIMEOUT` bounds the same thing for unacked data.
pub fn enable_keepalive(stream: &TcpStream) {
    let sock = socket2::SockRef::from(stream);
    let ka = socket2::TcpKeepalive::new()
        .with_time(Duration::from_secs(25))
        .with_interval(Duration::from_secs(10))
        .with_retries(3);
    let _ = sock.set_tcp_keepalive(&ka);
    let _ = sock.set_tcp_user_timeout(Some(Duration::from_secs(45)));
}

/// Builds one `SocketAddr` per advertised address for a discovered peer, in
/// no particular order -- callers try them and take the first that works.
pub fn candidate_addrs(addrs: &[IpAddr], port: u16) -> Vec<SocketAddr> {
    addrs.iter().map(|ip| SocketAddr::new(*ip, port)).collect()
}
