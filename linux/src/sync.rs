use crate::crypto::{
    compute_device_id, decrypt_aes_gcm, encrypt_aes_gcm, hkdf_derive_b64, random_hex_16,
    verify_signature, DeviceIdentity, NonceCache, MAX_CLOCK_SKEW_MS,
};
use crate::models::{now_ms, HotState};
use crate::storage::{
    check_and_record_nonce_db, delete_meta, disk_md_fingerprint, get_meta, get_trusted_peer_keys,
    list_trusted_peers, load_state, open_db, query_data_version, save_state, set_meta,
    upsert_trusted_peer, TrustedPeer,
};
use crate::wallpaper::WallpaperController;
use base64::engine::general_purpose::STANDARD as B64_STD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::{BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, ToSocketAddrs, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

pub const DEFAULT_SYNC_PORT: u16 = 47474;
pub const PAIRING_TTL_MS: i64 = 2 * 60 * 1000;
const MAX_PAIR_BODY_BYTES: usize = 64 * 1024;
const MAX_SYNC_BODY_BYTES: usize = 8 * 1024 * 1024;
const MAX_HEADER_LINE_BYTES: usize = 8 * 1024;
const MAX_HEADER_COUNT: usize = 64;
const MAX_ACTIVE_SYNC_CONNS: usize = 16;

fn client_nonce_cache() -> &'static NonceCache {
    static CACHE: OnceLock<NonceCache> = OnceLock::new();
    CACHE.get_or_init(NonceCache::new)
}

struct ConnSlot(Arc<AtomicUsize>);
impl Drop for ConnSlot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_conn_slot(counter: &Arc<AtomicUsize>) -> Option<ConnSlot> {
    loop {
        let cur = counter.load(Ordering::Acquire);
        if cur >= MAX_ACTIVE_SYNC_CONNS {
            return None;
        }
        if counter
            .compare_exchange(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            return Some(ConnSlot(counter.clone()));
        }
    }
}

fn read_bounded_line(
    reader: &mut BufReader<TcpStream>,
    max_len: usize,
    deadline: Instant,
) -> Option<String> {
    let mut raw = Vec::new();
    let mut byte = [0u8; 1];
    loop {
        if Instant::now() > deadline {
            return None;
        }
        match reader.read(&mut byte) {
            Ok(0) => {
                return if raw.is_empty() {
                    None
                } else {
                    Some(String::from_utf8_lossy(&raw).into_owned())
                };
            }
            Ok(_) => {
                if byte[0] == b'\n' {
                    if raw.last() == Some(&b'\r') {
                        raw.pop();
                    }
                    return Some(String::from_utf8_lossy(&raw).into_owned());
                }
                if raw.len() >= max_len {
                    return None;
                }
                raw.push(byte[0]);
            }
            Err(_) => return None,
        }
    }
}

fn read_exact_bounded(reader: &mut impl Read, count: usize, deadline: Instant) -> Option<Vec<u8>> {
    let mut buf = vec![0u8; count];
    let mut offset = 0usize;
    while offset < count {
        if Instant::now() > deadline {
            return None;
        }
        match reader.read(&mut buf[offset..]) {
            Ok(0) => return None,
            Ok(n) => offset += n,
            Err(_) => return None,
        }
    }
    Some(buf)
}

fn read_bounded_stream(
    stream: &mut TcpStream,
    max_bytes: usize,
    deadline: Instant,
) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut chunk = [0u8; 8192];
    loop {
        if Instant::now() > deadline {
            return Err("Peer response timed out".to_string());
        }
        let n = stream.read(&mut chunk).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        if out.len().saturating_add(n) > max_bytes {
            return Err("Peer response exceeded maximum allowed size".to_string());
        }
        out.extend_from_slice(&chunk[..n]);
    }
    Ok(out)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PairRequest {
    device_id: String,
    label: String,
    public_key: String,
    #[serde(default)]
    ecdh_public_key: String,
    token: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PairResponse {
    ok: bool,
    device_id: String,
    public_key: String,
}

pub fn create_pairing_uri(data_dir: &Path, local_ip: &str, port: u16) -> Result<String, String> {
    let id = DeviceIdentity::load_or_create(data_dir)?;
    let tok = random_hex_16();
    let expires_ms = now_ms() + PAIRING_TTL_MS;
    set_meta(data_dir, "pairing_token", &tok);
    set_meta(data_dir, "pairing_expires_ms", &expires_ms.to_string());
    Ok(format!(
        "ramnotes://{local_ip}:{port}?id={}&pk={}&tok={tok}",
        id.device_id,
        id.public_key_b64url()
    ))
}

pub fn detect_local_ip() -> String {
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
    port: u16,
}

impl SyncServerHandle {
    pub fn stop(&self) {
        self.stop_flag.store(true, Ordering::SeqCst);
        let wake_addr = SocketAddr::from(([127, 0, 0, 1], self.port));
        let _ = TcpStream::connect_timeout(&wake_addr, Duration::from_millis(120));
    }
}

pub fn start_sync_server(
    port: u16,
    data_dir: PathBuf,
    on_merged: Arc<dyn Fn() + Send + Sync>,
) -> Result<SyncServerHandle, String> {
    let identity = Arc::new(DeviceIdentity::load_or_create(&data_dir)?);
    let nonces = Arc::new(NonceCache::new());
    let active_conns = Arc::new(AtomicUsize::new(0));
    let listener = TcpListener::bind(("0.0.0.0", port))
        .map_err(|e| format!("Failed to bind port {port}: {e}"))?;

    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_clone = stop_flag.clone();

    std::thread::spawn(move || {
        while !stop_clone.load(Ordering::Acquire) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    if stop_clone.load(Ordering::Acquire) {
                        break;
                    }
                    let Some(slot) = try_acquire_conn_slot(&active_conns) else {
                        write_http_json(
                            &mut stream,
                            "503 Service Unavailable",
                            r#"{"error":"too many concurrent connections"}"#,
                            None,
                        );
                        continue;
                    };
                    let dir = data_dir.clone();
                    let cb = on_merged.clone();
                    let id = identity.clone();
                    let nc = nonces.clone();
                    std::thread::spawn(move || {
                        let _slot = slot;
                        handle_client(stream, &dir, &id, &nc, &*cb);
                    });
                }
                Err(_) => break,
            }
        }
    });

    Ok(SyncServerHandle { stop_flag, port })
}

fn verify_incoming_headers(
    data_dir: &Path,
    headers: &HashMap<String, String>,
    body: &[u8],
    nonces: &NonceCache,
) -> Result<(String, String, String), &'static str> {
    let dev_id = headers
        .get("x-device-id")
        .map(String::as_str)
        .unwrap_or("");
    let ts_str = headers
        .get("x-sync-ts")
        .map(String::as_str)
        .unwrap_or("");
    let nonce = headers
        .get("x-sync-nonce")
        .map(String::as_str)
        .unwrap_or("");
    let sig = headers
        .get("x-sync-sig")
        .map(String::as_str)
        .unwrap_or("");

    let ts_ms: i64 = ts_str.parse().map_err(|_| "invalid timestamp")?;
    let current = now_ms();
    if (current - ts_ms).abs() > MAX_CLOCK_SKEW_MS {
        return Err("timestamp out of window");
    }
    if !nonces.check_and_record(nonce, current)
        || !check_and_record_nonce_db(data_dir, nonce, current, MAX_CLOCK_SKEW_MS * 2)
    {
        return Err("replayed nonce");
    }
    let Some((pub_b64, shared_key_b64)) = get_trusted_peer_keys(data_dir, dev_id) else {
        return Err("untrusted device");
    };
    if !verify_signature(&pub_b64, ts_ms, nonce, body, sig) {
        return Err("invalid signature");
    }
    Ok((dev_id.to_string(), shared_key_b64, nonce.to_string()))
}

fn handle_client(
    mut stream: TcpStream,
    data_dir: &Path,
    identity: &DeviceIdentity,
    nonces: &NonceCache,
    on_merged: &(dyn Fn() + Send + Sync),
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut reader = BufReader::new(match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    });

    let Some(request_line) = read_bounded_line(&mut reader, MAX_HEADER_LINE_BYTES, deadline) else {
        return;
    };
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let path = parts[1];

    let mut headers = HashMap::<String, String>::new();
    let mut content_length: usize = 0;
    loop {
        let Some(line) = read_bounded_line(&mut reader, MAX_HEADER_LINE_BYTES, deadline) else {
            write_http_json(
                &mut stream,
                "400 Bad Request",
                r#"{"error":"header too large or timed out"}"#,
                None,
            );
            return;
        };
        if line.is_empty() {
            break;
        }
        if headers.len() >= MAX_HEADER_COUNT {
            write_http_json(&mut stream, "400 Bad Request", r#"{"error":"too many headers"}"#, None);
            return;
        }
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim().to_string();
            if key == "content-length" {
                content_length = val.parse().unwrap_or(0);
            }
            headers.insert(key, val);
        }
    }

    match (method, path) {
        ("GET", "/health") => {
            write_http_json(&mut stream, "200 OK", r#"{"ok":true,"app":"ram-notes"}"#, None);
        }
        ("POST", "/pair") => {
            if content_length == 0 || content_length > MAX_PAIR_BODY_BYTES {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid body"}"#, None);
                return;
            }
            let Some(body) = read_exact_bounded(&mut reader, content_length, deadline) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"incomplete body"}"#, None);
                return;
            };
            let active_tok = get_meta(data_dir, "pairing_token").unwrap_or_default();
            let expires_ms: i64 = get_meta(data_dir, "pairing_expires_ms")
                .and_then(|s| s.parse().ok())
                .unwrap_or(0);
            // Immediately invalidate one-time token on first attempt
            delete_meta(data_dir, "pairing_token");
            delete_meta(data_dir, "pairing_expires_ms");

            let current = now_ms();
            if active_tok.is_empty() || current > expires_ms {
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"invalid or expired pairing token"}"#,
                    None,
                );
                return;
            }

            if headers.get("x-sync-enc").map(String::as_str) != Some("aes-256-gcm") {
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"encrypted pairing required"}"#,
                    None,
                );
                return;
            }
            let iv = headers.get("x-sync-iv").map(String::as_str).unwrap_or("");
            let eph_pk = headers.get("x-sync-eph-pk").map(String::as_str).unwrap_or("");
            let Ok(pair_key) = identity.derive_hkdf_aes_key_b64(
                eph_pk,
                active_tok.as_bytes(),
                b"ramnotes-pair-v1",
            ) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid pair eph key"}"#, None);
                return;
            };
            let plaintext = match decrypt_aes_gcm(&pair_key, iv, &body) {
                Ok(pt) => pt,
                Err(_) => {
                    write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"pair decrypt failed"}"#, None);
                    return;
                }
            };

            let Ok(req) = serde_json::from_slice::<PairRequest>(&plaintext) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid json"}"#, None);
                return;
            };
            if req.token != active_tok {
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"invalid or expired pairing token"}"#,
                    None,
                );
                return;
            }
            let Ok(pub_bytes) = B64_STD.decode(req.public_key.trim()) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid public key"}"#, None);
                return;
            };
            if compute_device_id(&pub_bytes) != req.device_id {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"device id mismatch"}"#, None);
                return;
            }

            let ecdh_pub = if req.ecdh_public_key.trim().is_empty() {
                req.public_key.trim()
            } else {
                req.ecdh_public_key.trim()
            };
            let shared_key_b64 = match identity.derive_hkdf_aes_key_b64(
                ecdh_pub,
                active_tok.as_bytes(),
                b"ramnotes-shared-v1",
            ) {
                Ok(k) => k,
                Err(_) => {
                    write_http_json(&mut stream, "400 Bad Request", r#"{"error":"ecdh key derivation failed"}"#, None);
                    return;
                }
            };

            upsert_trusted_peer(
                data_dir,
                &TrustedPeer {
                    device_id: req.device_id.clone(),
                    label: if req.label.trim().is_empty() {
                        "Phone".to_string()
                    } else {
                        req.label.trim().to_string()
                    },
                    public_key_b64: req.public_key.trim().to_string(),
                    shared_key_b64,
                    paired_at_ms: current,
                },
            );
            set_meta(data_dir, "last_sync_peer_id", &req.device_id);
            if let Ok(peer) = stream.peer_addr() {
                let ip = peer.ip().to_string();
                if !ip.starts_with("127.") {
                    let peer_addr = format!("{ip}:{DEFAULT_SYNC_PORT}");
                    set_meta(data_dir, "last_sync_peer", &peer_addr);
                    set_meta(data_dir, &format!("peer_id_for:{peer_addr}"), &req.device_id);
                }
            }

            let resp = PairResponse {
                ok: true,
                device_id: identity.device_id.clone(),
                public_key: identity.public_key_b64(),
            };
            if let Ok(json) = serde_json::to_string(&resp) {
                write_http_json(&mut stream, "200 OK", &json, Some(identity));
            }
        }
        ("GET", "/state") => {
            let shared_key = match verify_incoming_headers(data_dir, &headers, b"", nonces) {
                Ok((_, sk, _)) => sk,
                Err(reason) => {
                    write_http_json(
                        &mut stream,
                        "401 Unauthorized",
                        &format!(r#"{{"error":"{reason}"}}"#),
                        None,
                    );
                    return;
                }
            };
            if shared_key.is_empty() {
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"shared key required (re-pair)"}"#,
                    None,
                );
                return;
            }
            let local = load_state(data_dir);
            if let Ok(json) = serde_json::to_string(&local) {
                write_http_encrypted(
                    &mut stream,
                    "200 OK",
                    json.as_bytes(),
                    identity,
                    Some(&shared_key),
                );
            }
        }
        ("POST", "/sync") => {
            if content_length == 0 || content_length > MAX_SYNC_BODY_BYTES {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid body size"}"#, None);
                return;
            }
            let Some(body) = read_exact_bounded(&mut reader, content_length, deadline) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"incomplete body"}"#, None);
                return;
            };
            let (peer_id, shared_key, req_nonce) =
                match verify_incoming_headers(data_dir, &headers, &body, nonces) {
                    Ok(triple) => triple,
                    Err(reason) => {
                        write_http_json(
                            &mut stream,
                            "401 Unauthorized",
                            &format!(r#"{{"error":"{reason}"}}"#),
                            None,
                        );
                        return;
                    }
                };

            if shared_key.is_empty() {
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"shared key required (re-pair)"}"#,
                    None,
                );
                return;
            }
            let iv = headers.get("x-sync-iv").map(String::as_str).unwrap_or("");
            if headers.get("x-sync-enc").map(String::as_str) != Some("aes-256-gcm") || iv.is_empty() {
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"encryption required"}"#, None);
                return;
            }
            let Ok(msg_key) = hkdf_derive_b64(&shared_key, req_nonce.as_bytes(), b"ramnotes-sync-v1") else {
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"hkdf failed"}"#, None);
                return;
            };
            let plaintext = match decrypt_aes_gcm(&msg_key, iv, &body) {
                Ok(pt) => pt,
                Err(_) => {
                    write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"decryption failed"}"#, None);
                    return;
                }
            };

            let Ok(remote) = serde_json::from_slice::<HotState>(&plaintext) else {
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid json"}"#, None);
                return;
            };
            let local = load_state(data_dir);
            let merged = local.merge_with(&remote, now_ms());
            if !merged.same_sync_content(&local) {
                if save_state(data_dir, &merged).is_err() {
                    write_http_json(&mut stream, "500 Internal Server Error", r#"{"error":"save failed"}"#, None);
                    return;
                }
                on_merged();
            }
            set_meta(data_dir, "last_sync_peer_id", &peer_id);
            if let Ok(peer) = stream.peer_addr() {
                let ip = peer.ip().to_string();
                if !ip.starts_with("127.") {
                    let peer_addr = format!("{ip}:{DEFAULT_SYNC_PORT}");
                    set_meta(data_dir, "last_sync_peer", &peer_addr);
                    set_meta(data_dir, &format!("peer_id_for:{peer_addr}"), &peer_id);
                }
            }
            if let Ok(json) = serde_json::to_string(&merged) {
                write_http_encrypted(
                    &mut stream,
                    "200 OK",
                    json.as_bytes(),
                    identity,
                    Some(&shared_key),
                );
            }
        }
        _ => {
            write_http_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#, None);
        }
    }
}

fn write_http_encrypted(
    stream: &mut TcpStream,
    status: &str,
    plaintext: &[u8],
    identity: &DeviceIdentity,
    enc_key: Option<&str>,
) {
    let nonce = random_hex_16();
    let (content_type, enc_headers, wire_body) = match enc_key {
        Some(k) => {
            let Ok(msg_key) = hkdf_derive_b64(k, nonce.as_bytes(), b"ramnotes-sync-v1") else {
                return;
            };
            match encrypt_aes_gcm(&msg_key, plaintext) {
                Ok((iv_b64, ct)) => (
                    "application/octet-stream",
                    format!("X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv_b64}\r\n"),
                    ct,
                ),
                Err(_) => return,
            }
        }
        None => ("application/json", String::new(), plaintext.to_vec()),
    };

    let ts = now_ms();
    let sig = identity.sign_payload(ts, &nonce, &wire_body);
    let header = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\n{enc_headers}X-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\nConnection: close\r\n\r\n",
        wire_body.len(),
        identity.device_id
    );
    let _ = stream.write_all(header.as_bytes());
    let _ = stream.write_all(&wire_body);
    let _ = stream.flush();
}

fn write_http_json(
    stream: &mut TcpStream,
    status: &str,
    body: &str,
    sign_with: Option<&DeviceIdentity>,
) {
    let mut extra_headers = String::new();
    if let Some(id) = sign_with {
        let ts = now_ms();
        let nonce = random_hex_16();
        let sig = id.sign_payload(ts, &nonce, body.as_bytes());
        extra_headers = format!(
            "X-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\n",
            id.device_id
        );
    }
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n{extra_headers}Connection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

pub fn sync_with_peer(
    data_dir: &Path,
    peer_addr: &str,
    local: &HotState,
) -> Result<HotState, String> {
    let identity = DeviceIdentity::load_or_create(data_dir)?;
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

    let plaintext_body = serde_json::to_vec(local).map_err(|e| e.to_string())?;
    let bound_peer_id = get_meta(data_dir, &format!("peer_id_for:{addr}")).filter(|s| !s.is_empty());
    let peers = list_trusted_peers(data_dir);
    let single_peer = if peers.len() == 1 { peers.first() } else { None };
    let expected_peer_id = bound_peer_id
        .clone()
        .or_else(|| get_meta(data_dir, "last_sync_peer_id").filter(|s| !s.is_empty()))
        .or_else(|| single_peer.map(|p| p.device_id.clone()));
    let target_peer = expected_peer_id
        .as_deref()
        .and_then(|id| get_trusted_peer_keys(data_dir, id).map(|(_, sk)| sk))
        .or_else(|| single_peer.map(|p| p.shared_key_b64.clone()))
        .filter(|sk| !sk.is_empty())
        .ok_or_else(|| format!("No unambiguous paired peer key for {addr} (scan QR to pair)"))?;

    let nonce = random_hex_16();
    let msg_key = hkdf_derive_b64(&target_peer, nonce.as_bytes(), b"ramnotes-sync-v1")?;
    let (iv_b64, wire_body) = encrypt_aes_gcm(&msg_key, &plaintext_body)?;
    let content_type = "application/octet-stream";
    let enc_headers = format!("X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv_b64}\r\n");

    let ts = now_ms();
    let sig = identity.sign_payload(ts, &nonce, &wire_body);
    let req_head = format!(
        "POST /sync HTTP/1.1\r\nHost: {addr}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\n{enc_headers}X-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\nConnection: close\r\n\r\n",
        wire_body.len(),
        identity.device_id
    );
    stream.write_all(req_head.as_bytes()).map_err(|e| e.to_string())?;
    stream.write_all(&wire_body).map_err(|e| e.to_string())?;
    stream.flush().map_err(|e| e.to_string())?;

    let raw_bytes = read_bounded_stream(
        &mut stream,
        MAX_SYNC_BODY_BYTES + 64 * 1024,
        Instant::now() + Duration::from_secs(10),
    )?;
    let Some(sep_pos) = raw_bytes.windows(4).position(|w| w == b"\r\n\r\n") else {
        return Err("Invalid HTTP response from peer".to_string());
    };
    let raw_headers = String::from_utf8_lossy(&raw_bytes[..sep_pos]).to_string();
    let resp_body = &raw_bytes[sep_pos + 4..];

    let status_line = raw_headers.lines().next().unwrap_or("");
    if !status_line.contains(" 200 ") {
        return Err(format!("Peer rejected sync ({status_line})"));
    }

    let mut resp_headers = HashMap::<String, String>::new();
    for line in raw_headers.lines().skip(1) {
        if let Some((k, v)) = line.split_once(':') {
            resp_headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    let peer_id = resp_headers.get("x-device-id").map(String::as_str).unwrap_or("");
    if let Some(ref b_id) = bound_peer_id {
        if peer_id != b_id {
            return Err("Peer device mismatch (scan QR to pair)".to_string());
        }
    }
    if let Some(ref exp_id) = expected_peer_id {
        if !peer_id.is_empty() && peer_id != exp_id && get_trusted_peer_keys(data_dir, peer_id).is_none() {
            return Err("Peer device mismatch (scan QR to pair)".to_string());
        }
    }
    let resp_ts: i64 = resp_headers
        .get("x-sync-ts")
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| "Missing peer timestamp".to_string())?;
    let resp_now = now_ms();
    if (resp_now - resp_ts).abs() > MAX_CLOCK_SKEW_MS {
        return Err("Peer response timestamp out of window".to_string());
    }
    let resp_nonce = resp_headers.get("x-sync-nonce").map(String::as_str).unwrap_or("");
    if !client_nonce_cache().check_and_record(resp_nonce, resp_now)
        || !check_and_record_nonce_db(data_dir, resp_nonce, resp_now, MAX_CLOCK_SKEW_MS * 2)
    {
        return Err("Replayed peer response nonce".to_string());
    }
    let resp_sig = resp_headers.get("x-sync-sig").map(String::as_str).unwrap_or("");
    let (pub_b64, shared_key) = get_trusted_peer_keys(data_dir, peer_id)
        .ok_or_else(|| "Peer device is not in trusted_peers (scan QR to pair)".to_string())?;
    if !verify_signature(&pub_b64, resp_ts, resp_nonce, resp_body, resp_sig) {
        return Err("Peer response signature verification failed".to_string());
    }

    if shared_key.is_empty() {
        return Err("Trusted peer lacks shared encryption key (re-pair via QR)".to_string());
    }
    let iv = resp_headers.get("x-sync-iv").map(String::as_str).unwrap_or("");
    if resp_headers.get("x-sync-enc").map(String::as_str) != Some("aes-256-gcm") || iv.is_empty() {
        return Err("Peer response was not encrypted".to_string());
    }
    let resp_msg_key = hkdf_derive_b64(&shared_key, resp_nonce.as_bytes(), b"ramnotes-sync-v1")?;
    let resp_plaintext = decrypt_aes_gcm(&resp_msg_key, iv, resp_body)?;

    set_meta(data_dir, "last_sync_peer_id", peer_id);
    set_meta(data_dir, &format!("peer_id_for:{addr}"), peer_id);
    let remote: HotState = serde_json::from_slice(&resp_plaintext)
        .map_err(|e| format!("Failed to parse peer state: {e}"))?;
    Ok(local.merge_with(&remote, now_ms()))
}

pub fn is_local_daemon_running(port: u16) -> bool {
    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], port));
    TcpStream::connect_timeout(&addr, Duration::from_millis(120)).is_ok()
}

/// Headless background unified daemon (`ram-notes --daemon`):
/// LAN sync server + SQLite watcher + native Rust wallpaper generator + D-Bus lock/logout privacy.
pub fn run_daemon(data_dir: &Path) {
    let identity = match DeviceIdentity::load_or_create(data_dir) {
        Ok(id) => Arc::new(id),
        Err(e) => {
            eprintln!("ram-notes daemon: failed to load identity: {e}");
            std::process::exit(1);
        }
    };
    let nonces = Arc::new(NonceCache::new());
    let listener = match TcpListener::bind(("0.0.0.0", DEFAULT_SYNC_PORT)) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("ram-notes daemon: failed to bind {DEFAULT_SYNC_PORT}: {e}");
            std::process::exit(1);
        }
    };

    let wallpaper = WallpaperController::start(data_dir.to_path_buf());

    let remote_sync_seq = Arc::new(AtomicU64::new(0));
    let watch_dir = data_dir.to_path_buf();
    let seq_watch = remote_sync_seq.clone();
    let wp_watch = wallpaper.clone();
    std::thread::spawn(move || {
        let Ok(conn) = open_db(&watch_dir) else {
            return;
        };
        let mut last_ver = query_data_version(&conn);
        let mut last_disk_fp = disk_md_fingerprint(&watch_dir);
        let mut seen_remote_seq = seq_watch.load(Ordering::Acquire);
        let mut pending_push = false;
        let mut next_retry = Instant::now();
        let mut fail_streak = 0u32;
        loop {
            std::thread::sleep(Duration::from_millis(500));
            let cur_disk_fp = disk_md_fingerprint(&watch_dir);
            if cur_disk_fp != last_disk_fp {
                let _ = load_state(&watch_dir);
                last_disk_fp = disk_md_fingerprint(&watch_dir);
            }
            let ver = query_data_version(&conn);
            let cur_remote_seq = seq_watch.load(Ordering::Acquire);
            if ver != last_ver {
                last_ver = ver;
                wp_watch.request_refresh(true);
                if cur_remote_seq != seen_remote_seq {
                    // This DB bump resulted from an inbound POST /sync or our own save below.
                    seen_remote_seq = cur_remote_seq;
                } else {
                    pending_push = true;
                    next_retry = Instant::now();
                    fail_streak = 0;
                }
            }
            if pending_push && Instant::now() >= next_retry {
                if let Some(peer) = get_meta(&watch_dir, "last_sync_peer").filter(|p| !p.trim().is_empty()) {
                    let local = load_state(&watch_dir);
                    match sync_with_peer(&watch_dir, &peer, &local) {
                        Ok(merged) => {
                            pending_push = false;
                            fail_streak = 0;
                            if !merged.same_sync_content(&local) {
                                let new_seq = seq_watch.fetch_add(1, Ordering::AcqRel) + 1;
                                seen_remote_seq = new_seq;
                                let _ = save_state(&watch_dir, &merged);
                                last_disk_fp = disk_md_fingerprint(&watch_dir);
                                wp_watch.request_refresh(true);
                            }
                        }
                        Err(_) => {
                            fail_streak = (fail_streak + 1).min(5);
                            let delay_secs = (2u64 << fail_streak).min(60);
                            next_retry = Instant::now() + Duration::from_secs(delay_secs);
                        }
                    }
                } else {
                    pending_push = false;
                }
            }
        }
    });

    let active_conns = Arc::new(AtomicUsize::new(0));
    for incoming in listener.incoming() {
        let Ok(mut stream) = incoming else { continue };
        let Some(slot) = try_acquire_conn_slot(&active_conns) else {
            write_http_json(
                &mut stream,
                "503 Service Unavailable",
                r#"{"error":"too many concurrent connections"}"#,
                None,
            );
            continue;
        };
        let dir = data_dir.to_path_buf();
        let seq_flag = remote_sync_seq.clone();
        let wp_sync = wallpaper.clone();
        let id = identity.clone();
        let nc = nonces.clone();
        std::thread::spawn(move || {
            let _slot = slot;
            handle_client(stream, &dir, &id, &nc, &move || {
                seq_flag.fetch_add(1, Ordering::AcqRel);
                wp_sync.request_refresh(true);
            });
        });
    }
}

pub const DAEMON_SERVICE: &str = "ram-notesd.service";

fn systemctl_daemon_action(action: &str) -> Result<(), String> {
    let out = std::process::Command::new("systemctl")
        .args(["--user", action, DAEMON_SERVICE])
        .output()
        .map_err(|e| format!("Failed to run systemctl: {e}"))?;
    if out.status.success() {
        Ok(())
    } else {
        Err(String::from_utf8_lossy(&out.stderr).trim().to_string())
    }
}

pub fn is_systemd_daemon_active() -> bool {
    std::process::Command::new("systemctl")
        .args(["--user", "is-active", "--quiet", DAEMON_SERVICE])
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

pub fn systemd_daemon_unit_exists() -> bool {
    std::process::Command::new("systemctl")
        .args(["--user", "cat", DAEMON_SERVICE])
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

pub fn start_systemd_daemon() -> Result<(), String> {
    systemctl_daemon_action("start")
}

pub fn stop_systemd_daemon() -> Result<(), String> {
    systemctl_daemon_action("stop")
}

pub fn restart_systemd_daemon() -> Result<(), String> {
    systemctl_daemon_action("restart")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::{TaskBucket, TaskNote};

    fn make_task(id: &str, title: &str, ts: i64) -> TaskNote {
        TaskNote {
            id: id.to_string(),
            title: title.to_string(),
            take_time_minutes: 25,
            deadline_at_ms: ts + 86_400_000,
            created_at_ms: ts,
            updated_at_ms: ts,
            ..Default::default()
        }
    }

    #[test]
    fn offline_edits_on_both_sides_merge_bidirectionally_over_tcp() {
        let base = std::env::temp_dir().join(format!("ram_notes_sync_e2e_{}", now_ms()));
        let dir_a = base.join("a");
        let dir_b = base.join("b");
        let _ = std::fs::remove_dir_all(&base);

        let id_a = DeviceIdentity::load_or_create(&dir_a).unwrap();
        let id_b = DeviceIdentity::load_or_create(&dir_b).unwrap();
        let shared = B64_STD.encode([7u8; 32]);
        let ts = now_ms();

        upsert_trusted_peer(
            &dir_a,
            &TrustedPeer {
                device_id: id_b.device_id.clone(),
                label: "B".into(),
                public_key_b64: id_b.public_key_b64(),
                shared_key_b64: shared.clone(),
                paired_at_ms: ts,
            },
        );
        upsert_trusted_peer(
            &dir_b,
            &TrustedPeer {
                device_id: id_a.device_id.clone(),
                label: "A".into(),
                public_key_b64: id_a.public_key_b64(),
                shared_key_b64: shared,
                paired_at_ms: ts,
            },
        );

        // Device A: creates "Work", deletes default bucket, adds task_a
        let mut state_a = HotState::default();
        state_a.buckets.push(TaskBucket {
            id: "bucket_work".into(),
            name: "Work".into(),
            tasks: vec![make_task("task_a", "From A", ts)],
            created_at_ms: ts,
            updated_at_ms: ts,
            name_updated_at_ms: ts,
            ..Default::default()
        });
        assert!(state_a.delete_bucket(TaskBucket::DEFAULT_ID, ts + 10));
        save_state(&dir_a, &state_a).unwrap();

        // Device B (offline): adds task_b into default bucket and creates "Personal"
        let mut state_b = HotState::default();
        state_b.buckets[0].tasks.push(make_task("task_b", "From B", ts + 20));
        state_b.buckets.push(TaskBucket {
            id: "bucket_personal".into(),
            name: "Personal".into(),
            tasks: vec![make_task("task_p", "Personal B", ts + 30)],
            created_at_ms: ts + 30,
            updated_at_ms: ts + 30,
            name_updated_at_ms: ts + 30,
            ..Default::default()
        });
        save_state(&dir_b, &state_b).unwrap();

        // Start server on B (bind ephemeral port)
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);

        let handle = start_sync_server(port, dir_b.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(50));

        // A triggers sync to B
        let local_a = load_state(&dir_a);
        let merged_on_a = sync_with_peer(&dir_a, &format!("127.0.0.1:{port}"), &local_a).unwrap();
        save_state(&dir_a, &merged_on_a).unwrap();
        handle.stop();

        let final_a = load_state(&dir_a);
        let final_b = load_state(&dir_b);

        for st in [&final_a, &final_b] {
            assert_eq!(st.buckets.len(), 3, "Expected all 3 buckets, got {:?}", st.buckets);
            assert!(st.buckets.iter().any(|b| b.id == "bucket_work" && b.tasks.iter().any(|t| t.id == "task_a")));
            assert!(st.buckets.iter().any(|b| b.id == TaskBucket::DEFAULT_ID && b.tasks.iter().any(|t| t.id == "task_b")));
            assert!(st.buckets.iter().any(|b| b.id == "bucket_personal" && b.tasks.iter().any(|t| t.id == "task_p")));
            assert!(st.deleted_buckets.is_empty());
        }

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn sync_rejects_unencrypted_pair_and_plaintext_downgrade() {
        let base = std::env::temp_dir().join(format!("ram_notes_sync_sec_{}", now_ms()));
        let _ = std::fs::remove_dir_all(&base);
        let id_srv = DeviceIdentity::load_or_create(&base).unwrap();
        let id_cli = DeviceIdentity::load_or_create(&base.join("cli")).unwrap();
        upsert_trusted_peer(
            &base,
            &TrustedPeer {
                device_id: id_cli.device_id.clone(),
                label: "Cli".into(),
                public_key_b64: id_cli.public_key_b64(),
                shared_key_b64: String::new(), // empty shared key must be rejected!
                paired_at_ms: now_ms(),
            },
        );
        set_meta(&base, "pairing_token", "tok123");
        set_meta(&base, "pairing_expires_ms", &(now_ms() + 60_000).to_string());

        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let handle = start_sync_server(port, base.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(40));

        // 1) Plaintext /pair must return 401
        let mut s1 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let body = format!(
            r#"{{"deviceId":"{}","label":"X","publicKey":"{}","token":"tok123"}}"#,
            id_cli.device_id,
            id_cli.public_key_b64()
        );
        write!(
            s1,
            "POST /pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        )
        .unwrap();
        let mut resp1 = String::new();
        s1.read_to_string(&mut resp1).unwrap();
        assert!(resp1.contains("401 Unauthorized"));

        // 2) Signed /state with empty shared_key must return 401
        let ts = now_ms();
        let nonce = random_hex_16();
        let sig = id_cli.sign_payload(ts, &nonce, b"");
        let mut s2 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(
            s2,
            "GET /state HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\n\r\n",
            id_cli.device_id
        )
        .unwrap();
        let mut resp2 = String::new();
        s2.read_to_string(&mut resp2).unwrap();
        assert!(resp2.contains("401 Unauthorized"));
        assert!(!resp2.contains(&id_srv.device_id));

        handle.stop();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn disk_md_edit_on_linux_syncs_to_peer_over_tcp() {
        let base = std::env::temp_dir().join(format!("ram_notes_sync_md_{}", now_ms()));
        let dir_a = base.join("a");
        let dir_b = base.join("b");
        let _ = std::fs::remove_dir_all(&base);

        let id_a = DeviceIdentity::load_or_create(&dir_a).unwrap();
        let id_b = DeviceIdentity::load_or_create(&dir_b).unwrap();
        let shared = B64_STD.encode([9u8; 32]);
        let ts = now_ms() - 30_000;

        upsert_trusted_peer(
            &dir_a,
            &TrustedPeer {
                device_id: id_b.device_id.clone(),
                label: "B".into(),
                public_key_b64: id_b.public_key_b64(),
                shared_key_b64: shared.clone(),
                paired_at_ms: ts,
            },
        );
        upsert_trusted_peer(
            &dir_b,
            &TrustedPeer {
                device_id: id_a.device_id.clone(),
                label: "A".into(),
                public_key_b64: id_a.public_key_b64(),
                shared_key_b64: shared,
                paired_at_ms: ts,
            },
        );

        let mut initial = HotState::default();
        initial.buckets[0].tasks.push(make_task("t_md", "Markdown Task", ts));
        save_state(&dir_a, &initial).unwrap();
        save_state(&dir_b, &initial).unwrap();

        // Simulate user creating/editing a .md file directly on Linux disk on Device A
        let md_dir = crate::storage::md_notes_dir(&dir_a).join("t_md");
        std::fs::create_dir_all(&md_dir).unwrap();
        std::fs::write(md_dir.join("linux-notes.md"), "# Edited on Linux Disk\n\nSync me!").unwrap();

        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let handle = start_sync_server(port, dir_b.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(50));

        let local_a = load_state(&dir_a);
        let merged_a = sync_with_peer(&dir_a, &format!("127.0.0.1:{port}"), &local_a).unwrap();
        save_state(&dir_a, &merged_a).unwrap();
        handle.stop();

        let final_b = load_state(&dir_b);
        let task_b = &final_b.buckets[0].tasks[0];
        assert_eq!(task_b.md_file_name, "linux-notes.md");
        assert_eq!(task_b.md_content, "# Edited on Linux Disk\n\nSync me!");
        let disk_b = crate::storage::md_doc_disk_path(&dir_b, "t_md", "linux-notes.md", "Markdown Task");
        assert_eq!(
            std::fs::read_to_string(&disk_b).unwrap(),
            "# Edited on Linux Disk\n\nSync me!"
        );

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn bucket_order_and_subtask_visibility_sync_over_sqlite_and_tcp() {
        let base = std::env::temp_dir().join(format!("ram_notes_sync_order_subvis_{}", now_ms()));
        let dir_a = base.join("a");
        let dir_b = base.join("b");
        let _ = std::fs::remove_dir_all(&base);

        let id_a = DeviceIdentity::load_or_create(&dir_a).unwrap();
        let id_b = DeviceIdentity::load_or_create(&dir_b).unwrap();
        let shared = B64_STD.encode([11u8; 32]);
        let ts = now_ms() - 20_000;

        upsert_trusted_peer(
            &dir_a,
            &TrustedPeer {
                device_id: id_b.device_id.clone(),
                label: "B".into(),
                public_key_b64: id_b.public_key_b64(),
                shared_key_b64: shared.clone(),
                paired_at_ms: ts,
            },
        );
        upsert_trusted_peer(
            &dir_b,
            &TrustedPeer {
                device_id: id_a.device_id.clone(),
                label: "A".into(),
                public_key_b64: id_a.public_key_b64(),
                shared_key_b64: shared,
                paired_at_ms: ts,
            },
        );

        let mut initial = HotState::default();
        let mut t1 = make_task("t1", "Expandable", ts);
        t1.subtasks.push(crate::models::SubTask {
            id: "s1".into(),
            title: "Child".into(),
            take_time_minutes: 10,
            done: false,
            created_at_ms: ts,
            updated_at_ms: ts,
            ..Default::default()
        });
        initial.buckets[0].tasks.push(t1);
        initial.buckets.push(TaskBucket {
            id: "b2".into(),
            name: "Two".into(),
            created_at_ms: ts + 10,
            updated_at_ms: ts + 10,
            name_updated_at_ms: ts + 10,
            ..Default::default()
        });
        initial.buckets.push(TaskBucket {
            id: "b3".into(),
            name: "Three".into(),
            created_at_ms: ts + 20,
            updated_at_ms: ts + 20,
            name_updated_at_ms: ts + 20,
            ..Default::default()
        });

        save_state(&dir_b, &initial).unwrap();

        let mut state_a = initial.clone();
        assert!(state_a.reorder_buckets(
            &["b3".into(), "b2".into(), TaskBucket::DEFAULT_ID.into()],
            ts + 500
        ));
        state_a.buckets[2].tasks[0].is_sub_notes_visible = true;
        state_a.buckets[2].tasks[0].sub_notes_visible_updated_at_ms = ts + 600;
        state_a.buckets[2].tasks[0].updated_at_ms = ts + 600;
        save_state(&dir_a, &state_a).unwrap();

        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let handle = start_sync_server(port, dir_b.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(50));

        let local_a = load_state(&dir_a);
        let merged_a = sync_with_peer(&dir_a, &format!("127.0.0.1:{port}"), &local_a).unwrap();
        save_state(&dir_a, &merged_a).unwrap();
        handle.stop();

        let final_a = load_state(&dir_a);
        let final_b = load_state(&dir_b);
        for st in [&final_a, &final_b] {
            let ids: Vec<&str> = st.buckets.iter().map(|b| b.id.as_str()).collect();
            assert_eq!(ids, vec!["b3", "b2", TaskBucket::DEFAULT_ID]);
            let task = &st.buckets[2].tasks[0];
            assert!(task.is_sub_notes_visible);
            assert_eq!(task.sub_notes_visible_updated_at_ms, ts + 600);
        }

        let _ = std::fs::remove_dir_all(&base);
    }
}
