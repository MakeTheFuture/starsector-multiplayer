//! Build guard: the Multiplayer Helper version must be 0.10.1 and should match the
//! mod version in ../mod_info.json, so the helper and the Java mod ship together.
//!
//! ../mod_info.json belongs to the Java mod and is updated by the mod build. If it is
//! missing (for example when the helper crate is built on its own), only the helper's
//! own version is checked. A mismatch is reported as a build warning, because
//! mod_info.json is updated separately; the unit test checks the helper version strictly.

use std::path::Path;

const EXPECTED: &str = "0.10.1";

fn json_string_field(text: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\"");
    let start = text.find(&pat)? + pat.len();
    let rest = text[start..].trim_start().strip_prefix(':')?.trim_start();
    let rest = rest.strip_prefix('"')?;
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=../mod_info.json");
    let pkg = std::env::var("CARGO_PKG_VERSION").unwrap_or_default();
    if pkg != EXPECTED {
        panic!("multiplayer-helper version is {pkg}, expected {EXPECTED}");
    }
    let mod_info = Path::new("../mod_info.json");
    if let Ok(text) = std::fs::read_to_string(mod_info) {
        match json_string_field(&text, "version") {
            Some(v) if v == pkg => {}
            Some(v) => println!(
                "cargo:warning=multiplayer-helper {pkg} differs from mod_info.json {v}; mod_info.json is expected to become {EXPECTED}"
            ),
            None => println!("cargo:warning=mod_info.json has no version field"),
        }
    } else {
        println!("cargo:warning=../mod_info.json not found; skipped mod version check");
    }
}
