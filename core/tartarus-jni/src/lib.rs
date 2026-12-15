//! JNI bindings for `io.github.itzaeksia.tartarus.core.Native`.
//!
//! Two kinds of handle cross into Kotlin:
//! - an engine handle (`loadBundle`): the filter engine, shared with the tunnel;
//! - a tunnel handle (`tunnelStart`): the running packet engine.
//!
//! The tunnel calls back into a Kotlin object (`TunnelCallbacks`) for things
//! only Android can do: protecting sockets, finding which app owns a
//! connection, per-app exceptions, and logging lookups.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use jni::objects::{GlobalRef, JByteArray, JClass, JIntArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use tartarus_core::{cleaner, Bundle, Engine, Preset, Verdict};
use tartarus_tunnel::device::TunDevice;
use tartarus_tunnel::{direct, wg, Control, Firewall, Lookup, Network, Platform};

type EngineHandle = Arc<RwLock<Engine>>;

fn engine<'a>(handle: jlong) -> Option<&'a EngineHandle> {
    if handle == 0 {
        None
    } else {
        // SAFETY: created by Box::into_raw in loadBundle; Kotlin keeps it for
        // the life of the process and never frees it.
        Some(unsafe { &*(handle as *const EngineHandle) })
    }
}

fn string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn verdict_code(v: Verdict) -> jint {
    match v {
        Verdict::Pass => 0,
        Verdict::Allowed => 1,
        Verdict::Blocked => 2,
        Verdict::BlockedCore => 3,
        Verdict::BlockedUser => 4,
    }
}

fn new_jstring(env: &mut JNIEnv<'_>, s: String) -> jstring {
    env.new_string(s)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// ---------------------------------------------------------------- engine

/// Returns an engine handle, or 0 if the bundle is invalid.
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_loadBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    data: JByteArray<'_>,
    verify: jboolean,
) -> jlong {
    let Ok(data) = env.convert_byte_array(&data) else {
        return 0;
    };
    match Bundle::decode(&data, verify == JNI_TRUE, None) {
        Ok(b) => Box::into_raw(Box::new(Arc::new(RwLock::new(Engine::new(b))))) as jlong,
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_replaceBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    data: JByteArray<'_>,
    verify: jboolean,
) -> jboolean {
    let (Some(h), Ok(data)) = (engine(handle), env.convert_byte_array(&data)) else {
        return JNI_FALSE;
    };
    match (Bundle::decode(&data, verify == JNI_TRUE, None), h.write()) {
        (Ok(b), Ok(mut e)) => {
            e.replace_bundle(b);
            JNI_TRUE
        }
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_verifyBundle(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    data: JByteArray<'_>,
) -> jboolean {
    match env
        .convert_byte_array(&data)
        .map(|d| Bundle::decode(&d, true, None).is_ok())
    {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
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
    let (allow, block) = (string(&mut env, &allow), string(&mut env, &block));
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
    let domain = string(&mut env, &domain);
    engine(handle)
        .and_then(|h| h.read().ok())
        .map(|e| verdict_code(e.check(&domain)))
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

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_cleanUrl(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    url: JString<'_>,
) -> jstring {
    let url = string(&mut env, &url);
    new_jstring(&mut env, cleaner::clean_url(&url))
}

// ---------------------------------------------------------------- WireGuard

/// Parses a WireGuard config. Returns lines of `key=value`:
/// `error=...` on failure, otherwise `host`, `port`, `mtu` (0 = default),
/// then one `address=ip/len` and `route=ip/len` per entry.
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_wgParse(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    conf: JString<'_>,
) -> jstring {
    let conf = string(&mut env, &conf);
    let out = match wg::WgConfig::parse(&conf) {
        Err(e) => format!("error={e}"),
        Ok(c) => {
            let mut s = format!(
                "host={}\nport={}\nmtu={}\n",
                c.endpoint_host,
                c.endpoint_port,
                c.mtu.unwrap_or(0)
            );
            for (ip, len) in &c.addresses {
                s.push_str(&format!("address={ip}/{len}\n"));
            }
            for (ip, len) in &c.allowed_ips {
                s.push_str(&format!("route={ip}/{len}\n"));
            }
            s
        }
    };
    new_jstring(&mut env, out)
}

// ---------------------------------------------------------------- tunnel

struct JniPlatform {
    vm: JavaVM,
    callbacks: GlobalRef,
}

impl JniPlatform {
    fn call<R>(
        &self,
        f: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> jni::errors::Result<R>,
    ) -> Option<R> {
        let mut env = self.vm.attach_current_thread_permanently().ok()?;
        let r = f(&mut env, self.callbacks.as_obj());
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return None;
        }
        r.ok()
    }
}

fn ip_bytes(a: SocketAddr) -> Vec<u8> {
    match a.ip() {
        IpAddr::V4(v) => v.octets().to_vec(),
        IpAddr::V6(v) => v.octets().to_vec(),
    }
}

impl Platform for JniPlatform {
    fn protect(&self, fd: i32) -> bool {
        self.call(|env, cb| {
            env.call_method(cb, "protect", "(I)Z", &[JValue::Int(fd)])?
                .z()
        })
        .unwrap_or(false)
    }

    fn owner_uid(&self, tcp: bool, src: SocketAddr, dst: SocketAddr) -> Option<u32> {
        let uid = self.call(|env, cb| {
            let s = env.byte_array_from_slice(&ip_bytes(src))?;
            let d = env.byte_array_from_slice(&ip_bytes(dst))?;
            env.call_method(
                cb,
                "ownerUid",
                "(Z[BI[BI)I",
                &[
                    JValue::Bool(tcp as u8),
                    JValue::Object(&s),
                    JValue::Int(src.port() as i32),
                    JValue::Object(&d),
                    JValue::Int(dst.port() as i32),
                ],
            )?
            .i()
        })?;
        (uid >= 0).then_some(uid as u32)
    }

    fn allow_blocked(&self, uid: Option<u32>, domain: &str) -> bool {
        self.call(|env, cb| {
            let d = env.new_string(domain)?;
            env.call_method(
                cb,
                "allowBlocked",
                "(ILjava/lang/String;)Z",
                &[
                    JValue::Int(uid.map_or(-1, |u| u as i32)),
                    JValue::Object(&d),
                ],
            )?
            .z()
        })
        .unwrap_or(false)
    }

    fn on_lookup(&self, l: &Lookup) {
        self.call(|env, cb| {
            let name = env.new_string(&l.name)?;
            let cloaked: JObject<'_> = match &l.cloaked_by {
                Some(c) => env.new_string(c)?.into(),
                None => JObject::null(),
            };
            env.call_method(
                cb,
                "onLookup",
                "(Ljava/lang/String;IILjava/lang/String;Z)V",
                &[
                    JValue::Object(&name),
                    JValue::Int(verdict_code(l.verdict)),
                    JValue::Int(l.uid.map_or(-1, |u| u as i32)),
                    JValue::Object(&cloaked),
                    JValue::Bool(l.app_exception as u8),
                ],
            )?;
            Ok(())
        });
    }
}

struct Tunnel {
    runtime: tokio::runtime::Runtime,
    control: Arc<Control>,
}

fn tunnel<'a>(handle: jlong) -> Option<&'a Tunnel> {
    if handle == 0 {
        None
    } else {
        // SAFETY: created in tunnelStart, freed only by tunnelStop.
        Some(unsafe { &*(handle as *const Tunnel) })
    }
}

/// Starts the packet engine on the tun `fd` (ownership passes to Rust).
/// Mode: 0 DNS only, 1 direct with firewall, 2 WireGuard. Returns a tunnel
/// handle, or 0 on failure (Rust then closes the fd).
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelStart(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    engine_handle: jlong,
    fd: jint,
    mode: jint,
    upstreams: JString<'_>,
    wg_conf: JString<'_>,
    wg_endpoint: JString<'_>,
    callbacks: JObject<'_>,
) -> jlong {
    let close = || {
        // SAFETY: we own fd and it isn't used after this.
        unsafe { libc_close(fd) };
        0
    };
    let Some(eng) = engine(engine_handle).cloned() else {
        return close();
    };
    let upstreams = tartarus_tunnel::parse_servers(&string(&mut env, &upstreams));
    let wg_conf = string(&mut env, &wg_conf);
    let wg_endpoint = string(&mut env, &wg_endpoint);
    let (Ok(vm), Ok(callbacks)) = (env.get_java_vm(), env.new_global_ref(callbacks)) else {
        return close();
    };
    let platform: Arc<dyn Platform> = Arc::new(JniPlatform { vm, callbacks });

    let wg_setup = if mode == 2 {
        let (Ok(cfg), Ok(endpoint)) = (
            wg::WgConfig::parse(&wg_conf),
            wg_endpoint.parse::<SocketAddr>(),
        ) else {
            return close();
        };
        Some((cfg, endpoint))
    } else {
        None
    };

    let Ok(runtime) = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("tartarus-tun")
        .enable_all()
        .build()
    else {
        return close();
    };
    let control = Arc::new(Control::new(eng, upstreams));
    let ctl = control.clone();
    runtime.spawn(async move {
        // SAFETY: Kotlin detached this fd from its ParcelFileDescriptor and
        // hands ownership to us; nothing else closes it.
        let Ok(dev) = (unsafe { TunDevice::from_raw(fd) }) else {
            return;
        };
        let dev = Arc::new(dev);
        let _ = match wg_setup {
            Some((cfg, endpoint)) => wg::run_wg(dev, ctl, platform, cfg, endpoint).await,
            None if mode == 1 => direct::run_direct(dev, ctl, platform).await,
            None => direct::run_dns_only(dev, ctl, platform).await,
        };
    });
    Box::into_raw(Box::new(Tunnel { runtime, control })) as jlong
}

extern "C" {
    #[link_name = "close"]
    fn libc_close(fd: i32) -> i32;
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelStop(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: see tunnel(); Kotlin calls this once and drops the handle.
    let t = unsafe { Box::from_raw(handle as *mut Tunnel) };
    t.control
        .stopped
        .store(true, std::sync::atomic::Ordering::Relaxed);
    // Dropping the tasks closes the tun fd.
    t.runtime.shutdown_timeout(Duration::from_secs(2));
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelSetUpstreams(
    mut env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    upstreams: JString<'_>,
) {
    let list = tartarus_tunnel::parse_servers(&string(&mut env, &upstreams));
    if let Some(mut u) = tunnel(handle).and_then(|t| t.control.upstreams.write().ok()) {
        *u = list;
    }
}

/// Parallel arrays: uid and flags (1 block on Wi-Fi, 2 block on mobile data).
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelSetFirewall(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    uids: JIntArray<'_>,
    flags: JIntArray<'_>,
) {
    let Some(t) = tunnel(handle) else { return };
    let len = env.get_array_length(&uids).unwrap_or(0).max(0) as usize;
    let mut u = vec![0i32; len];
    let mut f = vec![0i32; len];
    if env.get_int_array_region(&uids, 0, &mut u).is_err()
        || env.get_int_array_region(&flags, 0, &mut f).is_err()
    {
        return;
    }
    let rules: HashMap<u32, u8> = u
        .iter()
        .zip(&f)
        .map(|(u, f)| (*u as u32, *f as u8))
        .collect();
    if let Ok(mut fw) = t.control.firewall.write() {
        *fw = Firewall::new(rules);
    }
}

/// 0 unknown, 1 Wi-Fi, 2 mobile data.
#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelSetNetwork(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    network: jint,
) {
    if let Some(t) = tunnel(handle) {
        t.control.set_network(match network {
            1 => Network::Wifi,
            2 => Network::Mobile,
            _ => Network::Unknown,
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_itzaeksia_tartarus_core_Native_tunnelSetCaptive(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    captive: jboolean,
) {
    if let Some(t) = tunnel(handle) {
        t.control
            .captive
            .store(captive == JNI_TRUE, std::sync::atomic::Ordering::Relaxed);
    }
}
