//! Milestone 4A tests: helper security hardening, diagnostic logging and the new host/join endpoints.

use std::io::{Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

use multiplayer_helper::app::{App, Config, SharedApp};
use multiplayer_helper::bridge;
use multiplayer_helper::saves;
use multiplayer_helper::tunnel::{self, TunnelCounts, TunnelRefusal};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

static COUNTER: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

fn temp_dir(tag: &str) -> PathBuf {
    let n = COUNTER.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    let p = std::env::temp_dir().join(format!("mp-m4a-{tag}-{}-{n}", std::process::id()));
    let _ = std::fs::remove_dir_all(&p);
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn campaign(marker: &str) -> String {
    format!(r#"<?xml version="1.0" ?><CampaignEngine cl="st" z="1"><seedString>{marker}</seedString><sunburst>Sunrise</sunburst></CampaignEngine>"#)
}

fn descriptor(marker: &str) -> String {
    format!("<SaveGameData><characterName>{marker}</characterName></SaveGameData>")
}

fn gzip(data: &[u8]) -> Vec<u8> {
    let mut e = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::best());
    e.write_all(data).unwrap();
    e.finish().unwrap()
}

fn make_save(saves: &Path, name: &str, marker: &str) {
    let d = saves.join(name);
    std::fs::create_dir_all(&d).unwrap();
    std::fs::write(d.join("campaign.xml"), gzip(campaign(marker).as_bytes())).unwrap();
    std::fs::write(d.join("descriptor.xml"), descriptor(marker)).unwrap();
    std::fs::write(d.join("campaign.xml.bak"), gzip(campaign(marker).as_bytes())).unwrap();
    std::fs::write(d.join("descriptor.xml.bak"), descriptor(marker)).unwrap();
}

fn zip_with(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut w = ZipWriter::new(Cursor::new(Vec::new()));
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
    for (name, data) in entries {
        w.start_file(*name, opts).unwrap();
        w.write_all(data).unwrap();
    }
    w.finish().unwrap().into_inner()
}

fn good_zip(folder: &str) -> Vec<u8> {
    zip_with(&[
        (&format!("{folder}/campaign.xml"), &gzip(campaign("ok").as_bytes())),
        (&format!("{folder}/descriptor.xml"), descriptor("ok").as_bytes()),
        (&format!("{folder}/campaign.xml.bak"), &gzip(campaign("ok").as_bytes())),
        (&format!("{folder}/descriptor.xml.bak"), descriptor("ok").as_bytes()),
    ])
}

fn no_temp_left(saves: &Path) {
    for e in std::fs::read_dir(saves).unwrap().flatten() {
        assert!(!e.file_name().to_string_lossy().starts_with('.'), "temporary folder left behind");
    }
}

// ---------------------------------------------------------------------------
// Save archive security
// ---------------------------------------------------------------------------

#[test]
fn real_style_save_with_cl_st_and_bak_copies_is_accepted() {
    let dst = temp_dir("good");
    let out = saves::extract_save_zip(&good_zip("save_Real_1"), &dst, "fallback").unwrap();
    assert_eq!(out.folder, "save_Real_1");
    for f in saves::SAVE_FILE_ALLOWLIST {
        assert!(dst.join("save_Real_1").join(f).is_file(), "{f} missing");
    }
    assert!(saves::LAST_UNPACKED_BYTES.load(std::sync::atomic::Ordering::SeqCst) > 0);
    no_temp_left(&dst);
}

#[test]
fn flat_archive_uses_fallback_name() {
    let dst = temp_dir("flat");
    let zip = zip_with(&[
        ("campaign.xml", campaign("flat").as_bytes()),
        ("descriptor.xml", descriptor("flat").as_bytes()),
    ]);
    let out = saves::extract_save_zip(&zip, &dst, "save_Flat_9").unwrap();
    assert_eq!(out.folder, "save_Flat_9");
}

#[test]
fn unexpected_files_subdirectories_and_duplicates_are_rejected() {
    let dst = temp_dir("allow");
    let c = campaign("x");
    let cases: Vec<Vec<(&str, &[u8])>> = vec![
        vec![("save_X/campaign.xml", c.as_bytes()), ("save_X/evil.exe", b"MZ")],
        vec![("save_X/campaign.xml", c.as_bytes()), ("save_X/run.bat", b"x")],
        vec![("save_X/campaign.xml", c.as_bytes()), ("save_X/mod.jar", b"x")],
        vec![("save_X/campaign.xml", c.as_bytes()), ("save_X/sub/campaign.xml", c.as_bytes())],
        vec![("save_X/campaign.xml", c.as_bytes()), ("save_X/Campaign.xml", c.as_bytes())],
    ];
    for (i, entries) in cases.iter().enumerate() {
        let zip = zip_with(entries);
        let r = saves::extract_save_zip(&zip, &dst, "save_X");
        assert!(r.is_err(), "case {i} should be rejected");
        assert!(!dst.join("save_X").exists(), "case {i} left a save behind");
        no_temp_left(&dst);
    }
    // Duplicate file names.
    let zip = zip_with(&[
        ("save_D/campaign.xml", c.as_bytes()),
        ("other/campaign.xml", c.as_bytes()),
    ]);
    assert!(saves::extract_save_zip(&zip, &dst, "save_D").is_err());
}

#[test]
fn too_many_entries_are_rejected() {
    assert_eq!(saves::MAX_ENTRIES, 8);
    let dst = temp_dir("entries");
    let c = campaign("x");
    let names: Vec<String> = (0..9).map(|i| format!("f{i}/campaign.xml")).collect();
    let entries: Vec<(&str, &[u8])> = names.iter().map(|n| (n.as_str(), c.as_bytes())).collect();
    let zip = zip_with(&entries);
    let e = saves::extract_save_zip(&zip, &dst, "save_X").unwrap_err();
    assert!(format!("{e:#}").contains("too many files"), "{e:#}");
}

#[test]
fn path_traversal_and_symlink_entries_are_rejected() {
    let dst = temp_dir("trav");
    for bad in ["../campaign.xml", "save_X/../../descriptor.xml", "/save_X/campaign.xml", "C:/save_X/campaign.xml", "save_X\\..\\campaign.xml"] {
        let zip = zip_with(&[(bad, campaign("x").as_bytes())]);
        assert!(saves::extract_save_zip(&zip, &dst, "save_X").is_err(), "should reject {bad:?}");
    }
    let mut w = ZipWriter::new(Cursor::new(Vec::new()));
    let opts = SimpleFileOptions::default();
    w.start_file("save_X/descriptor.xml", opts).unwrap();
    w.write_all(descriptor("x").as_bytes()).unwrap();
    w.add_symlink("save_X/campaign.xml", "/etc/passwd", opts).unwrap();
    let zip = w.finish().unwrap().into_inner();
    assert!(saves::extract_save_zip(&zip, &dst, "save_X").is_err(), "symlink entry must be rejected");
    assert!(!dst.join("save_X").exists());
    no_temp_left(&dst);
}

#[test]
fn streaming_cumulative_unpacked_cap_counts_actual_bytes_across_entries() {
    // Spoofed headers cannot help: the cap is enforced on actual decompressed bytes while streaming.
    let mut total = 0u64;
    let mut out = Vec::new();
    let data = vec![7u8; 200_000];
    let mut r = Cursor::new(data.clone());
    assert_eq!(saves::copy_capped_for_test(&mut r, &mut out, &mut total, 1_000_000).unwrap(), 200_000);
    let mut r = Cursor::new(data.clone());
    let e = saves::copy_capped_for_test(&mut r, &mut out, &mut total, 300_000).unwrap_err();
    assert!(format!("{e:#}").contains("too large when unpacked"));
    assert!(total > 300_000);

    // End to end: a zip bomb style archive whose entries expand hugely is streamed, and a
    // legitimate large-but-allowed save still extracts.
    let dst = temp_dir("bomb");
    let big = format!(r#"<CampaignEngine cl="st"><blob>{}</blob></CampaignEngine>"#, "a".repeat(5_000_000));
    let zip = zip_with(&[("save_B/campaign.xml", &gzip(big.as_bytes()))]);
    assert!(zip.len() < 100_000, "compressed bomb is small: {}", zip.len());
    saves::extract_save_zip(&zip, &dst, "x").unwrap();
    assert_eq!(
        std::fs::metadata(dst.join("save_B/campaign.xml")).unwrap().len(),
        gzip(big.as_bytes()).len() as u64
    );
}

#[test]
fn gzip_bomb_campaign_xml_is_capped() {
    // Small cap for the test path.
    let bomb = gzip(&vec![b' '; 4_000_000]);
    assert!(bomb.len() < 20_000);
    let e = saves::decode_save_xml_bytes(&bomb, 1_000_000, "campaign.xml").unwrap_err();
    assert!(format!("{e:#}").contains("too large"), "{e:#}");
    let ok = saves::decode_save_xml_bytes(&gzip(b"<CampaignEngine/>"), 1_000_000, "campaign.xml").unwrap();
    assert_eq!(ok, "<CampaignEngine/>");
    assert_eq!(saves::MAX_SAVE_XML_BYTES, 256 * 1024 * 1024);

    // Through extraction.
    let dst = temp_dir("gz");
    let zip = zip_with(&[("save_G/campaign.xml", &bomb)]);
    // 4 MB is under the real 256 MB cap, so it is accepted only if valid XML; spaces are not XML.
    assert!(saves::extract_save_zip(&zip, &dst, "x").is_err());
}

#[test]
fn xstream_gadget_tags_and_doctypes_are_rejected() {
    let dst = temp_dir("gadget");
    let bad = [
        r#"<CampaignEngine><x class="java.lang.ProcessBuilder"/></CampaignEngine>"#,
        r#"<CampaignEngine><java.lang.Runtime/></CampaignEngine>"#,
        r#"<CampaignEngine><javax.script.ScriptEngineManager/></CampaignEngine>"#,
        r#"<CampaignEngine><x class="sun.reflect.annotation.AnnotationInvocationHandler"/></CampaignEngine>"#,
        r#"<CampaignEngine><x class="com.sun.org.apache.xalan.internal"/></CampaignEngine>"#,
        r#"<CampaignEngine><groovy.lang.Closure/></CampaignEngine>"#,
        r#"<CampaignEngine><org.codehaus.groovy.runtime.ConvertedClosure/></CampaignEngine>"#,
        r#"<CampaignEngine><dynamic-proxy/></CampaignEngine>"#,
        r#"<CampaignEngine><x class="java.beans.EventHandler"/></CampaignEngine>"#,
        r#"<!DOCTYPE x [<!ENTITY a "b">]><CampaignEngine>&a;</CampaignEngine>"#,
        r#"<CampaignEngine><x class="sun.&#114;eflect.Foo"/></CampaignEngine>"#,
        // M6.3: text-node XStream gadgets must be blocked by GADGET_TEXT_MARKERS (not only tag/attr scan).
        r#"<CampaignEngine><java-class>java.lang.ProcessBuilder</java-class></CampaignEngine>"#,
        r#"<CampaignEngine><java-class>sun.misc.Unsafe</java-class></CampaignEngine>"#,
    ];
    for b in bad {
        for payload in [b.as_bytes().to_vec(), gzip(b.as_bytes())] {
            let zip = zip_with(&[("save_E/campaign.xml", &payload)]);
            assert!(saves::extract_save_zip(&zip, &dst, "x").is_err(), "should reject {b}");
            assert!(!dst.join("save_E").exists());
        }
    }
    // Gadget in descriptor.xml or a .bak copy is rejected too.
    let zip = zip_with(&[
        ("save_E/campaign.xml", campaign("x").as_bytes()),
        ("save_E/descriptor.xml.bak", br#"<SaveGameData><a class="java.lang.ProcessBuilder"/></SaveGameData>"#),
    ]);
    assert!(saves::extract_save_zip(&zip, &dst, "x").is_err());
    no_temp_left(&dst);
}

#[test]
fn malformed_or_wrong_root_xml_is_rejected_but_real_style_passes() {
    saves::validate_save_xml(campaign("real").as_bytes(), "CampaignEngine", "campaign.xml").unwrap();
    saves::validate_save_xml(&gzip(campaign("real").as_bytes()), "CampaignEngine", "campaign.xml").unwrap();
    saves::validate_save_xml(descriptor("d").as_bytes(), "SaveGameData", "descriptor.xml").unwrap();
    saves::validate_save_xml(
        br#"<CampaignEngine><!-- c --><a x="1 &amp; 2"><![CDATA[<b>]]></a><?pi ok?><e/></CampaignEngine>"#,
        "CampaignEngine",
        "campaign.xml",
    )
    .unwrap();
    for bad in [
        "<CampaignEngine><a></CampaignEngine>",
        "<CampaignEngine>",
        "<SaveGameData/>",
        "<CampaignEngine/><CampaignEngine/>",
        "<CampaignEngine>&unknown;</CampaignEngine>",
        "text<CampaignEngine/>",
    ] {
        assert!(saves::validate_save_xml(bad.as_bytes(), "CampaignEngine", "campaign.xml").is_err(), "{bad}");
    }
}

#[test]
fn zip_save_shares_only_allowlisted_files() {
    let src = temp_dir("pack");
    make_save(&src, "save_P_1", "p");
    std::fs::write(src.join("save_P_1/notes.txt"), b"private").unwrap();
    std::fs::create_dir_all(src.join("save_P_1/sub")).unwrap();
    std::fs::write(src.join("save_P_1/sub/x.bin"), b"x").unwrap();
    let zip = saves::zip_save(&src, "save_P_1").unwrap();
    let mut a = zip::ZipArchive::new(Cursor::new(zip.clone())).unwrap();
    let mut names: Vec<String> = (0..a.len()).map(|i| a.by_index(i).unwrap().name().to_string()).collect();
    names.sort();
    assert_eq!(
        names,
        vec![
            "save_P_1/campaign.xml",
            "save_P_1/campaign.xml.bak",
            "save_P_1/descriptor.xml",
            "save_P_1/descriptor.xml.bak"
        ]
    );
    let dst = temp_dir("pack-dst");
    saves::extract_save_zip(&zip, &dst, "x").unwrap();
}

// ---------------------------------------------------------------------------
// Tunnel caps and diagnostics
// ---------------------------------------------------------------------------

#[test]
fn tunnel_caps_total_and_per_peer() {
    assert_eq!(tunnel::MAX_TOTAL_TUNNELS, 32);
    assert_eq!(tunnel::MAX_TUNNELS_PER_PEER, 3);
    let mut c = TunnelCounts::default();
    for _ in 0..3 {
        c.try_acquire("peer-a", 32, 3).unwrap();
    }
    assert_eq!(c.try_acquire("peer-a", 32, 3), Err(TunnelRefusal::PerPeerCap));
    for i in 0..29 {
        c.try_acquire(&format!("peer-{i}"), 32, 3).unwrap();
    }
    assert_eq!(c.total, 32);
    assert_eq!(c.try_acquire("peer-new", 32, 3), Err(TunnelRefusal::TotalCap));
    c.release("peer-a");
    assert_eq!(*c.per_peer.get("peer-a").unwrap(), 2);
    c.try_acquire("peer-a", 32, 3).unwrap();
    assert_eq!(c.total, 32);
}

#[test]
fn tunnel_total_high_watermark_warns_once_until_it_drops() {
    let mut c = TunnelCounts::default();
    for i in 0..23 {
        c.try_acquire(&format!("p{i}"), 32, 3).unwrap();
    }
    assert!(!c.take_total_high_watermark(32), "23/32 is below 75%");
    c.try_acquire("p23", 32, 3).unwrap();
    assert!(c.take_total_high_watermark(32), "24/32 is 75%");
    assert!(!c.take_total_high_watermark(32), "warned only once");
    for i in 0..5 {
        c.release(&format!("p{i}"));
    }
    assert!(!c.take_total_high_watermark(32));
    for i in 0..5 {
        c.try_acquire(&format!("q{i}"), 32, 3).unwrap();
    }
    assert!(c.take_total_high_watermark(32), "warns again after dropping below and rising");
}

#[test]
fn high_watermark_threshold_and_rate_limited_rejections() {
    use multiplayer_helper::diag::*;
    assert!(!above_high_watermark(383, 512));
    assert!(above_high_watermark(384, 512));
    let mut m = std::collections::HashMap::new();
    let t = std::time::Instant::now();
    let iv = Duration::from_secs(10);
    assert_eq!(rejection_log_decision(&mut m, "k", t, iv), Some(0));
    for s in 1..10 {
        assert_eq!(rejection_log_decision(&mut m, "k", t + Duration::from_secs(s), iv), None);
    }
    assert_eq!(rejection_log_decision(&mut m, "k", t + Duration::from_secs(10), iv), Some(9));
}

#[test]
fn rolling_log_is_bounded_and_rotates() {
    use multiplayer_helper::diag::{LOG_FILE_NAME, RollingLog};
    let dir = temp_dir("log");
    let mut log = RollingLog::open(&dir, 4096, 3).unwrap();
    for i in 0..2000 {
        writeln!(log, "line {i} --------------------------------").unwrap();
    }
    log.flush().unwrap();
    let files: Vec<_> = std::fs::read_dir(&dir).unwrap().flatten().collect();
    assert_eq!(files.len(), 4, "current + 3 rotated");
    for f in files {
        assert!(f.metadata().unwrap().len() <= 4096 + 64);
    }
    let current = std::fs::read_to_string(dir.join(LOG_FILE_NAME)).unwrap();
    assert!(current.contains("line 1999"), "newest lines stay in the current log");
}

#[test]
fn mismatch_description_names_specific_mods_and_versions() {
    use multiplayer_helper::parity::{ModProfile, describe_mismatch};
    let p = |mods: &[&str], g: &str, m: &str| {
        ModProfile::from_request(Some(mods.iter().map(|s| s.to_string()).collect()), Some(g.into()), Some(m.into()))
    };
    let host = p(&["multiplayer@1.1.0", "lunalib@2.0"], "0.98.5a-RC10", "1.1.0");
    let guest = p(&["multiplayer@1.0.0", "custom_autofit@1"], "0.98.5a-RC8", "1.1.0");
    let d = describe_mismatch(&host, &guest);
    assert!(d.contains("guest missing [lunalib]"), "{d}");
    assert!(d.contains("guest extra [custom_autofit]"), "{d}");
    assert!(d.contains("multiplayer host=1.1.0 guest=1.0.0"), "{d}");
    assert!(d.contains("Starsector host=0.98.5a-RC10 guest=0.98.5a-RC8"), "{d}");
}

// ---------------------------------------------------------------------------
// Rider approval state
// ---------------------------------------------------------------------------

#[tokio::test]
async fn rider_approval_state_waits_decides_and_caches() {
    use multiplayer_helper::tunnel::{RiderApprovals, RiderDecision};
    let a = RiderApprovals::default();
    let id = a.begin("node-1", "Rider One").expect("pending");
    let p = a.pending();
    assert_eq!(p.len(), 1);
    assert_eq!(p[0].node_id, "node-1");
    assert_eq!(p[0].player_name, "Rider One");
    assert_eq!(p[0].request_id, id);
    assert!(a.decide("node-1", true));
    assert_eq!(a.wait("node-1", id, Duration::from_secs(1)).await, RiderDecision::Allowed);
    assert!(a.pending().is_empty());
    assert!(a.is_approved("node-1"));
    assert!(a.begin("node-1", "Rider One").is_none(), "approved node is not asked again");

    let id2 = a.begin("node-2", "").unwrap();
    assert_eq!(a.pending()[0].player_name, "Player");
    assert!(a.decide("node-2", false));
    assert_eq!(a.wait("node-2", id2, Duration::from_secs(1)).await, RiderDecision::Denied);
    assert!(!a.is_approved("node-2"));

    let id3 = a.begin("node-3", "Slow").unwrap();
    assert_eq!(a.wait("node-3", id3, Duration::from_millis(50)).await, RiderDecision::TimedOut);
    assert!(a.pending().is_empty());
    assert!(!a.decide("node-404", false));

    a.clear();
    assert!(!a.is_approved("node-1"));
}

// ---------------------------------------------------------------------------
// Endpoints
// ---------------------------------------------------------------------------

async fn start_app(saves: &Path) -> SharedApp {
    App::start(Config {
        saves_dir: saves.to_path_buf(),
        online: false,
        use_dht: false,
        update_continue: false,
        identity_file: None,
        ..Config::default()
    })
    .await
    .unwrap()
}

async fn serve(app: SharedApp) -> u16 {
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (tx, rx) = tokio::sync::watch::channel(false);
    std::mem::forget(tx);
    tokio::spawn(bridge::serve(listener, app, rx));
    port
}

async fn http(port: u16, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let body = body.map(|b| b.to_string()).unwrap_or_default();
    let req = format!(
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
        body.len()
    );
    s.write_all(req.as_bytes()).await.unwrap();
    let mut resp = Vec::new();
    s.read_to_end(&mut resp).await.unwrap();
    let text = String::from_utf8(resp).unwrap();
    let (head, body) = text.split_once("\r\n\r\n").unwrap();
    let code: u16 = head.split_whitespace().nth(1).unwrap().parse().unwrap();
    (code, serde_json::from_str(body).unwrap_or(Value::Null))
}

#[tokio::test(flavor = "multi_thread")]
async fn hold_publish_publish_and_refresh_save_endpoints() {
    let saves = temp_dir("hold-host");
    let host = start_app(&saves).await;
    let port = serve(host.clone()).await;

    // New Game: no save yet, room held unpublished.
    let (code, v) = http(port, "POST", "/host/start", Some(json!({"holdPublish": true, "isPublic": true}))).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["published"], json!(false));
    let room = v["roomCode"].as_str().unwrap().to_string();
    assert!(!host.host_published_for_test());

    // Refresh before any save exists: ok, hasSave false.
    let (code, v) = http(port, "POST", "/host/refresh-save", Some(json!({}))).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["hasSave"], json!(false));

    // A guest cannot download while held.
    let guest_saves = temp_dir("hold-guest");
    let guest_port = serve(start_app(&guest_saves).await).await;
    let (code, v) = http(guest_port, "POST", "/join", Some(json!({"roomCode": host.node_addr_code_for_test().await}))).await;
    assert_eq!(code, 409, "held room must refuse joins: {v}");

    // afterGameSave(): the new save appears, publish with its name.
    make_save(&saves, "save_NewGame_1", "ng");
    let (code, v) = http(port, "POST", "/host/publish", Some(json!({"saveName": "save_NewGame_1"}))).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["published"], json!(true));
    assert_eq!(v["roomCode"], json!(room));
    assert_eq!(v["saveName"], json!("save_NewGame_1"));
    assert_eq!(v["hasSave"], json!(true));
    assert!(v["compressedBytes"].as_u64().unwrap() > 0);
    assert!(v["unpackedBytes"].as_u64().unwrap() > 0);
    assert!(host.host_published_for_test());

    // Guest can now join and receives the save.
    let (code, v) = http(guest_port, "POST", "/join", Some(json!({"roomCode": host.node_addr_code_for_test().await}))).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["saveName"], json!("save_NewGame_1"));

    // Host saves again with new content; refresh picks it up.
    std::fs::write(saves.join("save_NewGame_1/descriptor.xml"), descriptor("changed-and-longer-marker")).unwrap();
    let (code, v) = http(port, "POST", "/host/refresh-save", None).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["saveName"], json!("save_NewGame_1"));
    assert_eq!(v["published"], json!(true));
    let expected = saves::zip_save(&saves, "save_NewGame_1").unwrap().len() as u64;
    assert_eq!(v["compressedBytes"].as_u64().unwrap(), expected);

    let (_, v) = http(port, "POST", "/host/stop", None).await;
    assert_eq!(v["stopped"], json!(true));
    let (code, _) = http(port, "POST", "/host/refresh-save", None).await;
    assert_eq!(code, 409);
    let (code, _) = http(port, "POST", "/host/publish", None).await;
    assert_eq!(code, 409);

    // Default host start (no holdPublish) is published immediately.
    let (code, v) = http(port, "POST", "/host/start", Some(json!({"saveName": "save_NewGame_1"}))).await;
    assert_eq!(code, 200, "{v}");
    assert_eq!(v["published"], json!(true));
}

#[tokio::test(flavor = "multi_thread")]
async fn rider_pre_download_approval_allow_deny_and_cache() {
    let saves = temp_dir("rider-host");
    make_save(&saves, "save_Rider_1", "r");
    let host = start_app(&saves).await;
    let port = serve(host.clone()).await;
    let (code, _) = http(port, "POST", "/host/start", Some(json!({"saveName": "save_Rider_1"}))).await;
    assert_eq!(code, 200);
    let host_code = host.node_addr_code_for_test().await;

    // Deny path.
    let g1 = temp_dir("rider-g1");
    let g1_port = serve(start_app(&g1).await).await;
    let hc = host_code.clone();
    let join = tokio::spawn(async move {
        http(g1_port, "POST", "/join", Some(json!({"roomCode": hc, "riderRequested": true, "playerName": "Rider A"}))).await
    });
    let mut pending = Value::Null;
    for _ in 0..100 {
        let (_, v) = http(port, "GET", "/host/pending-rider-approvals", None).await;
        if v["pending"].as_array().map(|a| !a.is_empty()).unwrap_or(false) {
            pending = v;
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(pending["pending"][0]["playerName"], json!("Rider A"), "{pending}");
    let node = pending["pending"][0]["nodeId"].as_str().unwrap().to_string();
    assert!(!join.is_finished(), "join waits for the host decision before downloading");
    assert!(!g1.join("save_Rider_1").exists(), "no save downloaded before approval");
    let (code, v) = http(port, "POST", "/host/rider-approval-decision", Some(json!({"nodeId": node, "allow": false}))).await;
    assert_eq!(code, 200);
    assert_eq!(v["found"], json!(true));
    let (code, v) = join.await.unwrap();
    assert_eq!(code, 409, "{v}");
    assert_eq!(v["error"], json!("The host declined your request to join"));
    assert!(!g1.join("save_Rider_1").exists());

    // Allow path.
    let g2 = temp_dir("rider-g2");
    let g2_port = serve(start_app(&g2).await).await;
    let hc = host_code.clone();
    let join = tokio::spawn(async move {
        http(g2_port, "POST", "/join", Some(json!({"roomCode": hc, "riderRequested": true, "playerName": "Rider B"}))).await
    });
    let mut node = String::new();
    for _ in 0..100 {
        let (_, v) = http(port, "POST", "/host/pending-rider-approvals", None).await;
        if let Some(n) = v["pending"][0]["nodeId"].as_str() {
            node = n.to_string();
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert!(!node.is_empty());
    let (_, v) = http(port, "POST", "/host/rider-approval-decision", Some(json!({"nodeId": node, "allow": true}))).await;
    assert_eq!(v["found"], json!(true));
    assert_eq!(v["allow"], json!(true));
    let (code, v) = join.await.unwrap();
    assert_eq!(code, 200, "{v}");
    assert!(g2.join("save_Rider_1").join("campaign.xml").exists());
    assert!(host.rider_approved_for_test(&node), "approved node cached");

    // Same rider joins again: cached approval, no pending request.
    let (_, _) = http(g2_port, "POST", "/leave", None).await;
    let hc = host_code.clone();
    let (code, v) = tokio::time::timeout(
        Duration::from_secs(20),
        http(g2_port, "POST", "/join", Some(json!({"roomCode": hc, "riderRequested": true, "playerName": "Rider B"}))),
    )
    .await
    .expect("cached approval must not wait");
    assert_eq!(code, 200, "{v}");

    // Backward compatible join without riderRequested is not held for approval.
    let g3 = temp_dir("rider-g3");
    let g3_port = serve(start_app(&g3).await).await;
    let (code, v) = tokio::time::timeout(
        Duration::from_secs(20),
        http(g3_port, "POST", "/join", Some(json!({"roomCode": host_code}))),
    )
    .await
    .expect("legacy join must not wait");
    assert_eq!(code, 200, "{v}");

    // Stopping hosting clears cached approvals.
    http(port, "POST", "/host/stop", None).await;
    assert!(!host.rider_approved_for_test(&node));
    let (code, _) = http(port, "POST", "/host/rider-approval-decision", Some(json!({"allow": true}))).await;
    assert_eq!(code, 400);
}

#[allow(dead_code)]
fn _unused(_: &dyn Read) {}
