//! Streams a file over an already-connected TCP socket, encrypting each
//! chunk with ChaCha20-Poly1305 using a key that only ever traveled over the
//! Bluetooth control channel (see protocol.rs). Never loads the whole file
//! into memory.
//!
//! Nonce construction: nonce = [8-byte little-endian counter][3 zero bytes]
//! [1 direction byte]. The direction byte (0 or 1) keeps the uploader's and
//! downloader's frames in disjoint nonce spaces even though both sides use
//! the SAME symmetric key — without it, frame #0 from the sender and the
//! single ack frame from the receiver would reuse nonce 0 under the same
//! key, which breaks ChaCha20-Poly1305's security guarantees.

use anyhow::{anyhow, Result};
use chacha20poly1305::aead::{generic_array::GenericArray, Aead, KeyInit};
use chacha20poly1305::ChaCha20Poly1305;
use sha2::{Digest, Sha256};
use std::path::Path;
use std::time::Duration;
use tokio::fs::File;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch};

const CHUNK: usize = 64 * 1024;
/// A connection that has not produced an authenticated first frame within
/// this long is treated as a stray and dropped.
const FIRST_FRAME_TIMEOUT: Duration = Duration::from_secs(10);
/// Longest we wait for the next data frame once a transfer is running.
const FRAME_IDLE_TIMEOUT: Duration = Duration::from_secs(60);
const AEAD_TAG_LEN: usize = 16;
const DIR_UPLOADER: u8 = 1; // whoever is pushing file bytes
const DIR_DOWNLOADER: u8 = 0; // whoever sends the single ack frame

fn cipher_from_key(key: &[u8; 32]) -> ChaCha20Poly1305 {
    ChaCha20Poly1305::new(GenericArray::from_slice(key))
}

fn make_nonce(counter: u64, direction: u8) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[..8].copy_from_slice(&counter.to_le_bytes());
    n[11] = direction;
    n
}

async fn write_frame(
    stream: &mut TcpStream,
    cipher: &ChaCha20Poly1305,
    counter: &mut u64,
    direction: u8,
    plaintext: &[u8],
) -> Result<()> {
    let nonce_bytes = make_nonce(*counter, direction);
    *counter += 1;
    let nonce = GenericArray::from_slice(&nonce_bytes);
    let ct = cipher
        .encrypt(nonce, plaintext)
        .map_err(|_| anyhow!("encryption failed"))?;
    stream.write_all(&(ct.len() as u32).to_be_bytes()).await?;
    stream.write_all(&ct).await?;
    Ok(())
}

async fn read_frame(
    stream: &mut TcpStream,
    cipher: &ChaCha20Poly1305,
    counter: &mut u64,
    direction: u8,
) -> Result<Vec<u8>> {
    let mut len_buf = [0u8; 4];
    stream.read_exact(&mut len_buf).await?;
    let len = u32::from_be_bytes(len_buf) as usize;
    if !(AEAD_TAG_LEN..=CHUNK + AEAD_TAG_LEN).contains(&len) {
        return Err(anyhow!("invalid encrypted frame length: {len}"));
    }

    let mut buf = vec![0u8; len];
    stream.read_exact(&mut buf).await?;

    let nonce_bytes = make_nonce(*counter, direction);
    *counter += 1;
    let nonce = GenericArray::from_slice(&nonce_bytes);
    cipher
        .decrypt(nonce, buf.as_ref())
        .map_err(|_| anyhow!("decryption/authentication failed (wrong key or tampered data)"))
}

/// Push `path`'s contents to `stream`, then wait for the receiver's SHA-256
/// ack and confirm it matches what we actually sent.
pub async fn send_file(
    mut stream: TcpStream,
    key: [u8; 32],
    path: &Path,
    progress: mpsc::UnboundedSender<f64>,
    mut cancel: watch::Receiver<bool>,
) -> Result<()> {
    let cipher = cipher_from_key(&key);
    let mut out_ctr = 0u64;
    let mut in_ctr = 0u64;

    let mut file = File::open(path).await?;
    let size = file.metadata().await?.len().max(1);

    let mut hasher = Sha256::new();
    let mut sent: u64 = 0;
    let mut buf = vec![0u8; CHUNK];

    loop {
        if *cancel.borrow() {
            return Err(anyhow!("transfer cancelled"));
        }
        let n = tokio::select! {
            _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
            result = file.read(&mut buf) => result?,
        };
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        tokio::select! {
            _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
            result = write_frame(&mut stream, &cipher, &mut out_ctr, DIR_UPLOADER, &buf[..n]) => {
                result?;
            }
        }
        sent += n as u64;
        let _ = progress.send(sent as f64 / size as f64);
    }
    // Empty frame marks end-of-file.
    tokio::select! {
        _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
        result = write_frame(&mut stream, &cipher, &mut out_ctr, DIR_UPLOADER, b"") => {
            result?;
        }
    }

    let ack = tokio::select! {
        _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
        result = read_frame(&mut stream, &cipher, &mut in_ctr, DIR_DOWNLOADER) => result?,
    };
    let ack_hex = String::from_utf8_lossy(&ack).to_string();
    let our_hex = hex::encode(hasher.finalize());
    if !ack_hex.eq_ignore_ascii_case(&our_hex) {
        return Err(anyhow!(
            "integrity check failed: receiver computed {ack_hex}, sender computed {our_hex}"
        ));
    }
    Ok(())
}

/// Listen on `listener` until a peer connects AND proves it knows the session
/// key by sending a first frame that authenticates. Connections that fail
/// that test (port scanners, other hosts on the same network) are dropped and
/// listening continues, so a stray connection can never abort a transfer.
///
/// The authenticated stream is then received into `dest`, verified against
/// `expected_sha256`, and acknowledged with our own computed hash.
#[allow(clippy::too_many_arguments)]
pub async fn accept_and_receive_file(
    listener: TcpListener,
    key: [u8; 32],
    expected_size: u64,
    expected_sha256: &str,
    dest: &Path,
    progress: mpsc::UnboundedSender<f64>,
    mut cancel: watch::Receiver<bool>,
    accept_timeout: Duration,
) -> Result<()> {
    let cipher = cipher_from_key(&key);
    let deadline = tokio::time::Instant::now() + accept_timeout;

    let (stream, first_chunk, in_ctr) = loop {
        if *cancel.borrow() {
            return Err(anyhow!("transfer cancelled"));
        }
        let (mut stream, _peer) = tokio::select! {
            _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
            accepted = tokio::time::timeout_at(deadline, listener.accept()) => match accepted {
                Ok(result) => result?,
                Err(_) => return Err(anyhow!("timed out waiting for the phone to connect")),
            },
        };
        let _ = stream.set_nodelay(true);

        let mut ctr = 0u64;
        let first = tokio::select! {
            _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
            result = tokio::time::timeout(
                FIRST_FRAME_TIMEOUT,
                read_frame(&mut stream, &cipher, &mut ctr, DIR_UPLOADER),
            ) => result,
        };
        if let Ok(Ok(chunk)) = first {
            break (stream, chunk, ctr);
        }
        // Not authenticated: drop this connection and keep listening.
    };
    drop(listener);

    // Only now that a peer has proven it knows the key do we touch the disk.
    // Refuse to truncate an existing file in the destination directory.
    let file = tokio::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(dest)
        .await?;

    let result = receive_file_into(
        stream,
        key,
        expected_size,
        expected_sha256,
        file,
        progress,
        cancel,
        Some(first_chunk),
        in_ctr,
    )
    .await;

    // Do not leave a partial or hash-invalid download behind.
    if result.is_err() {
        let _ = tokio::fs::remove_file(dest).await;
    }

    result
}

#[allow(clippy::too_many_arguments)]
async fn receive_file_into(
    mut stream: TcpStream,
    key: [u8; 32],
    expected_size: u64,
    expected_sha256: &str,
    mut file: File,
    progress: mpsc::UnboundedSender<f64>,
    mut cancel: watch::Receiver<bool>,
    mut pending: Option<Vec<u8>>,
    mut in_ctr: u64,
) -> Result<()> {
    let cipher = cipher_from_key(&key);
    let mut out_ctr = 0u64;

    let mut hasher = Sha256::new();
    let mut received: u64 = 0;
    let size = expected_size.max(1);

    loop {
        if *cancel.borrow() {
            return Err(anyhow!("transfer cancelled"));
        }
        let chunk = match pending.take() {
            Some(chunk) => chunk,
            None => tokio::select! {
                _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
                result = tokio::time::timeout(
                    FRAME_IDLE_TIMEOUT,
                    read_frame(&mut stream, &cipher, &mut in_ctr, DIR_UPLOADER),
                ) => match result {
                    Ok(frame) => frame?,
                    Err(_) => return Err(anyhow!("timed out waiting for data from the phone")),
                },
            },
        };
        if chunk.is_empty() {
            break;
        }
        let chunk_size = u64::try_from(chunk.len())?;
        let next_received = received
            .checked_add(chunk_size)
            .ok_or_else(|| anyhow!("received file size overflow"))?;
        if next_received > expected_size {
            return Err(anyhow!(
                "received more data than expected: limit {expected_size} bytes"
            ));
        }

        hasher.update(&chunk);
        tokio::select! {
            _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
            result = file.write_all(&chunk) => result?,
        }
        received = next_received;
        let _ = progress.send(received as f64 / size as f64);
    }

    if received != expected_size {
        return Err(anyhow!(
            "received {received} bytes, expected {expected_size}"
        ));
    }
    file.flush().await?;

    let our_hex = hex::encode(hasher.finalize());
    tokio::select! {
        _ = cancel.changed() => return Err(anyhow!("transfer cancelled")),
        result = write_frame(
            &mut stream,
            &cipher,
            &mut out_ctr,
            DIR_DOWNLOADER,
            our_hex.as_bytes(),
        ) => {
            result?;
        }
    }

    if !our_hex.eq_ignore_ascii_case(expected_sha256) {
        return Err(anyhow!(
            "integrity check failed: expected {expected_sha256}, got {our_hex}"
        ));
    }
    Ok(())
}
