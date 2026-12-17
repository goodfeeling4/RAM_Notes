use crate::models::{now_ms, HotState};
use crate::storage::{get_meta, load_state, open_db, query_data_version, save_state, set_meta};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream, ToSocketAddrs, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

pub const DEFAULT_SYNC_PORT: u16 = 47474;

pub fn detect_local_ip() -> String {
    // Works even on an offline hotspot without internet by checking routing interface
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("192.168.43.1:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                let ip = addr.ip().to_string();
                if !ip.starts_with("127.") {
                    return ip;
                }
            }
        }
    }
    if let Ok(out) = std::process::Command::new("hostname").arg("-I").output() {
        if let Some(first) = String::from_utf8_lossy(&out.stdout).split_whitespace().next() {
            return first.to_string();
        }
    }
    "127.0.0.1".to_string()
}

pub struct SyncServerHandle {
    stop_flag: Arc<AtomicBool>,
}

impl SyncServerHandle {
    pub fn stop(&self) {
        self.stop_flag.store(true, Ordering::Relaxed);
    }
}

pub fn start_sync_server(
    port: u16,
    data_dir: PathBuf,
    on_merged: Arc<dyn Fn() + Send + Sync>,
) -> Result<SyncServerHandle, String> {
    let listener = TcpListener::bind(("0.0.0.0", port))
        .map_err(|e| format!("Failed to bind port {port}: {e}"))?;
    listener
        .set_nonblocking(true)
        .map_err(|e| format!("Failed to configure listener: {e}"))?;

    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_clone = stop_flag.clone();

    std::thread::spawn(move || {
        while !stop_clone.load(Ordering::Relaxed) {
            match listener.accept() {
                Ok((stream, _)) => {
                    let dir = data_dir.clone();
                    let cb = on_merged.clone();
                    std::thread::spawn(move || {
                        handle_client(stream, &dir, &*cb);
                    });
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(80));
                }
                Err(_) => break,
            }
        }
    });

    Ok(SyncServerHandle { stop_flag })
}

fn handle_client(mut stream: TcpStream, data_dir: &PathBuf, on_merged: &(dyn Fn() + Send + Sync)) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let mut reader = BufReader::new(match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    });

    let mut request_line = String::new();
    if reader.read_line(&mut request_line).is_err() {
        return;
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let path = parts[1];

    let mut content_length: usize = 0;
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line).is_err() || line.trim().is_empty() {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("Content-Length") {
                content_length = v.trim().parse().unwrap_or(0);
            }
        }
    }

    match (method, path) {
        ("GET", "/health") => {
            write_http_json(&mut stream, "200 OK", r#"{"ok":true,"app":"ram-notes"}"#);
        }
        ("GET", "/state") => {
            let local = load_state(data_dir);
            if let Ok(json) = serde_json::to_string(&local) {
                write_http_json(&mut stream, "200 OK", &json);
            }
        }
        ("POST", "/sync") => {
            if content_length == 0 || content_length > 8 * 1024 * 1024 {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid body size"}"#);
                return;
            }
            let mut body = vec![0u8; content_length];
            if reader.read_exact(&mut body).is_err() {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"incomplete body"}"#);
                return;
            }
            let Ok(remote) = serde_json::from_slice::<HotState>(&body) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid json"}"#);
                return;
            };
            let local = load_state(data_dir);
            let merged = local.merge_with(&remote, now_ms());
            if !merged.same_sync_content(&local) {
                if save_state(data_dir, &merged).is_err() {
                    write_http_json(&mut stream, "500 Internal Server Error", r#"{"error":"save failed"}"#);
                    return;
                }
                on_merged();
            }
            if let Ok(peer) = stream.peer_addr() {
                let ip = peer.ip().to_string();
                if !ip.starts_with("127.") {
                    set_meta(data_dir, "last_sync_peer", &format!("{ip}:{DEFAULT_SYNC_PORT}"));
                }
            }
            if let Ok(json) = serde_json::to_string(&merged) {
                write_http_json(&mut stream, "200 OK", &json);
            }
        }
        _ => {
            write_http_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#);
        }
    }
}

fn write_http_json(stream: &mut TcpStream, status: &str, body: &str) {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

pub fn sync_with_peer(peer_addr: &str, local: &HotState) -> Result<HotState, String> {
    let cleaned = peer_addr
        .trim()
        .trim_start_matches("http://")
        .trim_start_matches("https://")
        .trim_end_matches('/');
    let addr = if cleaned.contains(':') {
        cleaned.to_string()
    } else {
        format!("{cleaned}:{DEFAULT_SYNC_PORT}")
    };

    let sock_addr = addr
        .to_socket_addrs()
        .map_err(|e| format!("Invalid address {addr}: {e}"))?
        .next()
        .ok_or_else(|| format!("Could not resolve {addr}"))?;

    let mut stream = TcpStream::connect_timeout(&sock_addr, Duration::from_secs(3))
        .map_err(|e| format!("Could not connect to {addr}: {e}"))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let body = serde_json::to_string(local).map_err(|e| e.to_string())?;
    let req = format!(
        "POST /sync HTTP/1.1\r\nHost: {addr}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(req.as_bytes()).map_err(|e| e.to_string())?;
    stream.flush().map_err(|e| e.to_string())?;

    let mut raw = String::new();
    stream.read_to_string(&mut raw).map_err(|e| e.to_string())?;
    let Some((_, resp_body)) = raw.split_once("\r\n\r\n") else {
        return Err("Invalid HTTP response from peer".to_string());
    };
    let remote: HotState = serde_json::from_str(resp_body)
        .map_err(|e| format!("Failed to parse peer state: {e}"))?;
    Ok(local.merge_with(&remote, now_ms()))
}

pub fn is_local_daemon_running(port: u16) -> bool {
    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], port));
    TcpStream::connect_timeout(&addr, Duration::from_millis(120)).is_ok()
}

/// Headless background sync daemon (`ram-notes --daemon`):
/// - Listens on 0.0.0.0:47474 with 0% idle CPU.
/// - Watches ram_notes.db via PRAGMA data_version for GUI edits and pushes one-shot POST /sync.
pub fn run_daemon(data_dir: &Path) {
    let listener = match TcpListener::bind(("0.0.0.0", DEFAULT_SYNC_PORT)) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("ram-notes daemon: failed to bind {DEFAULT_SYNC_PORT}: {e}");
            std::process::exit(1);
        }
    };

    let skip_next_push = Arc::new(AtomicBool::new(false));

    // Watcher thread: detects writes from other processes (GUI) via PRAGMA data_version
    let watch_dir = data_dir.to_path_buf();
    let skip_watch = skip_next_push.clone();
    std::thread::spawn(move || {
        let Ok(conn) = open_db(&watch_dir) else {
            return;
        };
        let mut last_ver = query_data_version(&conn);
        loop {
            std::thread::sleep(Duration::from_millis(500));
            let ver = query_data_version(&conn);
            if ver != last_ver {
                last_ver = ver;
                if skip_watch.swap(false, Ordering::SeqCst) {
                    continue;
                }
                if let Some(peer) = get_meta(&watch_dir, "last_sync_peer") {
                    if !peer.trim().is_empty() {
                        let local = load_state(&watch_dir);
                        if let Ok(merged) = sync_with_peer(&peer, &local) {
                            if !merged.same_sync_content(&local) {
                                skip_watch.store(true, Ordering::SeqCst);
                                let _ = save_state(&watch_dir, &merged);
                            }
                        }
                    }
                }
            }
        }
    });

    for incoming in listener.incoming() {
        let Ok(stream) = incoming else { continue };
        let dir = data_dir.to_path_buf();
        let skip_flag = skip_next_push.clone();
        std::thread::spawn(move || {
            handle_client(stream, &dir, &move || {
                skip_flag.store(true, Ordering::SeqCst);
            });
        });
    }
}
