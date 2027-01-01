use crate::crypto::{
    build_aes_aad, compute_device_id, decrypt_aes_gcm, derive_ecdh_hkdf_aes_key_b64,
    encrypt_aes_gcm, generate_ephemeral_ecdh_pair, hkdf_derive_b64, is_valid_ecdsa_spki_b64,
    random_hex_16, verify_signature, DeviceIdentity, NonceCache, MAX_CLOCK_SKEW_MS,
};
use crate::models::{now_ms, HotState};
use crate::storage::{
    check_and_record_nonce_db, delete_meta, disk_md_fingerprint_conn, get_meta, get_meta_conn,
    get_trusted_peer_keys, list_trusted_peers, load_state, open_db, query_data_version, save_state,
    set_meta, upsert_trusted_peer, TrustedPeer,
};
use crate::wallpaper::WallpaperController;
use base64::engine::general_purpose::STANDARD as B64_STD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::io::{BufReader, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, ToSocketAddrs, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

pub const DEFAULT_SYNC_PORT: u16 = 47474;
pub const PAIRING_TTL_MS: i64 = 2 * 60 * 1000;
const MAX_PAIR_BODY_BYTES: usize = 64 * 1024;
const MAX_SYNC_BODY_BYTES: usize = 8 * 1024 * 1024;
const MAX_HEADER_LINE_BYTES: usize = 8 * 1024;
const MAX_HEADER_COUNT: usize = 64;
const MAX_ACTIVE_SYNC_CONNS: usize = 16;
const MAX_CONNS_PER_IP: usize = 4;
const MAX_NONCE_LEN: usize = 128;
const HEALTH_CONNECT_TIMEOUT_MS: u64 = 1500;
const HEALTH_READ_TIMEOUT_MS: u64 = 1500;
const HEALTH_RETRY_DELAY_MS: u64 = 1200;
const SUBNET_CACHE_TTL_MS: u64 = 1000;

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct LocalIpv4Subnet {
    pub ip: String,
    pub prefix_len: u8,
}

pub fn parse_ipv4_to_u32(ip: &str) -> Option<u32> {
    let parts: Vec<&str> = ip.trim().split('.').collect();
    if parts.len() != 4 {
        return None;
    }
    let mut out = 0u32;
    for part in parts {
        if part.is_empty() || part.len() > 3 {
            return None;
        }
        let octet: u8 = part.parse().ok()?;
        out = (out << 8) | u32::from(octet);
    }
    Some(out)
}

pub fn cidr_contains(network_ip: u32, prefix_len: u8, target_ip: u32) -> bool {
    if !(1..=32).contains(&prefix_len) {
        return false;
    }
    let mask = !0u32 << (32 - u32::from(prefix_len));
    (network_ip & mask) == (target_ip & mask)
}

pub fn matches_any_subnet(peer_host: &str, subnets: &[LocalIpv4Subnet]) -> bool {
    let Some(target_ip) = parse_ipv4_to_u32(peer_host) else {
        return false;
    };
    if target_ip == 0 {
        return false;
    }
    for sub in subnets {
        let Some(net_ip) = parse_ipv4_to_u32(&sub.ip) else {
            continue;
        };
        if net_ip == 0 {
            continue;
        }
        if cidr_contains(net_ip, sub.prefix_len, target_ip) {
            return true;
        }
    }
    false
}

pub fn is_loopback_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    h == "127.0.0.1" || h == "localhost" || h == "::1"
}

pub fn is_allowed_lan_interface_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    if lower.is_empty()
        || lower == "lo"
        || lower.starts_with("podman")
        || lower.starts_with("docker")
        || lower.starts_with("veth")
        || lower.starts_with("br-")
        || lower.starts_with("virbr")
        || lower.starts_with("tun")
        || lower.starts_with("tap")
        || lower.starts_with("wg")
        || lower.starts_with("cni")
    {
        return false;
    }
    lower.starts_with("wl")
        || lower.starts_with("wlan")
        || lower.starts_with("en")
        || lower.starts_with("eth")
        || lower.starts_with("usb")
        || lower.starts_with("rndis")
        || lower.starts_with("ap")
        || lower.starts_with("swlan")
        || lower.starts_with("softap")
        || lower.starts_with("p2p")
}

fn lan_interface_priority(name: &str) -> u8 {
    let lower = name.trim().to_ascii_lowercase();
    if lower.starts_with("wl")
        || lower.starts_with("wlan")
        || lower.starts_with("ap")
        || lower.starts_with("swlan")
        || lower.starts_with("softap")
    {
        0
    } else if lower.starts_with("usb") || lower.starts_with("rndis") {
        1
    } else {
        2
    }
}

pub fn parse_ip_addr_output(stdout: &str) -> Vec<LocalIpv4Subnet> {
    let mut ranked: Vec<(u8, LocalIpv4Subnet)> = Vec::new();
    let mut seen: HashSet<LocalIpv4Subnet> = HashSet::new();
    for line in stdout.lines() {
        let tokens: Vec<&str> = line.split_whitespace().collect();
        if tokens.len() < 4 || tokens[2] != "inet" {
            continue;
        }
        let iface_raw = tokens[1].split('@').next().unwrap_or(tokens[1]);
        if !is_allowed_lan_interface_name(iface_raw) {
            continue;
        }
        let Some((ip_str, prefix_str)) = tokens[3].split_once('/') else {
            continue;
        };
        let Ok(prefix_len) = prefix_str.parse::<u8>() else {
            continue;
        };
        if !(1..=32).contains(&prefix_len) {
            continue;
        }
        let Some(ip_u32) = parse_ipv4_to_u32(ip_str) else {
            continue;
        };
        if ip_u32 == 0 || ip_str.starts_with("127.") {
            continue;
        }
        let sub = LocalIpv4Subnet {
            ip: ip_str.to_string(),
            prefix_len,
        };
        if seen.insert(sub.clone()) {
            ranked.push((lan_interface_priority(iface_raw), sub));
        }
    }
    ranked.sort_by_key(|(prio, _)| *prio);
    ranked.into_iter().map(|(_, sub)| sub).collect()
}

struct SubnetCacheState {
    subnets: Vec<LocalIpv4Subnet>,
    fetched_at: Option<Instant>,
}

fn subnet_cache() -> &'static Mutex<SubnetCacheState> {
    static CACHE: OnceLock<Mutex<SubnetCacheState>> = OnceLock::new();
    CACHE.get_or_init(|| {
        Mutex::new(SubnetCacheState {
            subnets: Vec::new(),
            fetched_at: None,
        })
    })
}

fn invalidate_subnet_cache() {
    if let Ok(mut guard) = subnet_cache().lock() {
        guard.fetched_at = None;
    }
}

pub fn collect_active_lan_subnets() -> Vec<LocalIpv4Subnet> {
    if let Ok(guard) = subnet_cache().lock() {
        if let Some(at) = guard.fetched_at {
            if at.elapsed() < Duration::from_millis(SUBNET_CACHE_TTL_MS) {
                return guard.subnets.clone();
            }
        }
    }
    let fresh = std::process::Command::new("ip")
        .args(["-4", "-o", "addr", "show", "up"])
        .output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| parse_ip_addr_output(&String::from_utf8_lossy(&o.stdout)))
        .unwrap_or_default();
    if let Ok(mut guard) = subnet_cache().lock() {
        guard.subnets = fresh.clone();
        guard.fetched_at = Some(Instant::now());
    }
    fresh
}

pub fn is_peer_in_active_lan_subnet(peer_host: &str) -> bool {
    if is_loopback_host(peer_host) {
        return true;
    }
    let subnets = collect_active_lan_subnets();
    matches_any_subnet(peer_host, &subnets)
}

pub fn parse_peer_host_port(peer_input: &str) -> Option<(String, u16)> {
    let trimmed = peer_input
        .trim()
        .trim_start_matches("http://")
        .trim_start_matches("https://")
        .trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    let (host, port) = if let Some((h, p)) = trimmed.rsplit_once(':') {
        let port = p.parse::<u16>().unwrap_or(DEFAULT_SYNC_PORT);
        (h.trim().to_string(), port)
    } else {
        (trimmed.to_string(), DEFAULT_SYNC_PORT)
    };
    if host.is_empty() || port == 0 {
        return None;
    }
    Some((host, port))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncGateState {
    NeedsHealthCheck,
    Alive,
    SleepingUntilUnlock,
}

impl SyncGateState {
    pub fn as_str(self) -> &'static str {
        match self {
            SyncGateState::NeedsHealthCheck => "NEEDS_HEALTH_CHECK",
            SyncGateState::Alive => "ALIVE",
            SyncGateState::SleepingUntilUnlock => "SLEEPING_UNTIL_UNLOCK",
        }
    }
}

struct GateInner {
    state: SyncGateState,
    epoch: u64,
}

pub struct SyncConnectionGate<F> {
    inner: Mutex<GateInner>,
    health_probe: F,
}

impl<F> SyncConnectionGate<F>
where
    F: Fn(&str, u16) -> bool,
{
    pub fn new(health_probe: F) -> Self {
        Self {
            inner: Mutex::new(GateInner {
                state: SyncGateState::NeedsHealthCheck,
                epoch: 0,
            }),
            health_probe,
        }
    }

    pub fn current_state(&self) -> SyncGateState {
        self.inner
            .lock()
            .map(|g| g.state)
            .unwrap_or(SyncGateState::NeedsHealthCheck)
    }

    pub fn on_device_unlocked(&self) -> bool {
        let Ok(mut g) = self.inner.lock() else {
            return false;
        };
        let was_sleeping = g.state == SyncGateState::SleepingUntilUnlock;
        g.state = SyncGateState::NeedsHealthCheck;
        g.epoch = g.epoch.wrapping_add(1);
        was_sleeping
    }

    pub fn on_matching_network_connected(&self) -> bool {
        let Ok(mut g) = self.inner.lock() else {
            return false;
        };
        match g.state {
            SyncGateState::SleepingUntilUnlock => {
                g.state = SyncGateState::NeedsHealthCheck;
                g.epoch = g.epoch.wrapping_add(1);
                true
            }
            SyncGateState::NeedsHealthCheck => true,
            SyncGateState::Alive => false,
        }
    }

    pub fn on_matching_network_lost(&self) {
        if let Ok(mut g) = self.inner.lock() {
            if g.state == SyncGateState::Alive {
                g.state = SyncGateState::NeedsHealthCheck;
                g.epoch = g.epoch.wrapping_add(1);
            }
        }
    }

    pub fn on_sync_succeeded(&self) {
        if let Ok(mut g) = self.inner.lock() {
            g.state = SyncGateState::Alive;
            g.epoch = g.epoch.wrapping_add(1);
        }
    }

    pub fn on_sync_failed(&self) {
        if let Ok(mut g) = self.inner.lock() {
            g.state = SyncGateState::SleepingUntilUnlock;
            g.epoch = g.epoch.wrapping_add(1);
        }
    }

    pub fn on_peer_revoked(&self) {
        if let Ok(mut g) = self.inner.lock() {
            g.state = SyncGateState::NeedsHealthCheck;
            g.epoch = g.epoch.wrapping_add(1);
        }
    }

    pub fn ensure_ready_for_auto_sync(&self, host: &str, port: u16, subnet_matches: bool) -> bool {
        let probe_epoch = {
            let Ok(mut g) = self.inner.lock() else {
                return false;
            };
            if !subnet_matches {
                if g.state == SyncGateState::Alive {
                    g.state = SyncGateState::NeedsHealthCheck;
                    g.epoch = g.epoch.wrapping_add(1);
                }
                return false;
            }
            match g.state {
                SyncGateState::Alive => return true,
                SyncGateState::SleepingUntilUnlock => return false,
                SyncGateState::NeedsHealthCheck => g.epoch,
            }
        };

        let healthy = (self.health_probe)(host, port);

        let Ok(mut g) = self.inner.lock() else {
            return healthy;
        };
        if g.epoch == probe_epoch {
            g.state = if healthy {
                SyncGateState::Alive
            } else {
                SyncGateState::SleepingUntilUnlock
            };
            return healthy;
        }
        match g.state {
            SyncGateState::Alive => true,
            SyncGateState::SleepingUntilUnlock => false,
            SyncGateState::NeedsHealthCheck => {
                g.state = if healthy {
                    SyncGateState::Alive
                } else {
                    SyncGateState::SleepingUntilUnlock
                };
                healthy
            }
        }
    }
}

fn global_gate() -> &'static SyncConnectionGate<fn(&str, u16) -> bool> {
    static GATE: OnceLock<SyncConnectionGate<fn(&str, u16) -> bool>> = OnceLock::new();
    GATE.get_or_init(|| SyncConnectionGate::new(probe_health_with_retry))
}

#[derive(Default)]
struct DaemonWakeState {
    catchup_requested: bool,
    unlocked_event: bool,
    network_event: bool,
    revoked_event: bool,
    inbound_sync_event: bool,
}

struct DaemonWakeSignal {
    state: Mutex<DaemonWakeState>,
    cv: Condvar,
}

fn daemon_wake_signal() -> &'static DaemonWakeSignal {
    static SIGNAL: OnceLock<DaemonWakeSignal> = OnceLock::new();
    SIGNAL.get_or_init(|| DaemonWakeSignal {
        state: Mutex::new(DaemonWakeState::default()),
        cv: Condvar::new(),
    })
}

pub fn notify_daemon_unlock() {
    let was_sleeping = global_gate().on_device_unlocked();
    log_gate(&format!(
        "Session unlocked -> gate reset to NEEDS_HEALTH_CHECK (wasSleeping={was_sleeping})"
    ));
    let sig = daemon_wake_signal();
    if let Ok(mut st) = sig.state.lock() {
        st.unlocked_event = true;
        st.catchup_requested = true;
        sig.cv.notify_all();
    }
}

pub fn notify_daemon_network_changed() {
    invalidate_subnet_cache();
    let sig = daemon_wake_signal();
    if let Ok(mut st) = sig.state.lock() {
        st.network_event = true;
        sig.cv.notify_all();
    }
}

pub fn notify_daemon_peer_revoked() {
    global_gate().on_peer_revoked();
    let sig = daemon_wake_signal();
    if let Ok(mut st) = sig.state.lock() {
        st.revoked_event = true;
        sig.cv.notify_all();
    }
}

fn notify_daemon_inbound_sync() {
    let sig = daemon_wake_signal();
    if let Ok(mut st) = sig.state.lock() {
        st.inbound_sync_event = true;
        sig.cv.notify_all();
    }
}

fn format_api_url(host_port: &str, path: &str) -> String {
    let clean_host = if host_port.trim().is_empty() {
        "unknown"
    } else {
        host_port.trim()
    };
    if path.starts_with('/') {
        format!("http://{clean_host}{path}")
    } else {
        format!("http://{clean_host}/{path}")
    }
}

fn log_api_requesting(method: &str, path: &str, target: &str, phase: &str, detail: Option<&str>) {
    let url = format_api_url(target, path);
    match detail.filter(|d| !d.trim().is_empty()) {
        Some(d) => eprintln!("apilogs requesting {method} {url} {phase} ({d})"),
        None => eprintln!("apilogs requesting {method} {url} {phase}"),
    }
}

fn log_api_listening(event: &str, detail: Option<&str>) {
    match detail.filter(|d| !d.trim().is_empty()) {
        Some(d) => eprintln!("apilogs listening {event} {d}"),
        None => eprintln!("apilogs listening {event}"),
    }
}

fn log_api_receiving(
    method: &str,
    path: &str,
    local_target: &str,
    remote: &str,
    status: &str,
    detail: Option<&str>,
) {
    let url = format_api_url(local_target, path);
    match detail.filter(|d| !d.trim().is_empty()) {
        Some(d) => eprintln!(
            "apilogs listening receiving {method} {url} from={remote} status={status} ({d})"
        ),
        None => {
            eprintln!("apilogs listening receiving {method} {url} from={remote} status={status}")
        }
    }
}

fn log_gate(msg: &str) {
    eprintln!("RamNotesSyncGate: {msg}");
}

pub fn check_health_once(host: &str, port: u16) -> bool {
    let target = format!("{host}:{port}");
    log_api_requesting("GET", "/health", &target, "START", None);

    let Ok(mut addrs) = target.to_socket_addrs() else {
        log_api_requesting("GET", "/health", &target, "FAIL", Some("invalid address"));
        return false;
    };
    let Some(sock_addr) = addrs.next() else {
        log_api_requesting("GET", "/health", &target, "FAIL", Some("no resolved addr"));
        return false;
    };

    let mut stream =
        match TcpStream::connect_timeout(&sock_addr, Duration::from_millis(HEALTH_CONNECT_TIMEOUT_MS))
        {
            Ok(s) => s,
            Err(e) => {
                log_api_requesting("GET", "/health", &target, "FAIL", Some(&e.to_string()));
                return false;
            }
        };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(HEALTH_READ_TIMEOUT_MS)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(HEALTH_READ_TIMEOUT_MS)));

    let req = format!("GET /health HTTP/1.1\r\nHost: {target}\r\nConnection: close\r\n\r\n");
    if let Err(e) = stream.write_all(req.as_bytes()).and_then(|_| stream.flush()) {
        log_api_requesting("GET", "/health", &target, "FAIL", Some(&e.to_string()));
        return false;
    }

    let raw_bytes = match read_bounded_stream(
        &mut stream,
        16 * 1024,
        Instant::now() + Duration::from_millis(HEALTH_READ_TIMEOUT_MS + 500),
    ) {
        Ok(b) => b,
        Err(e) => {
            log_api_requesting("GET", "/health", &target, "FAIL", Some(&e));
            return false;
        }
    };

    let Some(sep_pos) = raw_bytes.windows(4).position(|w| w == b"\r\n\r\n") else {
        log_api_requesting("GET", "/health", &target, "FAIL", Some("invalid headers"));
        return false;
    };
    let raw_headers = String::from_utf8_lossy(&raw_bytes[..sep_pos]);
    let status_line = raw_headers.lines().next().unwrap_or("");
    if !status_line.contains(" 200 ") {
        let msg = format!("status={status_line}");
        log_api_requesting("GET", "/health", &target, "FAIL", Some(&msg));
        return false;
    }
    let body_bytes = &raw_bytes[sep_pos + 4..];
    let ok = serde_json::from_slice::<serde_json::Value>(body_bytes)
        .ok()
        .map(|v| {
            v.get("ok").and_then(|x| x.as_bool()) == Some(true)
                && v.get("app").and_then(|x| x.as_str()) == Some("ram-notes")
        })
        .unwrap_or(false);
    let detail = format!("status={status_line} ok={ok}");
    log_api_requesting(
        "GET",
        "/health",
        &target,
        if ok { "DONE" } else { "FAIL" },
        Some(&detail),
    );
    ok
}

fn probe_health_with_retry(host: &str, port: u16) -> bool {
    let url = format_api_url(&format!("{host}:{port}"), "/health");
    let first = check_health_once(host, port);
    log_gate(&format!("GET {url} (attempt 1) -> ok={first}"));
    if first {
        return true;
    }
    std::thread::sleep(Duration::from_millis(HEALTH_RETRY_DELAY_MS));
    let second = check_health_once(host, port);
    log_gate(&format!("GET {url} (attempt 2) -> ok={second}"));
    second
}

fn client_nonce_cache() -> &'static NonceCache {
    static CACHE: OnceLock<NonceCache> = OnceLock::new();
    CACHE.get_or_init(NonceCache::new)
}

#[derive(Default)]
struct ConnTrackerState {
    total: usize,
    per_ip: HashMap<String, usize>,
}

struct ConnTracker {
    state: Mutex<ConnTrackerState>,
}

impl ConnTracker {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(ConnTrackerState::default()),
        })
    }

    fn try_acquire(self: &Arc<Self>, ip: &str) -> Option<ConnSlot> {
        let Ok(mut st) = self.state.lock() else {
            return None;
        };
        if st.total >= MAX_ACTIVE_SYNC_CONNS {
            return None;
        }
        let ip_count = st.per_ip.get(ip).copied().unwrap_or(0);
        if ip_count >= MAX_CONNS_PER_IP {
            return None;
        }
        st.total += 1;
        st.per_ip.insert(ip.to_string(), ip_count + 1);
        Some(ConnSlot {
            tracker: self.clone(),
            ip: ip.to_string(),
        })
    }
}

struct ConnSlot {
    tracker: Arc<ConnTracker>,
    ip: String,
}

impl Drop for ConnSlot {
    fn drop(&mut self) {
        if let Ok(mut st) = self.tracker.state.lock() {
            st.total = st.total.saturating_sub(1);
            if let Some(count) = st.per_ip.get_mut(&self.ip) {
                if *count <= 1 {
                    st.per_ip.remove(&self.ip);
                } else {
                    *count -= 1;
                }
            }
        }
    }
}

fn normalize_remote_ip(addr: SocketAddr) -> String {
    match addr.ip() {
        IpAddr::V4(v4) => v4.to_string(),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                v4.to_string()
            } else {
                v6.to_string()
            }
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
    // Allocate incrementally in 8 KB chunks so an unauthenticated peer sending a large
    // Content-Length header without body bytes cannot trigger an immediate multi-MB allocation.
    let mut out = Vec::with_capacity(count.min(16 * 1024));
    let mut chunk = [0u8; 8192];
    while out.len() < count {
        if Instant::now() > deadline {
            return None;
        }
        let remaining = count - out.len();
        let to_read = remaining.min(chunk.len());
        match reader.read(&mut chunk[..to_read]) {
            Ok(0) => return None,
            Ok(n) => out.extend_from_slice(&chunk[..n]),
            Err(_) => return None,
        }
    }
    Some(out)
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
    let (eph_priv_b64, eph_pub_b64url) = generate_ephemeral_ecdh_pair()?;
    set_meta(data_dir, "pairing_token", &tok);
    set_meta(data_dir, "pairing_expires_ms", &expires_ms.to_string());
    set_meta(data_dir, "pairing_eph_priv_b64", &eph_priv_b64);
    Ok(format!(
        "ramnotes://{local_ip}:{port}?id={}&pk={}&epk={eph_pub_b64url}&tok={tok}",
        id.device_id,
        id.public_key_b64url()
    ))
}

pub fn clear_pairing_session(data_dir: &Path) {
    delete_meta(data_dir, "pairing_token");
    delete_meta(data_dir, "pairing_expires_ms");
    delete_meta(data_dir, "pairing_eph_priv_b64");
}

pub fn detect_local_ip() -> String {
    if let Some(first_lan) = collect_active_lan_subnets().into_iter().next() {
        return first_lan.ip;
    }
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
    let conn_tracker = ConnTracker::new();
    let listener = TcpListener::bind(("0.0.0.0", port))
        .map_err(|e| format!("Failed to bind port {port}: {e}"))?;

    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_clone = stop_flag.clone();
    log_api_listening("START", Some(&format!("port={port}")));

    std::thread::spawn(move || {
        while !stop_clone.load(Ordering::Acquire) {
            match listener.accept() {
                Ok((mut stream, peer_addr)) => {
                    if stop_clone.load(Ordering::Acquire) {
                        break;
                    }
                    let remote = normalize_remote_ip(peer_addr);
                    let Some(slot) = conn_tracker.try_acquire(&remote) else {
                        log_api_receiving(
                            "ANY",
                            "*",
                            &format!("{}:{port}", detect_local_ip()),
                            &remote,
                            "503 Service Unavailable",
                            Some("busy"),
                        );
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
                Err(e) => {
                    log_api_listening("ERROR", Some(&format!("port={port} err={e}")));
                    break;
                }
            }
        }
        log_api_listening("STOP", Some(&format!("port={port}")));
    });

    Ok(SyncServerHandle { stop_flag, port })
}

struct PrecheckedSyncHeaders {
    dev_id: String,
    ts_ms: i64,
    nonce: String,
    sig: String,
    iv: String,
    pub_b64: String,
    shared_key_b64: String,
}

fn precheck_sync_headers(
    data_dir: &Path,
    headers: &HashMap<String, String>,
) -> Result<PrecheckedSyncHeaders, &'static str> {
    let dev_id = headers.get("x-device-id").map(String::as_str).unwrap_or("");
    let ts_str = headers.get("x-sync-ts").map(String::as_str).unwrap_or("");
    let nonce = headers.get("x-sync-nonce").map(String::as_str).unwrap_or("");
    let sig = headers.get("x-sync-sig").map(String::as_str).unwrap_or("");
    let enc = headers.get("x-sync-enc").map(String::as_str).unwrap_or("");
    let iv = headers.get("x-sync-iv").map(String::as_str).unwrap_or("");

    if dev_id.trim().is_empty() {
        return Err("missing device id");
    }
    let ts_ms: i64 = ts_str.parse().map_err(|_| "invalid timestamp")?;
    let current = now_ms();
    if (current - ts_ms).abs() > MAX_CLOCK_SKEW_MS {
        return Err("timestamp out of window");
    }
    if nonce.trim().is_empty() || nonce.len() > MAX_NONCE_LEN {
        return Err("invalid nonce");
    }
    if sig.trim().is_empty() {
        return Err("missing signature");
    }
    if enc != "aes-256-gcm" || iv.trim().is_empty() {
        return Err("encryption required");
    }
    let Some((pub_b64, shared_key_b64)) = get_trusted_peer_keys(data_dir, dev_id) else {
        return Err("untrusted device");
    };
    if shared_key_b64.is_empty() {
        return Err("shared key required (re-pair)");
    }
    Ok(PrecheckedSyncHeaders {
        dev_id: dev_id.to_string(),
        ts_ms,
        nonce: nonce.to_string(),
        sig: sig.to_string(),
        iv: iv.to_string(),
        pub_b64,
        shared_key_b64,
    })
}

fn verify_sync_sig_and_record_nonce(
    data_dir: &Path,
    pre: &PrecheckedSyncHeaders,
    body: &[u8],
    nonces: &NonceCache,
) -> Result<(), &'static str> {
    // Verify ECDSA signature BEFORE recording the nonce so unauthenticated traffic cannot
    // pollute SQLite/memory nonce caches or burn a legitimate peer's nonce.
    if !verify_signature(
        &pre.pub_b64,
        "REQ",
        "POST",
        "/sync",
        &pre.dev_id,
        pre.ts_ms,
        &pre.nonce,
        "aes-256-gcm",
        &pre.iv,
        body,
        &pre.sig,
    ) {
        return Err("invalid signature");
    }
    let current = now_ms();
    let scoped_nonce = format!("{}:{}", pre.dev_id, pre.nonce);
    if !nonces.check_and_record(&scoped_nonce, current)
        || !check_and_record_nonce_db(data_dir, &scoped_nonce, current, MAX_CLOCK_SKEW_MS * 2)
    {
        return Err("replayed nonce");
    }
    Ok(())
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
    let remote = stream
        .peer_addr()
        .map(normalize_remote_ip)
        .unwrap_or_else(|_| "unknown".to_string());
    let local_target = stream
        .local_addr()
        .map(|a| format!("{}:{}", a.ip(), a.port()))
        .unwrap_or_else(|_| format!("0.0.0.0:{DEFAULT_SYNC_PORT}"));

    if !is_peer_in_active_lan_subnet(&remote) {
        log_api_receiving(
            "ANY",
            "*",
            &local_target,
            &remote,
            "403 Forbidden",
            Some("outside active LAN/hotspot subnet"),
        );
        write_http_json(
            &mut stream,
            "403 Forbidden",
            r#"{"error":"forbidden outside active LAN/hotspot subnet"}"#,
            None,
        );
        return;
    }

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
            log_api_receiving(
                method,
                path,
                &local_target,
                &remote,
                "400 Bad Request",
                Some("header too large or timed out"),
            );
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
            log_api_receiving(
                method,
                path,
                &local_target,
                &remote,
                "400 Bad Request",
                Some("too many headers"),
            );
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
            log_api_receiving("GET", "/health", &local_target, &remote, "200 OK", None);
            write_http_json(&mut stream, "200 OK", r#"{"ok":true,"app":"ram-notes"}"#, None);
        }
        ("POST", "/pair") => {
            if content_length == 0 || content_length > MAX_PAIR_BODY_BYTES {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid body"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid body"}"#, None);
                return;
            }
            let active_tok = get_meta(data_dir, "pairing_token").unwrap_or_default();
            let expires_ms: i64 = get_meta(data_dir, "pairing_expires_ms")
                .and_then(|s| s.parse().ok())
                .unwrap_or(0);
            let eph_priv_b64 = get_meta(data_dir, "pairing_eph_priv_b64").unwrap_or_default();
            let current = now_ms();
            if active_tok.is_empty() || eph_priv_b64.is_empty() || current > expires_ms {
                clear_pairing_session(data_dir);
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("invalid or expired pairing token"),
                );
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"invalid or expired pairing token"}"#,
                    None,
                );
                return;
            }

            if headers.get("x-sync-enc").map(String::as_str) != Some("aes-256-gcm") {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("encrypted pairing required"),
                );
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
            let dev_id = headers.get("x-device-id").map(String::as_str).unwrap_or("");
            let ts_str = headers.get("x-sync-ts").map(String::as_str).unwrap_or("");
            let nonce = headers.get("x-sync-nonce").map(String::as_str).unwrap_or("");
            let sig = headers.get("x-sync-sig").map(String::as_str).unwrap_or("");
            let Ok(ts_ms) = ts_str.parse::<i64>() else {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("invalid timestamp"),
                );
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"invalid timestamp"}"#, None);
                return;
            };
            if (current - ts_ms).abs() > MAX_CLOCK_SKEW_MS {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("timestamp out of window"),
                );
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"timestamp out of window"}"#, None);
                return;
            }
            if dev_id.trim().is_empty()
                || nonce.trim().is_empty()
                || nonce.len() > MAX_NONCE_LEN
                || sig.trim().is_empty()
                || iv.trim().is_empty()
                || eph_pk.trim().is_empty()
            {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("missing pairing auth headers"),
                );
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"missing pairing auth headers"}"#,
                    None,
                );
                return;
            }

            let Ok(pair_key) = derive_ecdh_hkdf_aes_key_b64(
                &eph_priv_b64,
                eph_pk,
                active_tok.as_bytes(),
                b"ramnotes-pair-v1",
            ) else {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid pair eph key"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid pair eph key"}"#, None);
                return;
            };

            let Some(body) = read_exact_bounded(&mut reader, content_length, deadline) else {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("incomplete body"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"incomplete body"}"#, None);
                return;
            };
            let pair_aad = build_aes_aad("REQ", "POST", "/pair", dev_id, ts_ms, nonce);
            let plaintext = match decrypt_aes_gcm(&pair_key, iv, &body, pair_aad.as_bytes()) {
                Ok(pt) => pt,
                Err(_) => {
                    log_api_receiving(
                        "POST",
                        "/pair",
                        &local_target,
                        &remote,
                        "401 Unauthorized",
                        Some("pair decrypt failed"),
                    );
                    write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"pair decrypt failed"}"#, None);
                    return;
                }
            };

            let Ok(req) = serde_json::from_slice::<PairRequest>(&plaintext) else {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid json"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid json"}"#, None);
                return;
            };
            if req.token != active_tok {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("invalid or expired pairing token"),
                );
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"invalid or expired pairing token"}"#,
                    None,
                );
                return;
            }
            if req.device_id != dev_id || req.ecdh_public_key.trim() != eph_pk {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("device or ecdh key mismatch"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"device or ecdh key mismatch"}"#, None);
                return;
            }
            let Ok(pub_bytes) = B64_STD.decode(req.public_key.trim()) else {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid public key"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid public key"}"#, None);
                return;
            };
            if !is_valid_ecdsa_spki_b64(req.public_key.trim())
                || compute_device_id(&pub_bytes) != req.device_id
            {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid public key or device id mismatch"),
                );
                write_http_json(
                    &mut stream,
                    "400 Bad Request",
                    r#"{"error":"invalid public key or device id mismatch"}"#,
                    None,
                );
                return;
            }
            if !verify_signature(
                req.public_key.trim(),
                "REQ",
                "POST",
                "/pair",
                dev_id,
                ts_ms,
                nonce,
                "aes-256-gcm",
                iv,
                &body,
                sig,
            ) {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("invalid proof-of-possession signature"),
                );
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    r#"{"error":"invalid proof-of-possession signature"}"#,
                    None,
                );
                return;
            }
            if let Some((existing_pk, _)) = get_trusted_peer_keys(data_dir, &req.device_id) {
                if existing_pk.trim() != req.public_key.trim() {
                    log_api_receiving(
                        "POST",
                        "/pair",
                        &local_target,
                        &remote,
                        "409 Conflict",
                        Some("device id collision with existing trusted peer"),
                    );
                    write_http_json(
                        &mut stream,
                        "409 Conflict",
                        r#"{"error":"device id already bound to another key"}"#,
                        None,
                    );
                    return;
                }
            }
            let scoped_nonce = format!("{dev_id}:{nonce}");
            if !nonces.check_and_record(&scoped_nonce, current)
                || !check_and_record_nonce_db(data_dir, &scoped_nonce, current, MAX_CLOCK_SKEW_MS * 2)
            {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("replayed nonce"),
                );
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"replayed nonce"}"#, None);
                return;
            }

            let shared_key_b64 = match derive_ecdh_hkdf_aes_key_b64(
                &eph_priv_b64,
                eph_pk,
                active_tok.as_bytes(),
                b"ramnotes-shared-v1",
            ) {
                Ok(k) => k,
                Err(_) => {
                    log_api_receiving(
                        "POST",
                        "/pair",
                        &local_target,
                        &remote,
                        "400 Bad Request",
                        Some("ecdh key derivation failed"),
                    );
                    write_http_json(&mut stream, "400 Bad Request", r#"{"error":"ecdh key derivation failed"}"#, None);
                    return;
                }
            };
            // Consume one-time pairing session only after full authentication & key derivation succeed.
            clear_pairing_session(data_dir);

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
            if !remote.starts_with("127.") && remote != "unknown" {
                let peer_addr = format!("{remote}:{DEFAULT_SYNC_PORT}");
                set_meta(data_dir, "last_sync_peer", &peer_addr);
                set_meta(data_dir, &format!("peer_id_for:{peer_addr}"), &req.device_id);
            }
            global_gate().on_sync_succeeded();

            let resp = PairResponse {
                ok: true,
                device_id: identity.device_id.clone(),
                public_key: identity.public_key_b64(),
            };
            if let Ok(json) = serde_json::to_string(&resp) {
                log_api_receiving(
                    "POST",
                    "/pair",
                    &local_target,
                    &remote,
                    "200 OK",
                    Some(&format!("peer={}", req.device_id)),
                );
                write_http_json(
                    &mut stream,
                    "200 OK",
                    &json,
                    Some((identity, "POST", "/pair")),
                );
            }
        }
        ("POST", "/sync") => {
            if content_length == 0 || content_length > MAX_SYNC_BODY_BYTES {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid body size"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid body size"}"#, None);
                return;
            }
            let pre = match precheck_sync_headers(data_dir, &headers) {
                Ok(p) => p,
                Err(reason) => {
                    log_api_receiving(
                        "POST",
                        "/sync",
                        &local_target,
                        &remote,
                        "401 Unauthorized",
                        Some(reason),
                    );
                    write_http_json(
                        &mut stream,
                        "401 Unauthorized",
                        &format!(r#"{{"error":"{reason}"}}"#),
                        None,
                    );
                    return;
                }
            };
            let Some(body) = read_exact_bounded(&mut reader, content_length, deadline) else {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("incomplete body"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"incomplete body"}"#, None);
                return;
            };
            if let Err(reason) = verify_sync_sig_and_record_nonce(data_dir, &pre, &body, nonces) {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some(reason),
                );
                write_http_json(
                    &mut stream,
                    "401 Unauthorized",
                    &format!(r#"{{"error":"{reason}"}}"#),
                    None,
                );
                return;
            }

            let Ok(msg_key) = hkdf_derive_b64(&pre.shared_key_b64, pre.nonce.as_bytes(), b"ramnotes-sync-v1") else {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "401 Unauthorized",
                    Some("hkdf failed"),
                );
                write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"hkdf failed"}"#, None);
                return;
            };
            let req_aad = build_aes_aad("REQ", "POST", "/sync", &pre.dev_id, pre.ts_ms, &pre.nonce);
            let plaintext = match decrypt_aes_gcm(&msg_key, &pre.iv, &body, req_aad.as_bytes()) {
                Ok(pt) => pt,
                Err(_) => {
                    log_api_receiving(
                        "POST",
                        "/sync",
                        &local_target,
                        &remote,
                        "401 Unauthorized",
                        Some("decryption failed"),
                    );
                    write_http_json(&mut stream, "401 Unauthorized", r#"{"error":"decryption failed"}"#, None);
                    return;
                }
            };

            let Ok(remote_state) = serde_json::from_slice::<HotState>(&plaintext) else {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "400 Bad Request",
                    Some("invalid json"),
                );
                write_http_json(&mut stream, "400 Bad Request", r#"{"error":"invalid json"}"#, None);
                return;
            };
            let peer_id = pre.dev_id;
            let shared_key = pre.shared_key_b64;
            let local = load_state(data_dir);
            let merged = local.merge_with(&remote_state, now_ms());
            if !merged.same_sync_content(&local) {
                if save_state(data_dir, &merged).is_err() {
                    log_api_receiving(
                        "POST",
                        "/sync",
                        &local_target,
                        &remote,
                        "500 Internal Server Error",
                        Some("save failed"),
                    );
                    write_http_json(&mut stream, "500 Internal Server Error", r#"{"error":"save failed"}"#, None);
                    return;
                }
                on_merged();
            }
            set_meta(data_dir, "last_sync_peer_id", &peer_id);
            if !remote.starts_with("127.") && remote != "unknown" {
                let peer_addr = format!("{remote}:{DEFAULT_SYNC_PORT}");
                set_meta(data_dir, "last_sync_peer", &peer_addr);
                set_meta(data_dir, &format!("peer_id_for:{peer_addr}"), &peer_id);
            }
            global_gate().on_sync_succeeded();
            notify_daemon_inbound_sync();
            if let Ok(json) = serde_json::to_string(&merged) {
                log_api_receiving(
                    "POST",
                    "/sync",
                    &local_target,
                    &remote,
                    "200 OK",
                    Some(&format!(
                        "peer={peer_id} reqBytes={content_length} respBytes={}",
                        json.len()
                    )),
                );
                write_http_encrypted(
                    &mut stream,
                    "200 OK",
                    "POST",
                    "/sync",
                    json.as_bytes(),
                    identity,
                    Some(&shared_key),
                );
            }
        }
        _ => {
            log_api_receiving(
                method,
                path,
                &local_target,
                &remote,
                "404 Not Found",
                None,
            );
            write_http_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#, None);
        }
    }
}

fn write_http_encrypted(
    stream: &mut TcpStream,
    status: &str,
    method: &str,
    path: &str,
    plaintext: &[u8],
    identity: &DeviceIdentity,
    enc_key: Option<&str>,
) {
    let nonce = random_hex_16();
    let ts = now_ms();
    let (content_type, enc_name, iv_val, enc_headers, wire_body) = match enc_key {
        Some(k) => {
            let Ok(msg_key) = hkdf_derive_b64(k, nonce.as_bytes(), b"ramnotes-sync-v1") else {
                return;
            };
            let aad = build_aes_aad("RESP", method, path, &identity.device_id, ts, &nonce);
            match encrypt_aes_gcm(&msg_key, plaintext, aad.as_bytes()) {
                Ok((iv_b64, ct)) => (
                    "application/octet-stream",
                    "aes-256-gcm",
                    iv_b64.clone(),
                    format!("X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv_b64}\r\n"),
                    ct,
                ),
                Err(_) => return,
            }
        }
        None => ("application/json", "", String::new(), String::new(), plaintext.to_vec()),
    };

    let sig = identity.sign_payload("RESP", method, path, ts, &nonce, enc_name, &iv_val, &wire_body);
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
    sign_ctx: Option<(&DeviceIdentity, &str, &str)>,
) {
    let mut extra_headers = String::new();
    if let Some((id, method, path)) = sign_ctx {
        let ts = now_ms();
        let nonce = random_hex_16();
        let sig = id.sign_payload("RESP", method, path, ts, &nonce, "", "", body.as_bytes());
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
    let Some((host, port)) = parse_peer_host_port(peer_addr) else {
        return Err(format!("Invalid peer address {peer_addr}"));
    };
    let addr = format!("{host}:{port}");
    if !is_peer_in_active_lan_subnet(&host) {
        log_gate(&format!(
            "Manual/sync blocked: no active Wi-Fi/Hotspot subnet matches {host}"
        ));
        return Err(format!(
            "Connect to Wi-Fi or Hotspot matching {host} subnet first"
        ));
    }

    let res = execute_sync_with_peer(data_dir, &addr, local);
    if res.is_ok() {
        global_gate().on_sync_succeeded();
    } else {
        global_gate().on_sync_failed();
    }
    log_gate(&format!(
        "Sync POST {} -> ok={} gate={}",
        format_api_url(&addr, "/sync"),
        res.is_ok(),
        global_gate().current_state().as_str()
    ));
    res
}

fn execute_sync_with_peer(
    data_dir: &Path,
    addr: &str,
    local: &HotState,
) -> Result<HotState, String> {
    let identity = DeviceIdentity::load_or_create(data_dir)?;

    let sock_addr = addr
        .to_socket_addrs()
        .map_err(|e| format!("Invalid address {addr}: {e}"))?
        .next()
        .ok_or_else(|| format!("Could not resolve {addr}"))?;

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
    let ts = now_ms();
    let msg_key = hkdf_derive_b64(&target_peer, nonce.as_bytes(), b"ramnotes-sync-v1")?;
    let req_aad = build_aes_aad("REQ", "POST", "/sync", &identity.device_id, ts, &nonce);
    let (iv_b64, wire_body) = encrypt_aes_gcm(&msg_key, &plaintext_body, req_aad.as_bytes())?;
    let content_type = "application/octet-stream";
    let enc_headers = format!("X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv_b64}\r\n");

    let sig = identity.sign_payload(
        "REQ",
        "POST",
        "/sync",
        ts,
        &nonce,
        "aes-256-gcm",
        &iv_b64,
        &wire_body,
    );
    let req_head = format!(
        "POST /sync HTTP/1.1\r\nHost: {addr}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\n{enc_headers}X-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\nConnection: close\r\n\r\n",
        wire_body.len(),
        identity.device_id
    );

    log_api_requesting(
        "POST",
        "/sync",
        addr,
        "START",
        Some(&format!("bytes={}", wire_body.len())),
    );

    let mut stream = match TcpStream::connect_timeout(&sock_addr, Duration::from_secs(3)) {
        Ok(s) => s,
        Err(e) => {
            let msg = format!("Could not connect to {addr}: {e}");
            log_api_requesting("POST", "/sync", addr, "FAIL", Some(&msg));
            return Err(msg);
        }
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    if let Err(e) = stream
        .write_all(req_head.as_bytes())
        .and_then(|_| stream.write_all(&wire_body))
        .and_then(|_| stream.flush())
    {
        let msg = e.to_string();
        log_api_requesting("POST", "/sync", addr, "FAIL", Some(&msg));
        return Err(msg);
    }

    let raw_bytes = match read_bounded_stream(
        &mut stream,
        MAX_SYNC_BODY_BYTES + 64 * 1024,
        Instant::now() + Duration::from_secs(10),
    ) {
        Ok(b) => b,
        Err(e) => {
            log_api_requesting("POST", "/sync", addr, "FAIL", Some(&e));
            return Err(e);
        }
    };
    let Some(sep_pos) = raw_bytes.windows(4).position(|w| w == b"\r\n\r\n") else {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("invalid HTTP response"));
        return Err("Invalid HTTP response from peer".to_string());
    };
    let raw_headers = String::from_utf8_lossy(&raw_bytes[..sep_pos]).to_string();
    let resp_body = &raw_bytes[sep_pos + 4..];

    let status_line = raw_headers.lines().next().unwrap_or("");
    if !status_line.contains(" 200 ") {
        let detail = format!("status={status_line}");
        log_api_requesting("POST", "/sync", addr, "FAIL", Some(&detail));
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
            log_api_requesting("POST", "/sync", addr, "FAIL", Some("peer device mismatch"));
            return Err("Peer device mismatch (scan QR to pair)".to_string());
        }
    }
    if let Some(ref exp_id) = expected_peer_id {
        if !peer_id.is_empty() && peer_id != exp_id && get_trusted_peer_keys(data_dir, peer_id).is_none() {
            log_api_requesting("POST", "/sync", addr, "FAIL", Some("peer device mismatch"));
            return Err("Peer device mismatch (scan QR to pair)".to_string());
        }
    }
    let Some(resp_ts) = resp_headers.get("x-sync-ts").and_then(|s| s.parse::<i64>().ok()) else {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("missing peer timestamp"));
        return Err("Missing peer timestamp".to_string());
    };
    let resp_now = now_ms();
    if (resp_now - resp_ts).abs() > MAX_CLOCK_SKEW_MS {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("peer timestamp out of window"));
        return Err("Peer response timestamp out of window".to_string());
    }
    let resp_nonce = resp_headers.get("x-sync-nonce").map(String::as_str).unwrap_or("");
    if resp_nonce.trim().is_empty() || resp_nonce.len() > MAX_NONCE_LEN {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("invalid peer nonce"));
        return Err("Invalid peer response nonce".to_string());
    }
    let resp_sig = resp_headers.get("x-sync-sig").map(String::as_str).unwrap_or("");
    let iv = resp_headers.get("x-sync-iv").map(String::as_str).unwrap_or("");
    let resp_enc = resp_headers.get("x-sync-enc").map(String::as_str).unwrap_or("");
    if resp_enc != "aes-256-gcm" || iv.is_empty() {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("unencrypted response"));
        return Err("Peer response was not encrypted".to_string());
    }
    let Some((pub_b64, shared_key)) = get_trusted_peer_keys(data_dir, peer_id) else {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("untrusted peer"));
        return Err("Peer device is not in trusted_peers (scan QR to pair)".to_string());
    };
    if shared_key.is_empty() {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("missing shared key"));
        return Err("Trusted peer lacks shared encryption key (re-pair via QR)".to_string());
    }
    // Verify signature BEFORE recording nonce in memory/SQLite.
    if !verify_signature(
        &pub_b64,
        "RESP",
        "POST",
        "/sync",
        peer_id,
        resp_ts,
        resp_nonce,
        resp_enc,
        iv,
        resp_body,
        resp_sig,
    ) {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("invalid peer signature"));
        return Err("Peer response signature verification failed".to_string());
    }
    let scoped_resp_nonce = format!("{peer_id}:{resp_nonce}");
    if !client_nonce_cache().check_and_record(&scoped_resp_nonce, resp_now)
        || !check_and_record_nonce_db(data_dir, &scoped_resp_nonce, resp_now, MAX_CLOCK_SKEW_MS * 2)
    {
        log_api_requesting("POST", "/sync", addr, "FAIL", Some("replayed nonce"));
        return Err("Replayed peer response nonce".to_string());
    }

    let resp_msg_key = hkdf_derive_b64(&shared_key, resp_nonce.as_bytes(), b"ramnotes-sync-v1")?;
    let resp_aad = build_aes_aad("RESP", "POST", "/sync", peer_id, resp_ts, resp_nonce);
    let resp_plaintext = match decrypt_aes_gcm(&resp_msg_key, iv, resp_body, resp_aad.as_bytes()) {
        Ok(pt) => pt,
        Err(e) => {
            log_api_requesting("POST", "/sync", addr, "FAIL", Some(&e));
            return Err(e);
        }
    };

    set_meta(data_dir, "last_sync_peer_id", peer_id);
    set_meta(data_dir, &format!("peer_id_for:{addr}"), peer_id);
    let remote: HotState = serde_json::from_slice(&resp_plaintext)
        .map_err(|e| format!("Failed to parse peer state: {e}"))?;
    log_api_requesting(
        "POST",
        "/sync",
        addr,
        "DONE",
        Some(&format!(
            "status={status_line} peer={peer_id} respBytes={}",
            resp_plaintext.len()
        )),
    );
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
            log_api_listening("ERROR", Some(&format!("port={DEFAULT_SYNC_PORT} err={e}")));
            eprintln!("ram-notes daemon: failed to bind {DEFAULT_SYNC_PORT}: {e}");
            std::process::exit(1);
        }
    };
    log_api_listening("START", Some(&format!("port={DEFAULT_SYNC_PORT}")));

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
        let mut last_disk_fp = disk_md_fingerprint_conn(&conn, &watch_dir);
        let mut seen_remote_seq = seq_watch.load(Ordering::Acquire);
        let mut pending_push = false;
        let mut last_blocked_subnet_host: Option<String> = None;

        let initial_peer = get_meta_conn(&conn, "last_sync_peer").unwrap_or_default();
        let initial_host = parse_peer_host_port(&initial_peer).map(|(h, _)| h);
        let mut matching_lan_active = initial_host
            .as_deref()
            .map(is_peer_in_active_lan_subnet)
            .unwrap_or(false);
        let mut attempt_sync_now = matching_lan_active;
        log_gate(&format!(
            "Connection gate initialized (state={}, matchingLan={matching_lan_active})",
            global_gate().current_state().as_str()
        ));

        let wake = daemon_wake_signal();
        loop {
            let (unlocked_ev, network_ev, revoked_ev, wake_catchup, inbound_ev) = {
                if let Ok(mut guard) = wake.state.lock() {
                    let has_pending_signal = guard.catchup_requested
                        || guard.unlocked_event
                        || guard.network_event
                        || guard.revoked_event
                        || guard.inbound_sync_event;
                    if !attempt_sync_now && !has_pending_signal {
                        let (g, _) = wake
                            .cv
                            .wait_timeout(guard, Duration::from_millis(500))
                            .unwrap_or_else(|e| e.into_inner());
                        guard = g;
                    }
                    let res = (
                        guard.unlocked_event,
                        guard.network_event,
                        guard.revoked_event,
                        guard.catchup_requested,
                        guard.inbound_sync_event,
                    );
                    guard.unlocked_event = false;
                    guard.network_event = false;
                    guard.revoked_event = false;
                    guard.catchup_requested = false;
                    guard.inbound_sync_event = false;
                    res
                } else {
                    std::thread::sleep(Duration::from_millis(500));
                    (false, false, false, false, false)
                }
            };

            if revoked_ev {
                pending_push = false;
                attempt_sync_now = false;
                last_blocked_subnet_host = None;
                matching_lan_active = false;
            }
            if inbound_ev {
                pending_push = false;
            }
            if unlocked_ev || wake_catchup {
                attempt_sync_now = true;
                last_blocked_subnet_host = None;
            }

            let cur_disk_fp = disk_md_fingerprint_conn(&conn, &watch_dir);
            if cur_disk_fp != last_disk_fp {
                let _ = load_state(&watch_dir);
                last_disk_fp = disk_md_fingerprint_conn(&conn, &watch_dir);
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
                    attempt_sync_now = true;
                }
            }

            let peer = get_meta_conn(&conn, "last_sync_peer")
                .map(|p| p.trim().to_string())
                .filter(|p| !p.is_empty());
            let parsed_peer = peer.as_deref().and_then(parse_peer_host_port);

            if network_ev {
                if let Some((ref host, _)) = parsed_peer {
                    let now_matching = is_peer_in_active_lan_subnet(host);
                    if now_matching {
                        let edge = !matching_lan_active;
                        matching_lan_active = true;
                        last_blocked_subnet_host = None;
                        if edge && global_gate().on_matching_network_connected() {
                            log_gate(
                                "Matching Wi-Fi/Hotspot connected -> scheduling immediate health/sync check",
                            );
                            attempt_sync_now = true;
                        }
                    } else if matching_lan_active {
                        matching_lan_active = false;
                        global_gate().on_matching_network_lost();
                        log_gate(&format!(
                            "Matching Wi-Fi/Hotspot lost -> gate={}",
                            global_gate().current_state().as_str()
                        ));
                    }
                } else {
                    matching_lan_active = false;
                }
            }

            if attempt_sync_now {
                attempt_sync_now = false;
                let Some(peer_str) = peer else {
                    pending_push = false;
                    global_gate().on_peer_revoked();
                    continue;
                };
                let Some((host, port)) = parsed_peer else {
                    pending_push = false;
                    global_gate().on_peer_revoked();
                    continue;
                };
                if list_trusted_peers(&watch_dir).is_empty() {
                    pending_push = false;
                    global_gate().on_peer_revoked();
                    continue;
                }

                let subnet_matches = is_peer_in_active_lan_subnet(&host);
                matching_lan_active = subnet_matches;
                if !subnet_matches {
                    if last_blocked_subnet_host.as_deref() != Some(host.as_str()) {
                        log_gate(&format!(
                            "Auto-sync blocked: no active Wi-Fi/Hotspot subnet matches {host}"
                        ));
                        last_blocked_subnet_host = Some(host);
                    }
                    let _ = global_gate().ensure_ready_for_auto_sync("", 0, false);
                    continue;
                }
                last_blocked_subnet_host = None;

                let prev_state = global_gate().current_state();
                if !global_gate().ensure_ready_for_auto_sync(&host, port, true) {
                    if prev_state != SyncGateState::SleepingUntilUnlock {
                        log_gate(&format!(
                            "Auto-sync blocked by gate (state={})",
                            global_gate().current_state().as_str()
                        ));
                    }
                    continue;
                }

                let local = load_state(&watch_dir);
                match sync_with_peer(&watch_dir, &peer_str, &local) {
                    Ok(merged) => {
                        pending_push = false;
                        if !merged.same_sync_content(&local) {
                            let new_seq = seq_watch.fetch_add(1, Ordering::AcqRel) + 1;
                            seen_remote_seq = new_seq;
                            let _ = save_state(&watch_dir, &merged);
                            last_disk_fp = disk_md_fingerprint_conn(&conn, &watch_dir);
                            wp_watch.request_refresh(true);
                        }
                    }
                    Err(_) => {
                        // sync_with_peer already moved global_gate() to SleepingUntilUnlock;
                        // pending_push stays true so next unlock/reconnect pushes automatically.
                    }
                }
            }
            let _ = pending_push;
        }
    });

    let conn_tracker = ConnTracker::new();
    for incoming in listener.incoming() {
        let Ok(mut stream) = incoming else { continue };
        let remote = stream
            .peer_addr()
            .map(normalize_remote_ip)
            .unwrap_or_else(|_| "unknown".to_string());
        let Some(slot) = conn_tracker.try_acquire(&remote) else {
            log_api_receiving(
                "ANY",
                "*",
                &format!("{}:{DEFAULT_SYNC_PORT}", detect_local_ip()),
                &remote,
                "503 Service Unavailable",
                Some("busy"),
            );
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
    log_api_listening("STOP", Some(&format!("port={DEFAULT_SYNC_PORT}")));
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
    use std::sync::atomic::AtomicUsize;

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
        let uri = create_pairing_uri(&base, "127.0.0.1", 47474).unwrap();
        assert!(uri.contains("epk="));
        let tok = get_meta(&base, "pairing_token").unwrap();

        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let handle = start_sync_server(port, base.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(40));

        // 1) Plaintext /pair must return 401 AND must NOT burn the pairing token
        let mut s1 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let body = format!(
            r#"{{"deviceId":"{}","label":"X","publicKey":"{}","token":"{tok}"}}"#,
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
        assert_eq!(get_meta(&base, "pairing_token").as_deref(), Some(tok.as_str()));

        // 2) Signed /sync with empty shared_key must return 401 and NOT insert into seen_nonces
        let ts = now_ms();
        let nonce = random_hex_16();
        let sig = id_cli.sign_payload("REQ", "POST", "/sync", ts, &nonce, "aes-256-gcm", "AAAA", b"{}");
        let mut s2 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(
            s2,
            "POST /sync HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\nX-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: AAAA\r\nX-Device-Id: {}\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {nonce}\r\nX-Sync-Sig: {sig}\r\n\r\n{{}}",
            id_cli.device_id
        )
        .unwrap();
        let mut resp2 = String::new();
        s2.read_to_string(&mut resp2).unwrap();
        assert!(resp2.contains("401 Unauthorized"));
        assert!(!resp2.contains(&id_srv.device_id));

        // 3) Unused GET /state endpoint must return 404
        let mut s3 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(s3, "GET /state HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").unwrap();
        let mut resp3 = String::new();
        s3.read_to_string(&mut resp3).unwrap();
        assert!(resp3.contains("404 Not Found"));

        // 4) Unauthenticated /sync with fake nonce must NOT record nonce in seen_nonces DB
        let fake_nonce = random_hex_16();
        let mut s4 = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(
            s4,
            "POST /sync HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\nX-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: AAAA\r\nX-Device-Id: untrusted_dev\r\nX-Sync-Ts: {ts}\r\nX-Sync-Nonce: {fake_nonce}\r\nX-Sync-Sig: badsig\r\n\r\n{{}}"
        )
        .unwrap();
        let mut resp4 = String::new();
        s4.read_to_string(&mut resp4).unwrap();
        assert!(resp4.contains("401 Unauthorized"));
        let conn = open_db(&base).unwrap();
        let count: i64 = conn
            .query_row("SELECT COUNT(*) FROM seen_nonces", [], |r| r.get(0))
            .unwrap();
        assert_eq!(count, 0);

        handle.stop();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn authenticated_pairing_uses_ephemeral_ecdh_and_verifies_pop_signature() {
        let base = std::env::temp_dir().join(format!("ram_notes_pair_e2e_{}", now_ms()));
        let dir_srv = base.join("srv");
        let dir_cli = base.join("cli");
        let _ = std::fs::remove_dir_all(&base);

        let id_srv = DeviceIdentity::load_or_create(&dir_srv).unwrap();
        let id_cli = DeviceIdentity::load_or_create(&dir_cli).unwrap();
        let uri = create_pairing_uri(&dir_srv, "127.0.0.1", 47474).unwrap();
        let query = uri.split_once('?').unwrap().1;
        let params: HashMap<&str, &str> = query
            .split('&')
            .filter_map(|kv| kv.split_once('='))
            .collect();
        let epk_std = crate::crypto::decode_b64url_to_std(params["epk"]).unwrap();
        let tok = params["tok"];

        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let handle = start_sync_server(port, dir_srv.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(40));

        let (cli_eph_sk, cli_eph_pk_url) = generate_ephemeral_ecdh_pair().unwrap();
        let cli_eph_pk_std = crate::crypto::decode_b64url_to_std(&cli_eph_pk_url).unwrap();
        let pair_key = derive_ecdh_hkdf_aes_key_b64(
            &cli_eph_sk,
            &epk_std,
            tok.as_bytes(),
            b"ramnotes-pair-v1",
        )
        .unwrap();
        let expected_shared = derive_ecdh_hkdf_aes_key_b64(
            &cli_eph_sk,
            &epk_std,
            tok.as_bytes(),
            b"ramnotes-shared-v1",
        )
        .unwrap();

        let req_json = serde_json::json!({
            "deviceId": id_cli.device_id,
            "label": "Android",
            "publicKey": id_cli.public_key_b64(),
            "ecdhPublicKey": cli_eph_pk_std,
            "token": tok,
        })
        .to_string();

        // Attempt 1: valid encryption & token, but wrong PoP signature -> must fail 401 and keep token
        let ts1 = now_ms();
        let nonce1 = random_hex_16();
        let aad1 = build_aes_aad("REQ", "POST", "/pair", &id_cli.device_id, ts1, &nonce1);
        let (iv1, ct1) = encrypt_aes_gcm(&pair_key, req_json.as_bytes(), aad1.as_bytes()).unwrap();
        let bad_sig = id_srv.sign_payload("REQ", "POST", "/pair", ts1, &nonce1, "aes-256-gcm", &iv1, &ct1);
        let mut s_bad = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(
            s_bad,
            "POST /pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: {}\r\nX-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv1}\r\nX-Sync-Eph-Pk: {cli_eph_pk_std}\r\nX-Device-Id: {}\r\nX-Sync-Ts: {ts1}\r\nX-Sync-Nonce: {nonce1}\r\nX-Sync-Sig: {bad_sig}\r\nConnection: close\r\n\r\n",
            ct1.len(),
            id_cli.device_id
        )
        .unwrap();
        s_bad.write_all(&ct1).unwrap();
        let mut resp_bad = String::new();
        s_bad.read_to_string(&mut resp_bad).unwrap();
        assert!(resp_bad.contains("401 Unauthorized"));

        // Attempt 2: valid PoP signature -> succeeds 200 OK and consumes pairing session
        let ts2 = now_ms();
        let nonce2 = random_hex_16();
        let aad2 = build_aes_aad("REQ", "POST", "/pair", &id_cli.device_id, ts2, &nonce2);
        let (iv2, ct2) = encrypt_aes_gcm(&pair_key, req_json.as_bytes(), aad2.as_bytes()).unwrap();
        let good_sig = id_cli.sign_payload("REQ", "POST", "/pair", ts2, &nonce2, "aes-256-gcm", &iv2, &ct2);
        let mut s_ok = TcpStream::connect(("127.0.0.1", port)).unwrap();
        write!(
            s_ok,
            "POST /pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: {}\r\nX-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: {iv2}\r\nX-Sync-Eph-Pk: {cli_eph_pk_std}\r\nX-Device-Id: {}\r\nX-Sync-Ts: {ts2}\r\nX-Sync-Nonce: {nonce2}\r\nX-Sync-Sig: {good_sig}\r\nConnection: close\r\n\r\n",
            ct2.len(),
            id_cli.device_id
        )
        .unwrap();
        s_ok.write_all(&ct2).unwrap();
        let mut resp_ok = String::new();
        s_ok.read_to_string(&mut resp_ok).unwrap();
        assert!(resp_ok.contains("200 OK"));
        assert!(get_meta(&dir_srv, "pairing_token").is_none());
        assert!(get_meta(&dir_srv, "pairing_eph_priv_b64").is_none());

        let (_, stored_sk) = get_trusted_peer_keys(&dir_srv, &id_cli.device_id).unwrap();
        assert_eq!(stored_sk, expected_shared);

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

    #[test]
    fn subnet_matcher_parses_ip_output_and_filters_containers() {
        let sample = "\
1: lo    inet 127.0.0.1/8 scope host lo\\       valid_lft forever preferred_lft forever
2: wlo1    inet 192.168.1.20/24 brd 192.168.1.255 scope global dynamic wlo1\\       valid_lft 86146sec preferred_lft 86146sec
3: podman0    inet 10.88.0.1/16 brd 10.88.255.255 scope global podman0\\       valid_lft forever preferred_lft forever
4: usb0    inet 192.168.42.10/24 brd 192.168.42.255 scope global usb0\\       valid_lft forever preferred_lft forever
5: tun0    inet 10.0.0.2/24 scope global tun0\\       valid_lft forever preferred_lft forever
";
        let subnets = parse_ip_addr_output(sample);
        assert_eq!(
            subnets,
            vec![
                LocalIpv4Subnet {
                    ip: "192.168.1.20".into(),
                    prefix_len: 24,
                },
                LocalIpv4Subnet {
                    ip: "192.168.42.10".into(),
                    prefix_len: 24,
                },
            ]
        );
        assert!(matches_any_subnet("192.168.1.55", &subnets));
        assert!(matches_any_subnet("192.168.42.129", &subnets));
        assert!(!matches_any_subnet("10.88.0.5", &subnets));
        assert!(!matches_any_subnet("10.0.0.1", &subnets));
        assert!(!matches_any_subnet("192.168.2.5", &subnets));
        assert!(is_loopback_host("127.0.0.1"));
        assert!(!is_allowed_lan_interface_name("podman0"));
        assert!(!is_allowed_lan_interface_name("docker0"));
        assert!(is_allowed_lan_interface_name("wlo1"));
        assert!(is_allowed_lan_interface_name("enp0s3"));
    }

    #[test]
    fn sync_connection_gate_sleeps_until_unlock_or_network_reconnect() {
        use std::sync::atomic::AtomicBool;
        let probes = AtomicUsize::new(0);
        let server_alive = AtomicBool::new(false);
        let gate = SyncConnectionGate::new(|_, _| {
            probes.fetch_add(1, Ordering::SeqCst);
            server_alive.load(Ordering::SeqCst)
        });

        // Mismatched subnet -> 0 probes
        assert!(!gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, false));
        assert_eq!(probes.load(Ordering::SeqCst), 0);
        assert_eq!(gate.current_state(), SyncGateState::NeedsHealthCheck);

        // Matched subnet, server offline -> 1 probe, then SLEEPING_UNTIL_UNLOCK
        assert!(!gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, true));
        assert_eq!(probes.load(Ordering::SeqCst), 1);
        assert_eq!(gate.current_state(), SyncGateState::SleepingUntilUnlock);

        // Repeated calls while sleeping -> 0 probes
        assert!(!gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, true));
        assert!(!gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, true));
        assert_eq!(probes.load(Ordering::SeqCst), 1);

        // Unlock wakes gate -> probes once; server live -> ALIVE
        server_alive.store(true, Ordering::SeqCst);
        assert!(gate.on_device_unlocked());
        assert!(gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, true));
        assert_eq!(probes.load(Ordering::SeqCst), 2);
        assert_eq!(gate.current_state(), SyncGateState::Alive);

        // Mid-session sync fail -> sleeps until matching network reconnect
        gate.on_sync_failed();
        assert_eq!(gate.current_state(), SyncGateState::SleepingUntilUnlock);
        assert!(gate.on_matching_network_connected());
        assert!(gate.ensure_ready_for_auto_sync("192.168.1.2", 47474, true));
        assert_eq!(probes.load(Ordering::SeqCst), 3);
    }

    #[test]
    fn health_endpoint_probe_succeeds_against_local_server() {
        let base = std::env::temp_dir().join(format!("ram_notes_health_{}", now_ms()));
        let _ = std::fs::remove_dir_all(&base);
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);

        let handle = start_sync_server(port, base.clone(), Arc::new(|| {})).unwrap();
        std::thread::sleep(Duration::from_millis(40));

        assert!(check_health_once("127.0.0.1", port));
        handle.stop();
        let _ = std::fs::remove_dir_all(&base);
    }
}
