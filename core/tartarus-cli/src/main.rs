//! `tartarus`: compiles filter lists into signed bundles.
//!
//! ```text
//! tartarus keygen <private-key-file> <public-key-file>
//! tartarus compile <filters-dir> <lists-dir> <out-dir>
//! tartarus verify <bundle> [public-key-file]
//! tartarus check <bundle> [--strict] <domain>...
//! tartarus clean <url>
//! ```
//!
//! `compile` reads `sources.txt`, `unbreak.txt`, `never-allow.txt` and
//! `must-resolve.txt` from `<filters-dir>`, and each list from
//! `<lists-dir>/<name>.txt`. It writes `tartarus.bundle` (signed, when the
//! `TARTARUS_SIGNING_KEY` environment variable holds a hex private key),
//! `tartarus-unsigned.bundle` (for the APK), `tartarus.bundle.sha256` and
//! `report.md` to `<out-dir>`.

use std::fs;
use std::path::Path;
use std::process::ExitCode;
use std::time::{SystemTime, UNIX_EPOCH};

use ed25519_dalek::SigningKey;
use rand::rngs::OsRng;
use tartarus_core::bundle::{hex_decode, hex_encode, parse_public_key};
use tartarus_core::compile::{compile, Source, Tier};
use tartarus_core::{cleaner, Bundle, Engine, Preset};

/// A compiled Balanced set smaller than this means the downloads failed.
const MIN_BALANCED: usize = 20_000;

type Res = Result<(), String>;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let result = match args.first().map(String::as_str) {
        Some("keygen") if args.len() == 3 => keygen(&args[1], &args[2]),
        Some("compile") if args.len() == 4 => run_compile(&args[1], &args[2], &args[3]),
        Some("verify") if args.len() >= 2 => verify(&args[1], args.get(2)),
        Some("check") if args.len() >= 3 => check(&args[1..]),
        Some("clean") if args.len() == 2 => {
            println!("{}", cleaner::clean_url(&args[1]));
            Ok(())
        }
        _ => Err(include_str!("usage.txt").to_string()),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("{e}");
            ExitCode::FAILURE
        }
    }
}

fn read(path: &Path) -> Result<String, String> {
    fs::read_to_string(path).map_err(|e| format!("{}: {e}", path.display()))
}

fn keygen(private: &str, public: &str) -> Res {
    let key = SigningKey::generate(&mut OsRng);
    fs::write(private, hex_encode(&key.to_bytes()) + "\n").map_err(|e| e.to_string())?;
    fs::write(public, hex_encode(key.verifying_key().as_bytes()) + "\n")
        .map_err(|e| e.to_string())?;
    println!("Wrote {private} (keep secret) and {public}");
    Ok(())
}

fn signing_key_from_env() -> Result<Option<SigningKey>, String> {
    let Ok(hex) = std::env::var("TARTARUS_SIGNING_KEY") else {
        return Ok(None);
    };
    let hex = hex.trim();
    if hex.is_empty() {
        return Ok(None);
    }
    let bytes = hex_decode(hex).ok_or("TARTARUS_SIGNING_KEY is not valid hex")?;
    let arr: [u8; 32] = bytes
        .try_into()
        .map_err(|_| "TARTARUS_SIGNING_KEY must be 32 bytes")?;
    Ok(Some(SigningKey::from_bytes(&arr)))
}

fn run_compile(filters_dir: &str, lists_dir: &str, out_dir: &str) -> Res {
    let filters = Path::new(filters_dir);
    let lists = Path::new(lists_dir);
    let out = Path::new(out_dir);
    fs::create_dir_all(out).map_err(|e| e.to_string())?;

    let config = read(&filters.join("sources.txt"))?;
    let mut loaded: Vec<(String, Tier, String)> = Vec::new();
    let mut missing = Vec::new();
    for line in config.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut parts = line.split_whitespace();
        let (Some(tier), Some(name)) = (parts.next(), parts.next()) else {
            return Err(format!("bad line in sources.txt: {line}"));
        };
        let tier = match tier {
            "balanced" => Tier::Balanced,
            "strict" => Tier::Strict,
            other => return Err(format!("unknown tier {other} in sources.txt")),
        };
        match fs::read_to_string(lists.join(format!("{name}.txt"))) {
            Ok(text) => loaded.push((name.to_string(), tier, text)),
            Err(_) => missing.push(name.to_string()),
        }
    }
    let sources: Vec<Source<'_>> = loaded
        .iter()
        .map(|(name, tier, text)| Source {
            name,
            tier: *tier,
            text,
        })
        .collect();

    let created = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let (bundle, mut report) = compile(
        &sources,
        &read(&filters.join("unbreak.txt"))?,
        &read(&filters.join("never-allow.txt"))?,
        &read(&filters.join("must-resolve.txt"))?,
        created,
    );
    for m in &missing {
        report
            .errors
            .push(format!("list {m} failed to download (warning only)"));
    }
    if bundle.balanced.len() < MIN_BALANCED {
        report.errors.push(format!(
            "only {} Balanced domains (minimum {MIN_BALANCED}); refusing to ship",
            bundle.balanced.len()
        ));
    }
    let text = report.render(&bundle);
    fs::write(out.join("report.md"), &text).map_err(|e| e.to_string())?;
    print!("{text}");

    let fatal: Vec<_> = report
        .errors
        .iter()
        .filter(|e| !e.ends_with("(warning only)"))
        .collect();
    if !fatal.is_empty() {
        return Err(format!("{} fatal error(s); no bundle written", fatal.len()));
    }

    fs::write(
        out.join("tartarus-unsigned.bundle"),
        bundle.encode_unsigned(),
    )
    .map_err(|e| e.to_string())?;
    match signing_key_from_env()? {
        Some(key) => {
            let signed = bundle.encode_signed(&key);
            let sha = sha256_hex(&signed);
            fs::write(out.join("tartarus.bundle"), &signed).map_err(|e| e.to_string())?;
            fs::write(out.join("tartarus.bundle.sha256"), format!("{sha}\n"))
                .map_err(|e| e.to_string())?;
            println!(
                "\nSigned bundle written ({} bytes, sha256 {sha})",
                signed.len()
            );
        }
        None => println!("\nTARTARUS_SIGNING_KEY not set: wrote the unsigned bundle only"),
    }
    Ok(())
}

fn sha256_hex(data: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    hex_encode(&Sha256::digest(data))
}

fn verify(bundle: &str, key_file: Option<&String>) -> Res {
    let bytes = fs::read(bundle).map_err(|e| e.to_string())?;
    let key = match key_file {
        Some(f) => Some(parse_public_key(&read(Path::new(f))?).map_err(|e| e.to_string())?),
        None => None,
    };
    let b = Bundle::decode(&bytes, true, key.as_ref()).map_err(|e| format!("invalid: {e}"))?;
    println!("valid: {} domains, created {}", b.total(), b.created);
    Ok(())
}

fn check(args: &[String]) -> Res {
    let bytes = fs::read(&args[0]).map_err(|e| e.to_string())?;
    let bundle = Bundle::decode(&bytes, false, None)
        .or_else(|_| Bundle::decode(&bytes[..bytes.len().saturating_sub(64)], false, None))
        .map_err(|e| e.to_string())?;
    let mut engine = Engine::new(bundle);
    for d in &args[1..] {
        if d == "--strict" {
            engine.preset = Preset::Strict;
            continue;
        }
        println!("{d}: {:?}", engine.check(d));
    }
    Ok(())
}
