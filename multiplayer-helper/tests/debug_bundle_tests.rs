//! M4.4: one-click Save Debug Bundle. Contents, secret scrubbing, and safe output paths.

use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

use multiplayer_helper::bundle::{self, BundleSources};

fn tmp(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("mp-debug-bundle-{name}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&d);
    fs::create_dir_all(&d).unwrap();
    d
}

const PW: &str = "RoomSecret-ALPHA-9911";
const TOKEN: &str = "tok_live_BRAVO_7731";
const SERIAL: &str = "SS-SERIAL-CHARLIE-5520";
const PRIV: &str = "PRIVKEYDELTA3310abcdef";

fn fixture(root: &Path) -> BundleSources {
    let saves = root.join("saves");
    fs::create_dir_all(&saves).unwrap();
    fs::create_dir_all(root.join("mods")).unwrap();
    fs::write(
        root.join("starsector.log"),
        format!(
            "100 INFO  Multiplayer 1.1.0 loaded
             200 INFO  joining room with password={PW}
             300 INFO  {{\"roomPassword\": \"{PW}\"}}
             400 INFO  Authorization: Bearer {TOKEN}
             500 INFO  auth token: {TOKEN}
             600 INFO  serial={SERIAL}
             700 INFO  [MP-COMBAT-EVENT] pilot transfer ship=wolf
             800 INFO  Multiplayer: combat end | battleId=b1
"
        ),
    )
    .unwrap();
    fs::write(root.join("mods/enabled_mods.json"), "{\"enabledMods\": [\"Multiplayer\"]}").unwrap();
    let logs = root.join("helperlogs");
    fs::create_dir_all(&logs).unwrap();
    fs::write(logs.join("multiplayer-helper.log"), format!("helper start
private key: {PRIV}
")).unwrap();
    fs::write(
        logs.join("multiplayer-helper.log.1"),
        ["-----BEGIN PRIVATE ", "KEY-----\n", PRIV, "\n-----END PRIVATE ", "KEY-----\nold line\n"].concat(),
    ).unwrap();
    fs::write(logs.join("multiplayer-helper.log.2"), "older
").unwrap();
    fs::write(logs.join("multiplayer-helper.log.3"), format!("oldest password: {PW}
")).unwrap();
    BundleSources { saves_dir: saves, helper_log_dir: logs }
}

fn entries(zip_path: &Path) -> Vec<(String, Vec<u8>)> {
    let f = fs::File::open(zip_path).unwrap();
    let mut z = zip::ZipArchive::new(f).unwrap();
    let mut out = Vec::new();
    for i in 0..z.len() {
        let mut e = z.by_index(i).unwrap();
        let mut b = Vec::new();
        e.read_to_end(&mut b).unwrap();
        out.push((e.name().to_string(), b));
    }
    out
}

#[test]
fn bundle_contains_logs_enabled_mods_and_session_summary() {
    let root = tmp("contents");
    let src = fixture(&root);
    let summary = "Multiplayer version: 1.1.0
Starsector version: 0.98.5a-RC10
Operating system: Linux
UI scale: 125%
Play mode: Host
";
    let out = bundle::create_bundle(&src, summary, None).expect("bundle created");
    assert!(out.exists(), "zip exists at {}", out.display());
    let name = out.file_name().unwrap().to_string_lossy().to_string();
    assert!(name.starts_with("multiplayer-debug-") && name.ends_with(".zip"), "timestamped name: {name}");
    let e = entries(&out);
    let names: Vec<&str> = e.iter().map(|(n, _)| n.as_str()).collect();
    for want in [
        "starsector.log",
        "multiplayer-helper.log",
        "multiplayer-helper.log.1",
        "multiplayer-helper.log.2",
        "multiplayer-helper.log.3",
        "mods/enabled_mods.json",
        "session-summary.txt",
    ] {
        assert!(names.contains(&want), "missing {want} in {names:?}");
    }
    let ss = String::from_utf8(e.iter().find(|(n, _)| n == "session-summary.txt").unwrap().1.clone()).unwrap();
    for want in ["Multiplayer version: 1.1.0", "Starsector version: 0.98.5a-RC10", "Operating system:", "UI scale: 125%", "Play mode: Host", "[MP-COMBAT-EVENT] pilot transfer"] {
        assert!(ss.contains(want), "session summary missing {want}: {ss}");
    }
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn secrets_are_scrubbed_from_every_entry_and_raw_zip_bytes() {
    let root = tmp("secrets");
    let src = fixture(&root);
    let summary = format!("Play mode: Guest
room password = {PW}
serial key: {SERIAL}
auth_token={TOKEN}
");
    let out = bundle::create_bundle(&src, &summary, None).expect("bundle created");
    let raw = fs::read(&out).unwrap();
    for s in [PW, TOKEN, SERIAL, PRIV] {
        assert!(!raw.windows(s.len()).any(|w| w == s.as_bytes()), "secret {s} found in raw zip bytes");
    }
    for (n, b) in entries(&out) {
        let t = String::from_utf8_lossy(&b);
        for s in [PW, TOKEN, SERIAL, PRIV] {
            assert!(!t.contains(s), "secret {s} found in zip entry {n}");
        }
    }
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn scrubber_handles_common_secret_shapes() {
    for (input, secret) in [
        ("{\"password\":\"hunter2abc\"}", "hunter2abc"),
        ("Password: hunter2abc", "hunter2abc"),
        ("{\"password\":\"hunter2abc\"}", "hunter2abc"),
        ("{\"password\":\"hunter2abc\"}", "hunter2abc"),
        (concat!("serial ", "number: ABCDE-12345"), "ABCDE-12345"),
        ("X-Auth-Token: abcdef123456", "abcdef123456"),
        ("private_key=deadbeefcafe", "deadbeefcafe"),
    ] {
        let out = bundle::scrub_secrets(input);
        assert!(!out.contains(secret), "{input} -> {out}");
    }
    assert_eq!(bundle::scrub_secrets("plain line about combat"), "plain line about combat");
}

#[test]
fn traversal_and_malformed_output_paths_are_rejected() {
    let root = tmp("paths");
    let src = fixture(&root);
    for bad in ["../escape.zip", "..", "a/../../b.zip", "/tmp/abs.zip", "sub/dir.zip", "sub\\dir.zip", "no-extension", "bad\0name.zip", ""] {
        let r = bundle::create_bundle(&src, "x", Some(bad));
        assert!(r.is_err(), "output name {bad:?} must be rejected");
    }
    assert!(!root.join("escape.zip").exists());
    assert!(!root.parent().unwrap().join("escape.zip").exists());
    let ok = bundle::create_bundle(&src, "x", Some("my-report.zip")).expect("plain file name accepted");
    assert_eq!(ok.file_name().unwrap(), "my-report.zip");
    let _ = fs::remove_dir_all(&root);
}

#[cfg(unix)]
#[test]
fn symlinked_sources_are_not_followed() {
    let root = tmp("symlink");
    let src = fixture(&root);
    let secret_file = root.join("outside-secret.txt");
    fs::write(&secret_file, "SYMLINK-LEAK-ECHO-1234\n").unwrap();
    let link = src.helper_log_dir.join("multiplayer-helper.log.2");
    fs::remove_file(&link).unwrap();
    std::os::unix::fs::symlink(&secret_file, &link).unwrap();
    let out = bundle::create_bundle(&src, "x", None).expect("bundle created");
    for (n, b) in entries(&out) {
        assert!(!String::from_utf8_lossy(&b).contains("SYMLINK-LEAK-ECHO-1234"), "symlink target leaked into {n}");
    }
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn oversized_logs_are_bounded_to_their_tail() {
    let root = tmp("bounded");
    let src = fixture(&root);
    let mut big = String::from("HEAD-MARKER-START\n");
    while (big.len() as u64) < bundle::MAX_FILE_BYTES + 2_000_000 {
        big.push_str("filler filler filler filler filler filler filler filler\n");
    }
    big.push_str("TAIL-MARKER-END\n");
    fs::write(root.join("starsector.log"), big).unwrap();
    let out = bundle::create_bundle(&src, "x", None).expect("bundle created");
    let e = entries(&out);
    let log = String::from_utf8_lossy(&e.iter().find(|(n, _)| n == "starsector.log").unwrap().1).to_string();
    assert!(log.len() as u64 <= bundle::MAX_FILE_BYTES + 200, "bounded: {}", log.len());
    assert!(log.contains("TAIL-MARKER-END") && !log.contains("HEAD-MARKER-START"));
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn forensics_timeline_is_included_scrubbed_and_size_bounded() {
    let root = tmp("forensics");
    let src = fixture(&root);
    let timeline = format!(
        "{{\"format\":\"mp-forensics-v1\",\"capacity\":512,\"totalRecorded\":1,\"retained\":1,\"exportedAtMs\":1234}}\n         {{\"seq\":1,\"tsMs\":1234,\"kind\":\"PACKET\",\"dir\":\"OUT\",\"type\":\"HELLO\",\"peer\":\"host\",\"epoch\":0,\"detail\":\"password={PW} token={TOKEN} serial={SERIAL}\"}}"
    );
    let out = bundle::create_bundle_with_forensics(&src, "Play mode: Host\n", Some(&timeline), None)
        .expect("bundle with forensics created");
    let e = entries(&out);
    let ft_bytes = &e
        .iter()
        .find(|(n, _)| n == bundle::FORENSICS_ENTRY_NAME)
        .expect("forensics-timeline.jsonl entry present")
        .1;
    let ft_text = String::from_utf8_lossy(ft_bytes);
    assert!(ft_text.contains("mp-forensics-v1"), "header preserved");
    for s in [PW, TOKEN, SERIAL] {
        assert!(!ft_text.contains(s), "secret {s} must be scrubbed from forensics-timeline.jsonl");
    }

    let oversized = "x".repeat(bundle::MAX_FORENSICS_BYTES + 1);
    let rejected = bundle::create_bundle_with_forensics(&src, "Play mode: Host\n", Some(&oversized), None);
    assert!(rejected.is_err(), "oversized forensics timeline must be rejected");
    let _ = fs::remove_dir_all(&root);
}
