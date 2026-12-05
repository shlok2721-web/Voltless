//! Who is running: the light background daemon, or the GUI.
//!
//! Only one process may own the Bluetooth profiles and the control port at a
//! time, so the two modes take turns:
//!
//!   * closing the GUI window re-executes the program as the daemon (see
//!     `daemon.rs`): no GTK, a few MB instead of ~150 MB;
//!   * starting the GUI while the daemon runs asks the daemon to exit first;
//!   * starting the daemon while the GUI runs just exits.
//!
//! They talk over a tiny Unix socket in `$XDG_RUNTIME_DIR`. One line in
//! (`hello gui` / `hello daemon`), one line back.

use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::PathBuf;
use std::time::Duration;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Role {
    Daemon,
    Gui,
}

impl Role {
    fn word(self) -> &'static str {
        match self {
            Role::Daemon => "daemon",
            Role::Gui => "gui",
        }
    }

    fn from_word(s: &str) -> Option<Self> {
        match s {
            "daemon" => Some(Role::Daemon),
            "gui" => Some(Role::Gui),
            _ => None,
        }
    }
}

/// Result of [`claim`].
#[derive(Debug, PartialEq, Eq)]
pub enum Claim {
    /// Nobody else is running (or the old daemon just left): carry on.
    Free,
    /// Another instance with this role keeps running.
    Running(Role),
}

pub fn socket_path() -> PathBuf {
    if let Some(dir) = std::env::var_os("XDG_RUNTIME_DIR") {
        return PathBuf::from(dir).join("airdrop-lan.sock");
    }
    let user = std::env::var("USER").unwrap_or_else(|_| "user".to_string());
    std::env::temp_dir().join(format!("airdrop-lan-{user}.sock"))
}

/// Asks a running instance what it is. A starting GUI makes a running daemon
/// leave (and waits until it has); every other combination just reports who
/// is there.
pub fn claim(me: Role) -> Claim {
    let path = socket_path();
    let Ok(mut stream) = UnixStream::connect(&path) else {
        return Claim::Free; // nobody there, or a stale socket file
    };
    let timeout = Some(Duration::from_secs(3));
    let _ = stream.set_read_timeout(timeout);
    let _ = stream.set_write_timeout(timeout);
    if writeln!(stream, "hello {}", me.word()).is_err() {
        return Claim::Free;
    }
    let mut line = String::new();
    {
        let mut reader = BufReader::new(&stream);
        if reader.read_line(&mut line).is_err() {
            return Claim::Free;
        }
    }
    match line.trim() {
        "bye" => {
            // The daemon is exiting. Wait for it to close the connection so
            // the Bluetooth profiles and the control port are free again.
            let _ = stream.set_read_timeout(Some(Duration::from_secs(8)));
            let mut sink = [0u8; 64];
            loop {
                match stream.read(&mut sink) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {}
                }
            }
            // Give the kernel a moment to release the listening ports.
            std::thread::sleep(Duration::from_millis(300));
            Claim::Free
        }
        other => match Role::from_word(other) {
            Some(role) => Claim::Running(role),
            None => Claim::Free,
        },
    }
}

/// Starts answering other instances' questions on a background thread.
/// Returns false when the socket could not be created (everything else keeps
/// working, you just lose the hand-over).
pub fn serve(me: Role) -> bool {
    let path = socket_path();
    let _ = std::fs::remove_file(&path);
    let Ok(listener) = UnixListener::bind(&path) else {
        return false;
    };
    let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));

    let spawned = std::thread::Builder::new()
        .name("instance".into())
        .stack_size(128 * 1024)
        .spawn(move || {
            for conn in listener.incoming() {
                let Ok(mut stream) = conn else { continue };
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let mut line = String::new();
                {
                    let mut reader = BufReader::new(&stream);
                    if reader.read_line(&mut line).is_err() {
                        continue;
                    }
                }
                let asker = line
                    .trim()
                    .strip_prefix("hello ")
                    .and_then(Role::from_word);
                match (me, asker) {
                    (Role::Daemon, Some(Role::Gui)) => {
                        // The GUI is starting: give way.
                        let _ = writeln!(stream, "bye");
                        let _ = stream.flush();
                        let _ = std::fs::remove_file(socket_path());
                        std::process::exit(0);
                    }
                    _ => {
                        let _ = writeln!(stream, "{}", me.word());
                    }
                }
            }
        })
        .is_ok();
    spawned
}

/// Removes the socket file (called right before handing over or exiting).
pub fn cleanup() {
    let _ = std::fs::remove_file(socket_path());
}

/// Replaces this process with the background daemon. Only returns if that
/// failed, with the reason.
pub fn exec_daemon() -> std::io::Error {
    use std::os::unix::process::CommandExt;

    let exe = match std::env::current_exe() {
        Ok(exe) => exe,
        Err(e) => return e,
    };
    cleanup();
    std::process::Command::new(exe).arg("--background").exec()
}
