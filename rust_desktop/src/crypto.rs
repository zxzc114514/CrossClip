use aes_gcm::{
    aead::{Aead, KeyInit, Payload},
    Aes256Gcm, Nonce,
};
use base64::{
    engine::general_purpose::{STANDARD as BASE64, URL_SAFE_NO_PAD as BASE64URL},
    Engine as _,
};
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::{Digest, Sha256};

pub const HKDF_SALT: &[u8] = b"CrossClip-v2-HKDF-Salt";
pub const DOMAIN_AUTH: &[u8] = b"crossclip-v2-auth";
pub const DOMAIN_CLIP: &[u8] = b"crossclip-v2-clip";
pub const DOMAIN_RESP: &[u8] = b"crossclip-v2-resp";

/// 端点绑定 AAD，彻底阻断 /heartbeat、/auth、/events 之间的跨端点重放
pub const AAD_AUTH_HANDSHAKE: &[u8] = b"crossclip:v2:auth:POST:/auth";
pub const AAD_AUTH_HEARTBEAT: &[u8] = b"crossclip:v2:auth:POST:/heartbeat";
pub const AAD_AUTH_EVENTS: &[u8] = b"crossclip:v2:auth:GET:/events";
pub const AAD_RESP: &[u8] = b"crossclip:v2:resp";

pub fn clip_aad(sender_id: &str) -> Vec<u8> {
    format!("crossclip:v2:clip:{}", sender_id.trim()).into_bytes()
}

/// 下行 SSE 帧将 seq 绑定入 AAD，防止中间人篡改外层 seq 锁死客户端序列号
pub fn sse_clip_aad(sender_id: &str, seq: u64) -> Vec<u8> {
    format!("crossclip:v2:sse:{}:{}", sender_id.trim(), seq).into_bytes()
}

pub fn compute_hash(text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(text.as_bytes());
    format!("{:x}", hasher.finalize())
}

/// 使用操作系统 CSPRNG (OsRng) 生成 256-bit 主密钥（43 位无填充 Base64URL）
pub fn generate_master_key() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    BASE64URL.encode(bytes)
}

/// 严格解码 256-bit 主密钥，拒绝 6 位数字 PIN 与非标准长度
pub fn decode_master_key(key_b64url: &str) -> Result<[u8; 32], String> {
    let trimmed = key_b64url.trim();
    if trimmed.len() != 43 {
        return Err("Master key must be 43-char base64url".to_string());
    }
    let decoded = BASE64URL
        .decode(trimmed)
        .map_err(|_| "Invalid base64url master key".to_string())?;
    if decoded.len() != 32 {
        return Err(format!("Master key must be 32 bytes, got {}", decoded.len()));
    }
    let mut key = [0u8; 32];
    key.copy_from_slice(&decoded);
    Ok(key)
}

pub fn is_valid_master_key(key_b64url: &str) -> bool {
    decode_master_key(key_b64url).is_ok()
}

pub fn key_fingerprint(key_b64url: &str) -> String {
    let bytes = match decode_master_key(key_b64url) {
        Ok(k) => k,
        Err(_) => return "INVALID".to_string(),
    };
    let digest = Sha256::digest(&bytes);
    format!("{:02X}{:02X}-{:02X}", digest[0], digest[1], digest[2])
}

/// 使用 OsRng 生成 16 字节一次性防重放 Nonce / Boot ID（32 位小写十六进制）
pub fn generate_nonce() -> String {
    let mut bytes = [0u8; 16];
    OsRng.fill_bytes(&mut bytes);
    let mut out = String::with_capacity(32);
    for b in bytes {
        out.push_str(&format!("{:02x}", b));
    }
    out
}

pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut key_block = [0u8; 64];
    if key.len() > 64 {
        let hashed = Sha256::digest(key);
        key_block[..32].copy_from_slice(&hashed);
    } else {
        key_block[..key.len()].copy_from_slice(key);
    }

    let mut o_key_pad = [0x5cu8; 64];
    let mut i_key_pad = [0x36u8; 64];
    for i in 0..64 {
        o_key_pad[i] ^= key_block[i];
        i_key_pad[i] ^= key_block[i];
    }

    let mut inner = Sha256::new();
    inner.update(&i_key_pad);
    inner.update(data);
    let inner_hash = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(&o_key_pad);
    outer.update(&inner_hash);
    let result = outer.finalize();

    let mut out = [0u8; 32];
    out.copy_from_slice(&result);
    out
}

pub fn hkdf_sha256_32(ikm: &[u8], salt: &[u8], info: &[u8]) -> [u8; 32] {
    let prk = hmac_sha256(salt, ikm);
    let mut expand_input = Vec::with_capacity(info.len() + 1);
    expand_input.extend_from_slice(info);
    expand_input.push(0x01);
    hmac_sha256(&prk, &expand_input)
}

pub fn derive_subkey(master_key_b64url: &str, domain_info: &[u8]) -> Result<[u8; 32], String> {
    let master = decode_master_key(master_key_b64url)?;
    Ok(hkdf_sha256_32(&master, HKDF_SALT, domain_info))
}

pub fn encrypt_with_domain(
    plaintext: &str,
    master_key_b64url: &str,
    domain_info: &[u8],
    aad: &[u8],
) -> Result<String, String> {
    let subkey = derive_subkey(master_key_b64url, domain_info)?;
    let cipher = Aes256Gcm::new_from_slice(&subkey).map_err(|e| e.to_string())?;

    let mut iv = [0u8; 12];
    OsRng.fill_bytes(&mut iv);
    let nonce = Nonce::from_slice(&iv);

    let ciphertext = cipher
        .encrypt(
            nonce,
            Payload {
                msg: plaintext.as_bytes(),
                aad,
            },
        )
        .map_err(|e| e.to_string())?;

    let mut combined = Vec::with_capacity(iv.len() + ciphertext.len());
    combined.extend_from_slice(&iv);
    combined.extend_from_slice(&ciphertext);

    Ok(BASE64.encode(combined))
}

pub fn decrypt_with_domain(
    encrypted_b64: &str,
    master_key_b64url: &str,
    domain_info: &[u8],
    aad: &[u8],
) -> Result<String, String> {
    let raw = BASE64
        .decode(encrypted_b64.trim())
        .map_err(|e| e.to_string())?;
    if raw.len() < 28 {
        return Err("Ciphertext too short".to_string());
    }

    let (iv, ciphertext) = raw.split_at(12);
    let subkey = derive_subkey(master_key_b64url, domain_info)?;
    let cipher = Aes256Gcm::new_from_slice(&subkey).map_err(|e| e.to_string())?;
    let nonce = Nonce::from_slice(iv);

    let decrypted = cipher
        .decrypt(
            nonce,
            Payload {
                msg: ciphertext,
                aad,
            },
        )
        .map_err(|e| e.to_string())?;

    String::from_utf8(decrypted).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_legacy_6_digit_pin() {
        assert!(!is_valid_master_key("654321"));
        assert!(decode_master_key("123456").is_err());
    }

    #[test]
    fn generates_valid_256bit_key_and_enforces_endpoint_and_seq_aad() {
        let key = generate_master_key();
        assert_eq!(key.len(), 43);
        assert!(is_valid_master_key(&key));

        let ct_auth = encrypt_with_domain("{}", &key, DOMAIN_AUTH, AAD_AUTH_HANDSHAKE).unwrap();
        assert!(decrypt_with_domain(&ct_auth, &key, DOMAIN_AUTH, AAD_AUTH_EVENTS).is_err());
        assert!(decrypt_with_domain(&ct_auth, &key, DOMAIN_AUTH, AAD_AUTH_HEARTBEAT).is_err());

        let ct_sse = encrypt_with_domain("hello", &key, DOMAIN_CLIP, &sse_clip_aad("win_1", 7)).unwrap();
        assert_eq!(
            decrypt_with_domain(&ct_sse, &key, DOMAIN_CLIP, &sse_clip_aad("win_1", 7)).unwrap(),
            "hello"
        );
        // 篡改 seq 直接解密失败
        assert!(decrypt_with_domain(&ct_sse, &key, DOMAIN_CLIP, &sse_clip_aad("win_1", 999)).is_err());
    }

    #[test]
    fn rfc5869_and_cross_platform_vector() {
        let ikm = [0x0bu8; 22];
        let salt = [
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c,
        ];
        let info = [0xf0, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9];
        let okm = hkdf_sha256_32(&ikm, &salt, &info);
        let hex: String = okm.iter().map(|b| format!("{:02x}", b)).collect();
        assert_eq!(
            hex,
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
        );

        let mut raw_key = [0u8; 32];
        for i in 0..32 {
            raw_key[i] = i as u8;
        }
        let b64_key = BASE64URL.encode(raw_key);
        assert_eq!(b64_key, "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8");
        assert_eq!(key_fingerprint(&b64_key), "630D-CD");
    }
}
