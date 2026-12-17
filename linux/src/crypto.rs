use base64::engine::general_purpose::{STANDARD as B64_STD, URL_SAFE_NO_PAD as B64_URL};
use base64::Engine;
use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{DerSignature, SigningKey, VerifyingKey};
use p256::pkcs8::{DecodePrivateKey, DecodePublicKey, EncodePrivateKey, EncodePublicKey};
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::Mutex;

pub const KEY_FILE: &str = "device_key.pkcs8";
pub const MAX_CLOCK_SKEW_MS: i64 = 30_000;

#[derive(Clone)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub public_key_spki: Vec<u8>,
    signing_key: SigningKey,
}

impl DeviceIdentity {
    pub fn load_or_create(data_dir: &Path) -> Result<Self, String> {
        let _ = fs::create_dir_all(data_dir);
        let key_path = data_dir.join(KEY_FILE);
        let signing_key = if key_path.exists() {
            let der = fs::read(&key_path).map_err(|e| format!("Read key failed: {e}"))?;
            SigningKey::from_pkcs8_der(&der).map_err(|e| format!("Parse key failed: {e}"))?
        } else {
            let sk = SigningKey::random(&mut OsRng);
            let der = sk
                .to_pkcs8_der()
                .map_err(|e| format!("Encode key failed: {e}"))?;
            fs::write(&key_path, der.as_bytes()).map_err(|e| format!("Write key failed: {e}"))?;
            let _ = fs::set_permissions(&key_path, fs::Permissions::from_mode(0o600));
            sk
        };

        let vk = signing_key.verifying_key();
        let spki = vk
            .to_public_key_der()
            .map_err(|e| format!("SPKI encode failed: {e}"))?
            .to_vec();
        let device_id = compute_device_id(&spki);

        Ok(Self {
            device_id,
            public_key_spki: spki,
            signing_key,
        })
    }

    pub fn public_key_b64(&self) -> String {
        B64_STD.encode(&self.public_key_spki)
    }

    pub fn public_key_b64url(&self) -> String {
        B64_URL.encode(&self.public_key_spki)
    }

    pub fn sign_payload(&self, ts_ms: i64, nonce: &str, body: &[u8]) -> String {
        let msg = build_signing_message(ts_ms, nonce, body);
        let sig: DerSignature = self.signing_key.sign(msg.as_bytes());
        B64_STD.encode(sig.as_bytes())
    }
}

pub fn compute_device_id(spki_der: &[u8]) -> String {
    let digest = Sha256::digest(spki_der);
    hex_encode(&digest)[..16].to_string()
}

pub fn sha256_hex(data: &[u8]) -> String {
    let digest = Sha256::digest(data);
    hex_encode(&digest)
}

pub fn build_signing_message(ts_ms: i64, nonce: &str, body: &[u8]) -> String {
    format!("{ts_ms}:{nonce}:{}", sha256_hex(body))
}

pub fn verify_signature(
    spki_b64: &str,
    ts_ms: i64,
    nonce: &str,
    body: &[u8],
    sig_b64: &str,
) -> bool {
    let Ok(spki_bytes) = B64_STD.decode(spki_b64.trim()) else {
        return false;
    };
    let Ok(vk) = VerifyingKey::from_public_key_der(&spki_bytes) else {
        return false;
    };
    let Ok(sig_bytes) = B64_STD.decode(sig_b64.trim()) else {
        return false;
    };
    let Ok(sig) = DerSignature::from_bytes(&sig_bytes) else {
        return false;
    };
    let msg = build_signing_message(ts_ms, nonce, body);
    vk.verify(msg.as_bytes(), &sig).is_ok()
}

pub fn decode_b64url_to_std(b64url: &str) -> Option<String> {
    let bytes = B64_URL.decode(b64url.trim()).ok()?;
    Some(B64_STD.encode(bytes))
}

pub fn random_hex_16() -> String {
    let mut bytes = [0u8; 16];
    OsRng.fill_bytes(&mut bytes);
    hex_encode(&bytes)
}

fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

pub struct NonceCache {
    seen: Mutex<HashMap<String, i64>>,
}

impl NonceCache {
    pub fn new() -> Self {
        Self {
            seen: Mutex::new(HashMap::new()),
        }
    }

    pub fn check_and_record(&self, nonce: &str, now_ms: i64) -> bool {
        if nonce.trim().is_empty() {
            return false;
        }
        let Ok(mut map) = self.seen.lock() else {
            return false;
        };
        map.retain(|_, ts| now_ms - *ts <= MAX_CLOCK_SKEW_MS * 2);
        if map.contains_key(nonce) {
            return false;
        }
        map.insert(nonce.to_string(), now_ms);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn sign_and_verify_roundtrip_and_replay_block() {
        let dir = std::env::temp_dir().join(format!(
            "ram_notes_crypto_test_{}",
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let id = DeviceIdentity::load_or_create(&dir).expect("create identity");
        assert_eq!(id.device_id.len(), 16);

        let body = br#"{"hello":"world"}"#;
        let ts = 1_700_000_000_000i64;
        let nonce = random_hex_16();
        let sig = id.sign_payload(ts, &nonce, body);

        assert!(verify_signature(&id.public_key_b64(), ts, &nonce, body, &sig));
        assert!(!verify_signature(&id.public_key_b64(), ts, &nonce, b"tampered", &sig));

        let cache = NonceCache::new();
        assert!(cache.check_and_record(&nonce, ts));
        assert!(!cache.check_and_record(&nonce, ts + 1000));

        let _ = fs::remove_dir_all(&dir);
    }
}
