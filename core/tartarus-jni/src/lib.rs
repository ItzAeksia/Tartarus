//! JNI bindings for `io.github.itzaeksia.tartarus.core.Native`.
//!
//! An engine handle is a pointer to `RwLock<Engine>`, created by `loadBundle`
//! and released by `free`. Results are packed into byte arrays (layouts
//! documented on each function) so Kotlin needs no JNI object plumbing.

use std::sync::RwLock;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use tartarus_core::vpn::{self, Inbound};
use tartarus_core::{cleaner, Bundle, Engine, Preset, Verdict};

type Handle = RwLock<Engine>;

fn engine<'a>(handle: jlong) -> Option<&'a Handle> {
    if handle == 0 {
        None
    } else {
        // SAFETY: handles come from Box::into_raw in loadBundle and stay valid
        // until free(), which Kotlin only calls after the VPN loop has stopped.
        Some(unsafe { &*(handle as *const Handle) })
    }
}

fn bytes(env: &JNIEnv<'_>, arr: &JByteArray<'_>, len: Option<jint>) -> Option<Vec<u8>> {
    let mut v = env.convert_byte_array(arr).ok()?;
    if let Some(n) = len {
        v.truncate(n.max(0) as usize);
    }
    Some(v)
}

fn out(env: &JNIEnv<'_>, data: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(data)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn push_str(buf: &mut Vec<u8>, s: &str) {
    buf.extend_from_slice(&(s.len() as u16).to_be_bytes());
    buf.extend_from_slice(s.as_bytes());
}

fn verdict_code(v: Verdict) -> u8 {
    match v {
        Verdict::Pass => 0,
        Verdict::Allowed => 1,
        Verdict::Blocked => 2,
        Verdict::BlockedCore => 3,
        Verdict::BlockedUser => 4,
    }
}

fn decode(data: &[u8], verify: bool) -> Option<Bundle> {
    Bundle::decode(data, verify, None).ok()
}

/// Returns an engine handle, or 0 if the bundle is invalid.
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_loadBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    data: JByteArray<'_>,
    verify: jboolean,
) -> jlong {
    let Some(data) = bytes(&env, &data, None) else {
        return 0;
    };
    match decode(&data, verify == JNI_TRUE) {
        Some(b) => Box::into_raw(Box::new(RwLock::new(Engine::new(b)))) as jlong,
        None => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_free(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: see engine().
        drop(unsafe { Box::from_raw(handle as *mut Handle) });
    }
}

/// Swaps in a new bundle without a restart. Returns false if it's invalid.
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_replaceBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    data: JByteArray<'_>,
    verify: jboolean,
) -> jboolean {
    let (Some(h), Some(data)) = (engine(handle), bytes(&env, &data, None)) else {
        return JNI_FALSE;
    };
    match decode(&data, verify == JNI_TRUE) {
        Some(b) => {
            if let Ok(mut e) = h.write() {
                e.replace_bundle(b);
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        }
        None => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_verifyBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    data: JByteArray<'_>,
) -> jboolean {
    match bytes(&env, &data, None).and_then(|d| decode(&d, true)) {
        Some(_) => JNI_TRUE,
        None => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_setStrict(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    strict: jboolean,
) {
    if let Some(mut e) = engine(handle).and_then(|h| h.write().ok()) {
        e.preset = if strict == JNI_TRUE {
            Preset::Strict
        } else {
            Preset::Balanced
        };
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_setUserRules(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    allow: JString<'_>,
    block: JString<'_>,
) {
    let allow: String = env.get_string(&allow).map(Into::into).unwrap_or_default();
    let block: String = env.get_string(&block).map(Into::into).unwrap_or_default();
    if let Some(mut e) = engine(handle).and_then(|h| h.write().ok()) {
        e.set_user_rules(&allow, &block);
    }
}

/// Verdict code: 0 pass, 1 allowed, 2 blocked, 3 blocked (core), 4 blocked (user).
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_check(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    domain: JString<'_>,
) -> jint {
    let domain: String = env.get_string(&domain).map(Into::into).unwrap_or_default();
    engine(handle)
        .and_then(|h| h.read().ok())
        .map(|e| verdict_code(e.check(&domain)) as jint)
        .unwrap_or(0)
}

/// `[created, balanced, strict, allow, neverAllow]`
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_bundleInfo(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
) -> jlongArray {
    let vals: [i64; 5] = engine(handle)
        .and_then(|h| h.read().ok())
        .map(|e| {
            let b = e.bundle();
            [
                b.created as i64,
                b.balanced.len() as i64,
                b.strict.len() as i64,
                b.allow.len() as i64,
                b.never_allow.len() as i64,
            ]
        })
        .unwrap_or_default();
    match env.new_long_array(5) {
        Ok(arr) => {
            let _ = env.set_long_array_region(&arr, 0, &vals);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// Handles one packet read from the tun device. Returns null to ignore it,
/// otherwise:
///
/// ```text
/// kind u8 (1 blocked, 2 forward) | verdict u8 | name (u16 len + utf8)
/// | dns query (u16 len + bytes) | reply packet (rest; empty for forward)
/// ```
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_inbound(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    packet: JByteArray<'_>,
    len: jint,
) -> jbyteArray {
    let (Some(h), Some(pkt)) = (engine(handle), bytes(&env, &packet, Some(len))) else {
        return std::ptr::null_mut();
    };
    let Ok(e) = h.read() else {
        return std::ptr::null_mut();
    };
    let mut buf = Vec::with_capacity(pkt.len() * 2 + 64);
    match vpn::inbound(&e, &pkt) {
        Inbound::Ignore => return std::ptr::null_mut(),
        Inbound::Blocked {
            name,
            verdict,
            dns,
            reply,
        } => {
            buf.push(1);
            buf.push(verdict_code(verdict));
            push_str(&mut buf, &name);
            buf.extend_from_slice(&(dns.len() as u16).to_be_bytes());
            buf.extend_from_slice(&dns);
            buf.extend_from_slice(&reply);
        }
        Inbound::Forward { name, dns } => {
            buf.push(2);
            buf.push(0);
            push_str(&mut buf, &name);
            buf.extend_from_slice(&(dns.len() as u16).to_be_bytes());
            buf.extend_from_slice(&dns);
        }
    }
    out(&env, &buf)
}

/// Checks an upstream answer and wraps it for the tun device. Returns null
/// if the answer doesn't match the query, otherwise:
///
/// ```text
/// cloaked u8 (0/1) | cname that caused the block (u16 len + utf8) | packet (rest)
/// ```
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_outbound(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    query: JByteArray<'_>,
    answer: JByteArray<'_>,
    len: jint,
) -> jbyteArray {
    let (Some(h), Some(q), Some(a)) = (
        engine(handle),
        bytes(&env, &query, None),
        bytes(&env, &answer, Some(len)),
    ) else {
        return std::ptr::null_mut();
    };
    let Ok(e) = h.read() else {
        return std::ptr::null_mut();
    };
    let Some(result) = vpn::outbound(&e, &q, &a) else {
        return std::ptr::null_mut();
    };
    let mut buf = Vec::with_capacity(result.packet.len() + 64);
    buf.push(result.cloaked_by.is_some() as u8);
    push_str(&mut buf, result.cloaked_by.as_deref().unwrap_or(""));
    buf.extend_from_slice(&result.packet);
    out(&env, &buf)
}

/// Wraps an upstream answer with no filtering (per-app user exceptions).
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_wrap(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    query: JByteArray<'_>,
    answer: JByteArray<'_>,
    len: jint,
) -> jbyteArray {
    let (Some(q), Some(a)) = (bytes(&env, &query, None), bytes(&env, &answer, Some(len))) else {
        return std::ptr::null_mut();
    };
    match vpn::wrap(&q, &a) {
        Some(p) => out(&env, &p),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_cleanUrl(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    url: JString<'_>,
) -> jstring {
    let url: String = env.get_string(&url).map(Into::into).unwrap_or_default();
    env.new_string(cleaner::clean_url(&url))
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
