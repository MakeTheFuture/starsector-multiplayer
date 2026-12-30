//! Automated tests for the Multiplayer Helper.

use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

use multiplayer_helper::app::{App, Config, HostStartRequest, JoinRequest, SharedApp, State};
use multiplayer_helper::bridge;
use multiplayer_helper::lobby::{self, LobbyAd, LobbyTable};
use multiplayer_helper::saves;
use iroh::{EndpointAddr, SecretKey};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

static COUNTER: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

fn temp_dir(tag: &str) -> PathBuf {
    let n = COUNTER.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    let p = std::env::temp_dir().join(format!(
        "multiplayer-helper-test-{tag}-{}-{n}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&p);
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn make_save(saves: &Path, name: &str, marker: &str) {
    let d = saves.join(name);
    std::fs::create_dir_all(&d).unwrap();
    // Real-style save: only campaign.xml, descriptor.xml and their .bak copies.
    std::fs::write(
        d.join("campaign.xml"),
        format!(r#"<CampaignEngine cl="st" z="1"><seedString>{marker}</seedString><blob>{}</blob></CampaignEngine>"#, marker.repeat(200_000)),
    )
    .unwrap();
    std::fs::write(d.join("descriptor.xml"), format!("<SaveGameData><characterName>{marker}</characterName></SaveGameData>")).unwrap();
    std::fs::write(d.join("campaign.xml.bak"), format!(r#"<CampaignEngine cl="st"><seedString>{marker}</seedString></CampaignEngine>"#)).unwrap();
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

async fn free_port() -> u16 {
    let l = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    l.local_addr().unwrap().port()
}

/// Local Mainline DHT test network shared by all tests (kept alive for the whole run).
fn testnet_bootstrap() -> Vec<String> {
    static NET: std::sync::OnceLock<Vec<String>> = std::sync::OnceLock::new();
    NET.get_or_init(|| {
        let net = mainline::Testnet::builder(5).build().unwrap();
        net.leak();
        net.bootstrap.clone()
    })
    .clone()
}

fn is_short_code(code: &str) -> bool {
    code.len() == 5
        && code
            .bytes()
            .all(|b| lobby::SHORT_CODE_ALPHABET.contains(&b))
}

async fn start_app(saves: &Path, game_port: u16, local_game_port: u16) -> SharedApp {
    start_app_dht(saves, game_port, local_game_port, false).await
}

async fn start_app_dht(saves: &Path, game_port: u16, local_game_port: u16, dht: bool) -> SharedApp {
    App::start(Config {
        saves_dir: saves.to_path_buf(),
        game_port,
        local_game_port,
        online: false,
        use_dht: dht,
        dht_bootstrap: if dht { Some(testnet_bootstrap()) } else { None },
        update_continue: false,
        identity_file: None,
        ..Config::default()
    })
    .await
    .unwrap()
}

/// Minimal HTTP client over a plain TCP socket (like java.net.Socket).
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
    (code, serde_json::from_str(body).unwrap())
}

// ---------------------------------------------------------------------------
// Saves
// ---------------------------------------------------------------------------

#[test]
fn save_discovery_lists_folders_and_marks_validity() {
    let saves = temp_dir("discover");
    make_save(&saves, "save_Alpha_1", "a");
    std::fs::create_dir_all(saves.join("not_a_save")).unwrap();
    std::fs::write(saves.join("loose.txt"), "x").unwrap();
    std::fs::create_dir_all(saves.join(".coop-incoming-123")).unwrap();
    let list = saves::list_saves(&saves);
    assert_eq!(list.len(), 2);
    let alpha = list.iter().find(|s| s.name == "save_Alpha_1").unwrap();
    assert!(alpha.valid);
    assert!(alpha.size_bytes >= 200_000);
    assert!(alpha.last_modified > 0);
    assert!(!list.iter().find(|s| s.name == "not_a_save").unwrap().valid);
}

#[test]
fn zip_and_safe_unzip_round_trip() {
    let src = temp_dir("zip-src");
    let dst = temp_dir("zip-dst");
    make_save(&src, "save_Host_42", "host");
    let zip = saves::zip_save(&src, "save_Host_42").unwrap();
    let out = saves::extract_save_zip(&zip, &dst, "fallback").unwrap();
    assert_eq!(out.folder, "save_Host_42");
    assert_eq!(out.backup, None);
    assert_eq!(
        std::fs::read(dst.join("save_Host_42/campaign.xml")).unwrap(),
        std::fs::read(src.join("save_Host_42/campaign.xml")).unwrap()
    );
    assert_eq!(
        std::fs::read(dst.join("save_Host_42/campaign.xml.bak")).unwrap(),
        std::fs::read(src.join("save_Host_42/campaign.xml.bak")).unwrap()
    );
    // No temporary folders left behind.
    let leftovers: Vec<_> = std::fs::read_dir(&dst)
        .unwrap()
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().starts_with('.'))
        .collect();
    assert!(leftovers.is_empty());
}

#[test]
fn existing_save_is_backed_up_not_overwritten() {
    let src = temp_dir("bak-src");
    let dst = temp_dir("bak-dst");
    make_save(&src, "save_Same", "new");
    make_save(&dst, "save_Same", "old");
    let zip = saves::zip_save(&src, "save_Same").unwrap();
    let out = saves::extract_save_zip(&zip, &dst, "x").unwrap();
    let backup = out.backup.expect("older save should be kept as a backup");
    assert!(backup.starts_with("save_Same.backup-"));
    let bdir = saves::backup_dir_for(&dst);
    assert_eq!(bdir, dst.join("common").join("Multiplayer").join(saves::BACKUP_DIR_NAME), "backups live under saves/common/Multiplayer/save-backups");
    let old = std::fs::read_to_string(bdir.join(&backup).join("campaign.xml")).unwrap();
    assert!(old.contains("old"));
    let new = std::fs::read_to_string(dst.join("save_Same/campaign.xml")).unwrap();
    assert!(new.contains("new"));
    assert_no_backups_in_saves(&dst);
    let _ = std::fs::remove_dir_all(&bdir);
}

fn assert_no_backups_in_saves(saves: &Path) {
    for e in std::fs::read_dir(saves).unwrap().flatten() {
        let n = e.file_name().to_string_lossy().to_string();
        assert!(!n.contains(".backup-"), "saves folder must stay clean, found {n}");
    }
}

#[test]
fn repeated_joins_keep_saves_folder_clean_and_roll_backups() {
    // Each temp dir is its own root, so its sibling backup folder is unique to this test.
    let root = temp_dir("roll-root");
    let src = root.join("src");
    let dst = root.join("saves");
    std::fs::create_dir_all(&src).unwrap();
    std::fs::create_dir_all(&dst).unwrap();
    make_save(&src, "save_Roll", "new");
    make_save(&dst, "save_Roll", "old");
    let zip = saves::zip_save(&src, "save_Roll").unwrap();
    let bdir = saves::backup_dir_for(&dst);
    assert_eq!(bdir, dst.join("common").join("Multiplayer").join(saves::BACKUP_DIR_NAME));
    for i in 0..6 {
        let out = saves::extract_save_zip(&zip, &dst, "x").unwrap();
        assert!(out.backup.is_some(), "join {i} should keep the older save");
        assert_no_backups_in_saves(&dst);
        // Make the next backup's modified time distinct.
        std::thread::sleep(Duration::from_millis(20));
    }
    let kept = std::fs::read_dir(&bdir).unwrap().flatten().count();
    assert!(kept <= saves::MAX_SAVE_BACKUPS, "rolling backups kept {kept}");
    assert!(kept >= 1);
    // The save list never shows backups, even ones left by older versions inside saves/.
    std::fs::create_dir_all(dst.join("save_Roll.backup-123")).unwrap();
    std::fs::write(dst.join("save_Roll.backup-123").join("campaign.xml"), "<campaign/>").unwrap();
    let names: Vec<String> = saves::list_saves(&dst).into_iter().map(|s| s.name).collect();
    assert_eq!(names, vec!["save_Roll".to_string()]);
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn path_traversal_entries_are_rejected() {
    for bad in [
        "../evil.txt",
        "save_X/../../evil.txt",
        "/etc/evil.txt",
        "C:/evil.txt",
        "save_X\\..\\evil.txt",
        "..",
    ] {
        assert!(saves::safe_entry_path(bad).is_err(), "should reject {bad:?}");
    }
    assert!(saves::safe_entry_path("save_X/campaign.xml").is_ok());

    let dst = temp_dir("traversal");
    let outside = dst.parent().unwrap().join("multiplayer-helper-evil.txt");
    let _ = std::fs::remove_file(&outside);
    let zip = zip_with(&[
        ("save_X/campaign.xml", b"<c/>"),
        ("../multiplayer-helper-evil.txt", b"evil"),
    ]);
    assert!(saves::extract_save_zip(&zip, &dst, "save_X").is_err());
    assert!(!outside.exists());
    assert!(!dst.join("save_X").exists());

    let zip = zip_with(&[("/tmp/multiplayer-helper-abs/campaign.xml", b"<c/>")]);
    assert!(saves::extract_save_zip(&zip, &dst, "save_X").is_err());

    // Not a save at all.
    let zip = zip_with(&[("random/file.txt", b"hi")]);
    assert!(saves::extract_save_zip(&zip, &dst, "random").is_err());

    for bad in ["..", "a/b", "a\\b", ".hidden", ""] {
        assert!(saves::check_save_name(bad).is_err(), "should reject {bad:?}");
    }
}

#[test]
fn continue_preference_is_read_and_updated() {
    let dir = temp_dir("prefs");
    let prefs = dir.join("prefs.xml");
    std::fs::write(
        &prefs,
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n<!DOCTYPE map SYSTEM \"http://java.sun.com/dtd/preferences.dtd\">\n<map MAP_XML_VERSION=\"1.0\">\n  <entry key=\"continue\" value=\"./saves/save_Old_1\"/>\n  <entry key=\"sound\" value=\"false\"/>\n</map>\n",
    )
    .unwrap();
    assert_eq!(saves::read_continue_pref(&prefs).as_deref(), Some("./saves/save_Old_1"));
    assert!(saves::set_continue_save("save_Host_42", Some(&prefs)).unwrap());
    assert_eq!(saves::read_continue_pref(&prefs).as_deref(), Some("./saves/save_Host_42"));
    let text = std::fs::read_to_string(&prefs).unwrap();
    assert!(text.contains("key=\"sound\""));
    assert!(dir.join("prefs.xml.coop-backup").exists());
}

#[test]
fn continue_moves_off_deleted_temporary_joined_save() {
    let dir = temp_dir("continue_deleted");
    let saves = dir.join("saves");
    std::fs::create_dir_all(saves.join("save_Old_1")).unwrap();
    std::fs::write(saves.join("save_Old_1").join("descriptor.xml"), "<d/>").unwrap();
    std::fs::create_dir_all(saves.join("save_Temp_9")).unwrap();
    std::fs::write(saves.join("save_Temp_9").join("descriptor.xml"), "<d/>").unwrap();
    let prefs = dir.join("prefs.xml");
    let write_pref = |v: &str| {
        std::fs::write(&prefs, format!("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n<!DOCTYPE map SYSTEM \"http://java.sun.com/dtd/preferences.dtd\">
<map MAP_XML_VERSION=\"1.0\">
  <entry key=\"continue\" value=\"{v}\"/>
</map>
")).unwrap();
    };
    assert!(saves::continue_points_at("./saves/save_Temp_9", "save_Temp_9"));
    assert!(saves::continue_points_at("/games/starsector/./saves/save_Temp_9/", "save_Temp_9"));
    assert!(saves::continue_points_at(".\\saves\\save_Temp_9", "save_Temp_9"));
    assert!(!saves::continue_points_at("./saves/save_Temp_9_extra", "save_Temp_9"));

    // Continue points at the temporary save: after deletion it moves to the remaining save.
    write_pref("./saves/save_Temp_9");
    std::fs::remove_dir_all(saves.join("save_Temp_9")).unwrap();
    assert_eq!(
        saves::retarget_continue_after_delete(&saves, "save_Temp_9", Some(&prefs)).as_deref(),
        Some("save_Old_1")
    );
    assert_eq!(saves::read_continue_pref(&prefs).as_deref(), Some("./saves/save_Old_1"));

    // Continue points elsewhere: untouched.
    write_pref("./saves/save_Old_1");
    assert_eq!(saves::retarget_continue_after_delete(&saves, "save_Temp_9", Some(&prefs)), None);
    assert_eq!(saves::read_continue_pref(&prefs).as_deref(), Some("./saves/save_Old_1"));

    // No save left: Continue is cleared instead of naming the deleted folder.
    std::fs::remove_dir_all(saves.join("save_Old_1")).unwrap();
    write_pref("/games/starsector/saves/save_Temp_9");
    assert_eq!(
        saves::retarget_continue_after_delete(&saves, "save_Temp_9", Some(&prefs)).as_deref(),
        Some("")
    );
    assert_eq!(saves::read_continue_pref(&prefs).as_deref(), Some(""));
    let _ = std::fs::remove_dir_all(&dir);
}

// ---------------------------------------------------------------------------
// Room codes and passwords
// ---------------------------------------------------------------------------

#[test]
fn room_code_round_trip() {
    let id = SecretKey::generate().public();
    let relay: iroh::RelayUrl = "https://use1-1.relay.n0.iroh.link./".parse().unwrap();
    let addr = EndpointAddr::new(id)
        .with_relay_url(relay)
        .with_ip_addr("203.0.113.7:41234".parse().unwrap())
        .with_ip_addr("[2001:db8::1]:5000".parse().unwrap());
    let code = lobby::encode_room_code(&addr);
    assert!(code.starts_with("CF-"));
    assert!(lobby::looks_like_room_code(&code));
    let decoded = lobby::decode_room_code(&code).unwrap();
    assert_eq!(decoded, addr);

    // Spaces, lower case and missing dashes still work.
    let messy = code.to_lowercase().replace('-', " ");
    assert_eq!(lobby::decode_room_code(&messy).unwrap(), addr);

    // A mistyped character is caught.
    let mut chars: Vec<char> = code.chars().collect();
    let i = 5;
    chars[i] = if chars[i] == 'A' { 'B' } else { 'A' };
    let typo: String = chars.into_iter().collect();
    assert!(lobby::decode_room_code(&typo).is_err());
    assert!(lobby::decode_room_code("CF-1234").is_err());

    // Only the node id (as resolved by the online lookup).
    let bare = EndpointAddr::new(id);
    assert_eq!(lobby::decode_room_code(&lobby::encode_room_code(&bare)).unwrap(), bare);
}

#[test]
fn password_hash_verification() {
    let stored = lobby::hash_password("correct horse");
    assert!(stored.is_some());
    assert_eq!(stored.as_deref().unwrap().len(), 64);
    assert_ne!(stored.as_deref(), Some("correct horse"));
    assert!(lobby::verify_password_hash(
        stored.as_deref(),
        lobby::hash_password("correct horse").as_deref()
    ));
    assert!(!lobby::verify_password_hash(
        stored.as_deref(),
        lobby::hash_password("wrong").as_deref()
    ));
    assert!(!lobby::verify_password_hash(stored.as_deref(), None));
    // Rooms without a password accept anyone.
    assert!(lobby::hash_password("").is_none());
    assert!(lobby::verify_password_hash(None, None));
    assert!(lobby::verify_password_hash(None, Some("anything")));
}

#[test]
fn lobby_ads_are_signed_and_tampering_is_detected() {
    let key = SecretKey::generate();
    let ad = sample_ad(key.public(), "r1", 1000);
    let mut signed = lobby::SignedAd::sign(ad, &key);
    assert!(signed.verify());
    signed.ad.room_name = "Hijacked".into();
    assert!(!signed.verify());

    let other = SecretKey::generate();
    let forged = lobby::SignedAd::sign(sample_ad(key.public(), "r1", 1000), &other);
    assert!(!forged.verify());

    // The password itself never appears in an advertisement.
    let json = serde_json::to_string(&lobby::SignedAd::sign(sample_ad(key.public(), "r1", 1), &key)).unwrap();
    assert!(!json.contains("password\""));
    assert!(json.contains("hasPassword"));
}

fn sample_ad(id: iroh::EndpointId, room: &str, ts: u64) -> LobbyAd {
    LobbyAd {
        campaign_id: String::new(),
        room_id: room.into(),
        room_name: "Friday co-op".into(),
        host_name: "Host".into(),
        starsector_version: "0.98.5a-RC10".into(),
        mod_list_hash: "abc".into(),
        has_password: true,
        player_count: 1,
        max_players: 2,
        node_addr: EndpointAddr::new(id),
        timestamp: ts,
        closed: false,
        short_code: String::new(),
        pvp_enabled: true,
        shared_radar: true,
        shared_surveys: true,
        loot_split: true,
        host_portrait: Default::default(),
        mod_profile: Default::default(),
    }
}

#[test]
fn lobby_table_insert_update_and_expiry() {
    let mut t = LobbyTable::new();
    let a = SecretKey::generate().public();
    let b = SecretKey::generate().public();
    assert!(t.upsert(sample_ad(a, "ra", 100), 1_000));
    assert!(t.upsert(sample_ad(b, "rb", 100), 1_000));
    assert_eq!(t.len(), 2);

    // Update refreshes the entry.
    let mut upd = sample_ad(a, "ra", 200);
    upd.player_count = 2;
    assert!(t.upsert(upd, 10_000));
    assert_eq!(t.len(), 2);
    let view = t.list();
    let va = view.iter().find(|v| v.room_id == "ra").unwrap();
    assert_eq!(va.player_count, 2);
    assert!(va.has_password);
    // Older helpers without a short code still list their full room code.
    assert!(va.room_code.starts_with("CF-"));

    // An older advertisement does not roll the entry back.
    assert!(!t.upsert(sample_ad(a, "ra", 150), 11_000));

    // Expiry: b was last seen at 1_000, a at 10_000.
    let removed = t.prune(22_000, lobby::LOBBY_TTL);
    assert_eq!(removed, 1);
    assert_eq!(t.len(), 1);
    assert!(t.get_by_room_id("ra").is_some());
    assert_eq!(t.prune(40_000, lobby::LOBBY_TTL), 1);
    assert!(t.is_empty());

    // A closed advertisement removes the lobby right away.
    t.upsert(sample_ad(a, "ra", 300), 50_000);
    let mut closed = sample_ad(a, "ra", 400);
    closed.closed = true;
    t.upsert(closed, 50_000);
    assert!(t.is_empty());
}

// ---------------------------------------------------------------------------
// Local bridge
// ---------------------------------------------------------------------------

#[tokio::test(flavor = "multi_thread")]
async fn bridge_endpoints() {
    let saves = temp_dir("bridge");
    make_save(&saves, "save_Bridge_1", "b");
    let app = start_app(&saves, 19420, 19420).await;
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (tx, rx) = tokio::sync::watch::channel(false);
    tokio::spawn(bridge::serve(listener, app.clone(), rx));

    let (code, v) = http(port, "GET", "/health", None).await;
    assert_eq!(code, 200);
    assert_eq!(v["ok"], true);
    assert_eq!(v["status"], "Online");
    assert_eq!(v["version"], "1.1.0");
    assert_eq!(v["nodeId"], app.node_id());

    let (code, v) = http(port, "GET", "/saves", None).await;
    assert_eq!(code, 200);
    assert_eq!(v["saves"][0]["name"], "save_Bridge_1");
    assert_eq!(v["saves"][0]["valid"], true);
    assert!(v["saves"][0]["sizeBytes"].as_u64().unwrap() > 0);
    assert!(v["saves"][0]["lastModified"].as_u64().unwrap() > 0);

    let (code, v) = http(port, "GET", "/lobbies", None).await;
    assert_eq!(code, 200);
    assert_eq!(v["lobbies"].as_array().unwrap().len(), 0);

    let (code, v) = http(port, "GET", "/status", None).await;
    assert_eq!(code, 200);
    assert_eq!(v["state"], "idle");
    assert_eq!(v["message"], "Online");
    assert_eq!(v["bytesTransferred"], 0);

    // Host a private game through the bridge.
    let (code, v) = http(
        port,
        "POST",
        "/host/start",
        Some(json!({"roomName": "R", "hostName": "H", "saveName": "save_Bridge_1", "isPublic": false, "password": "pw", "modListHash": "m", "starsectorVersion": "0.98.5a-RC10"})),
    )
    .await;
    assert_eq!(code, 200, "{v}");
    assert!(is_short_code(v["roomCode"].as_str().unwrap()), "{v}");
    assert_eq!(v["isPublic"], false);
    assert_eq!(v["localGamePort"], 19420);
    let (_, v) = http(port, "GET", "/status", None).await;
    assert_eq!(v["state"], "hosting");
    assert_eq!(v["message"], "Waiting for a guest to join");

    let (code, _) = http(port, "POST", "/host/stop", Some(json!({}))).await;
    assert_eq!(code, 200);
    let (_, v) = http(port, "GET", "/status", None).await;
    assert_eq!(v["state"], "idle");

    let (code, v) = http(port, "POST", "/join", Some(json!({"roomCode": "CF-0000", "password": ""}))).await;
    assert_eq!(code, 409);
    assert_eq!(v["ok"], false);
    assert!(v["error"].as_str().unwrap().contains("room code"));

    let (code, _) = http(port, "GET", "/nope", None).await;
    assert_eq!(code, 404);
    let _ = tx.send(true);
    app.shutdown().await;
}

// ---------------------------------------------------------------------------
// End-to-end over iroh
// ---------------------------------------------------------------------------

/// Echo server standing in for the host game's co-op TCP port.
async fn echo_server() -> u16 {
    let l = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let port = l.local_addr().unwrap().port();
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else { break };
            tokio::spawn(async move {
                let (mut r, mut w) = s.split();
                let _ = tokio::io::copy(&mut r, &mut w).await;
            });
        }
    });
    port
}

#[tokio::test(flavor = "multi_thread")]
async fn two_nodes_transfer_save_and_tunnel_tcp() {
    let host_saves = temp_dir("e2e-host");
    let guest_saves = temp_dir("e2e-guest");
    make_save(&host_saves, "save_Host_e2e", "e2e");
    let game_port = echo_server().await;
    let guest_local_port = free_port().await;

    // Private room: the short code is resolved through the (local) Mainline DHT.
    let host = start_app_dht(&host_saves, game_port, game_port, true).await;
    let guest = start_app_dht(&guest_saves, free_port().await, guest_local_port, true).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("E2E".into()),
            save_name: Some("save_Host_e2e".into()),
            is_public: Some(false),
            password: Some("sector-7".into()),
            mod_list_hash: Some("mods-v1".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(is_short_code(&started.room_code), "{}", started.room_code);

    // Wrong password is refused with a player-friendly message.
    let err = guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: Some("nope".into()),
            mod_list_hash: Some("mods-v1".into()),
    ..Default::default()
        })
        .await
        .unwrap_err();
    assert_eq!(err, "Wrong room password");
    assert_eq!(guest.status().await.state, State::Error);

    // Different mods are refused.
    let err = guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: Some("sector-7".into()),
            mod_list_hash: Some("mods-v2".into()),
    ..Default::default()
        })
        .await
        .unwrap_err();
    assert_eq!(err, "Your mods do not match the host's mods");

    // Correct password: the save is copied.
    let joined = guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: Some("sector-7".into()),
            mod_list_hash: Some("mods-v1".into()),
    ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_Host_e2e");
    assert_eq!(joined.local_game_port, guest_local_port);
    for f in ["campaign.xml", "descriptor.xml", "campaign.xml.bak"] {
        assert_eq!(
            std::fs::read(guest_saves.join("save_Host_e2e").join(f)).unwrap(),
            std::fs::read(host_saves.join("save_Host_e2e").join(f)).unwrap(),
            "{f} differs"
        );
    }
    let st = guest.status().await;
    assert_eq!(st.state, State::Connected);
    assert_eq!(st.message, "Connected to host");
    assert!(st.total_bytes > 0);
    assert_eq!(st.bytes_transferred, st.total_bytes);

    // Game tunnel: guest game -> local port -> iroh -> host game port -> echo.
    let mut game = TcpStream::connect(("127.0.0.1", joined.local_game_port)).await.unwrap();
    let payload: Vec<u8> = (0..300_000u32).map(|i| (i % 251) as u8).collect();
    game.write_all(&payload).await.unwrap();
    let mut echoed = vec![0u8; payload.len()];
    tokio::time::timeout(Duration::from_secs(20), game.read_exact(&mut echoed))
        .await
        .expect("tunnel timed out")
        .unwrap();
    assert_eq!(echoed, payload);

    // A second local connection gets its own tunnel.
    let mut game2 = TcpStream::connect(("127.0.0.1", joined.local_game_port)).await.unwrap();
    game2.write_all(b"hello host").await.unwrap();
    let mut buf = [0u8; 10];
    tokio::time::timeout(Duration::from_secs(10), game2.read_exact(&mut buf)).await.unwrap().unwrap();
    assert_eq!(&buf, b"hello host");

    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(host.status().await.peer_count, 2);

    guest.leave().await;
    assert_eq!(guest.status().await.state, State::Idle);
    host.host_stop().await;
    guest.shutdown().await;
    host.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn public_lobby_is_advertised_over_gossip() {
    let host_saves = temp_dir("gossip-host");
    let guest_saves = temp_dir("gossip-guest");
    make_save(&host_saves, "save_Public_1", "p");
    let host = start_app(&host_saves, free_port().await, 0).await;
    let guest = start_app(&guest_saves, free_port().await, 0).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("Public room".into()),
            host_name: Some("Alice".into()),
            save_name: Some("save_Public_1".into()),
            is_public: Some(true),
            password: Some("secret".into()),
            mod_list_hash: Some("m".into()),
            starsector_version: Some("0.98.5a-RC10".into()),
            ..Default::default()
        })
        .await
        .unwrap();

    // Introduce the guest to the host in the lobby channel (online this is done by the DHT).
    guest
        .introduce_lobby_peer(host.endpoint.addr())
        .await
        .unwrap();

    let mut seen = None;
    for _ in 0..100 {
        let list = guest.lobbies().await;
        if let Some(l) = list.into_iter().find(|l| l.room_id == started.room_id) {
            seen = Some(l);
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    let l = seen.expect("public lobby should appear on the guest");
    assert_eq!(l.room_name, "Public room");
    assert_eq!(l.host_name, "Alice");
    assert!(l.has_password);
    assert_eq!(l.room_code, started.room_code);
    assert!(is_short_code(&l.room_code));

    // Joining from the list by short room id works too.
    let joined = guest
        .join(JoinRequest {
            room_code: started.room_id.clone(),
            password: Some("secret".into()),
            mod_list_hash: Some("m".into()),
    ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_Public_1");
    guest.leave().await;

    // Stopping the host removes the lobby.
    host.host_stop().await;
    let mut gone = false;
    for _ in 0..50 {
        if guest.lobbies().await.is_empty() {
            gone = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    assert!(gone, "lobby should disappear after the host stops");
    guest.shutdown().await;
    host.shutdown().await;
}

// ---------------------------------------------------------------------------
// Short 5-character room codes
// ---------------------------------------------------------------------------

#[test]
fn short_room_code_generation_and_normalization() {
    for bad in *b"01OIL" {
        assert!(!lobby::SHORT_CODE_ALPHABET.contains(&bad));
    }
    assert_eq!(lobby::SHORT_CODE_ALPHABET.len(), 31);
    let mut seen = std::collections::HashSet::new();
    for _ in 0..2000 {
        let c = lobby::new_short_code();
        assert!(is_short_code(&c), "{c}");
        seen.insert(c);
    }
    assert!(seen.len() > 1900, "codes should be random");

    assert_eq!(lobby::normalize_short_code("K7M2P").as_deref(), Some("K7M2P"));
    assert_eq!(lobby::normalize_short_code("k7m2p").as_deref(), Some("K7M2P"));
    assert_eq!(lobby::normalize_short_code(" k7-m2 p ").as_deref(), Some("K7M2P"));
    assert_eq!(lobby::normalize_short_code("K7M2"), None);
    assert_eq!(lobby::normalize_short_code("K7M2PQ"), None);
    assert_eq!(lobby::normalize_short_code("K0M2P"), None);
    assert_eq!(lobby::normalize_short_code("KIM2P"), None);
    assert_eq!(lobby::normalize_short_code("KLM2P"), None);
    // Legacy codes are not short codes.
    assert_eq!(lobby::normalize_short_code("CF-AAAA-BBBB"), None);
}

#[tokio::test(flavor = "multi_thread")]
async fn short_room_code_resolves_over_local_dht_for_private_room() {
    let host_saves = temp_dir("short-host");
    let guest_saves = temp_dir("short-guest");
    make_save(&host_saves, "save_Short_1", "s");
    let host = start_app_dht(&host_saves, echo_server().await, 0, true).await;
    let guest = start_app_dht(&guest_saves, free_port().await, free_port().await, true).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("Private".into()),
            save_name: Some("save_Short_1".into()),
            is_public: Some(false),
            password: Some("pw".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(is_short_code(&started.room_code), "{}", started.room_code);
    assert_eq!(host.status().await.room_code.as_deref(), Some(started.room_code.as_str()));
    // Private rooms are not listed.
    assert!(guest.lobbies().await.is_empty());

    // Wrong password with the short code typed in lower case and with a dash.
    let typed = format!("{}-{}", started.room_code[..2].to_lowercase(), started.room_code[2..].to_lowercase());
    let err = guest
        .join(JoinRequest {
            room_code: typed.clone(),
            password: Some("bad".into()),
            ..Default::default()
        })
        .await
        .unwrap_err();
    assert_eq!(err, "Wrong room password");

    let joined = guest
        .join(JoinRequest {
            room_code: typed,
            password: Some("pw".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_Short_1");
    assert_eq!(joined.room_code, started.room_code);
    assert_eq!(joined.node_id, host.node_id());
    guest.leave().await;

    // Unknown short code gives a friendly error.
    let mut unknown = lobby::new_short_code();
    while unknown == started.room_code {
        unknown = lobby::new_short_code();
    }
    let err = guest
        .join(JoinRequest {
            room_code: unknown,
            ..Default::default()
        })
        .await
        .unwrap_err();
    assert!(err.starts_with("Could not find a game"), "{err}");

    // After the host stops, the code no longer resolves.
    host.host_stop().await;
    let mut gone = false;
    for _ in 0..20 {
        let r = guest
            .join(JoinRequest {
                room_code: started.room_code.clone(),
                password: Some("pw".into()),
                ..Default::default()
            })
            .await;
        if let Err(e) = r
            && e.starts_with("Could not find a game")
        {
            gone = true;
            break;
        }
        guest.leave().await;
        tokio::time::sleep(Duration::from_millis(500)).await;
    }
    assert!(gone, "closed room code should stop resolving");
    guest.shutdown().await;
    host.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn short_room_code_resolves_from_public_lobby_list_and_legacy_codes_still_work() {
    let host_saves = temp_dir("shortpub-host");
    let guest_saves = temp_dir("shortpub-guest");
    make_save(&host_saves, "save_ShortPub_1", "sp");
    // No DHT here: public rooms resolve from the lobby list heard over gossip.
    let host = start_app(&host_saves, free_port().await, 0).await;
    let guest = start_app(&guest_saves, free_port().await, 0).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("Public".into()),
            save_name: Some("save_ShortPub_1".into()),
            is_public: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(is_short_code(&started.room_code));
    guest.introduce_lobby_peer(host.endpoint.addr()).await.unwrap();
    let mut listed = false;
    for _ in 0..100 {
        if guest.lobbies().await.iter().any(|l| l.room_code == started.room_code) {
            listed = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    assert!(listed, "public list should show the short room code");

    let joined = guest
        .join(JoinRequest {
            room_code: started.room_code.to_lowercase(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_ShortPub_1");
    assert_eq!(joined.room_code, started.room_code);
    guest.leave().await;

    // Legacy full CF-... code still joins directly.
    let legacy = lobby::encode_room_code(&host.endpoint.addr());
    assert!(legacy.starts_with("CF-"));
    let joined = guest
        .join(JoinRequest {
            room_code: legacy.clone(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.node_id, host.node_id());
    assert_eq!(joined.room_code, legacy);
    guest.leave().await;

    guest.shutdown().await;
    host.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn host_start_returns_quickly_and_status_is_not_blocked() {
    let saves = temp_dir("fast-host");
    make_save(&saves, "save_Fast_1", "f");
    // DHT enabled, but pointed at an address where nothing answers, so online
    // room-code checks and publishing would be slow if they ran inline.
    let app = App::start(Config {
        saves_dir: saves.clone(),
        online: false,
        use_dht: true,
        dht_bootstrap: Some(vec!["192.0.2.1:1".into()]),
        update_continue: false,
        identity_file: None,
        ..Config::default()
    })
    .await
    .unwrap();
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (tx, rx) = tokio::sync::watch::channel(false);
    tokio::spawn(bridge::serve(listener, app.clone(), rx));

    let t0 = std::time::Instant::now();
    let start = tokio::spawn(http(
        port,
        "POST",
        "/host/start",
        Some(json!({"roomName": "Fast", "saveName": "save_Fast_1", "isPublic": true})),
    ));
    // Poll /status while the host session is starting; none of these may hang.
    let mut polls = 0;
    while !start.is_finished() || polls == 0 {
        let p0 = std::time::Instant::now();
        let (code, _) = tokio::time::timeout(Duration::from_secs(2), http(port, "GET", "/status", None))
            .await
            .expect("/status blocked while host/start was running");
        assert_eq!(code, 200);
        assert!(p0.elapsed() < Duration::from_secs(2), "/status took {:?}", p0.elapsed());
        polls += 1;
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    let (code, v) = start.await.unwrap();
    let elapsed = t0.elapsed();
    assert_eq!(code, 200, "{v}");
    assert!(is_short_code(v["roomCode"].as_str().unwrap()), "{v}");
    assert!(elapsed < Duration::from_secs(2), "host/start took {elapsed:?}");
    let (_, v) = http(port, "GET", "/status", None).await;
    assert_eq!(v["state"], "hosting");
    assert!(is_short_code(v["roomCode"].as_str().unwrap()), "{v}");

    // Hosting again replaces the previous session and is still quick.
    let t1 = std::time::Instant::now();
    let (code, v) = http(port, "POST", "/host/start", Some(json!({"roomName": "Fast2"}))).await;
    assert_eq!(code, 200, "{v}");
    assert!(is_short_code(v["roomCode"].as_str().unwrap()));
    assert!(t1.elapsed() < Duration::from_secs(2), "second host/start took {:?}", t1.elapsed());

    let _ = tx.send(true);
    app.shutdown().await;
}


#[tokio::test(flavor = "multi_thread")]
async fn host_start_leaves_a_stale_joined_game_first() {
    let host_saves = temp_dir("hs-leave-host");
    let guest_saves = temp_dir("hs-leave-guest");
    make_save(&host_saves, "save_Host_leave", "h");
    make_save(&guest_saves, "save_Guest_own", "g");
    let game_port = echo_server().await;
    let host = start_app_dht(&host_saves, game_port, game_port, true).await;
    let guest = start_app_dht(&guest_saves, free_port().await, free_port().await, true).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("Leave".into()),
            save_name: Some("save_Host_leave".into()),
            is_public: Some(false),
            ..Default::default()
        })
        .await
        .unwrap();
    guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: None,
            mod_list_hash: None,
    ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(guest.status().await.state, State::Connected);

    // The guest (still joined, e.g. after restarting Starsector without clicking Leave)
    // clicks Host Game: it must leave the old game and start hosting.
    let hosted = guest
        .host_start(HostStartRequest {
            room_name: Some("Mine".into()),
            save_name: Some("save_Guest_own".into()),
            is_public: Some(false),
            ..Default::default()
        })
        .await
        .expect("Host Game while still joined should leave the old game first");
    assert!(is_short_code(&hosted.room_code), "{}", hosted.room_code);
    assert_eq!(guest.status().await.state, State::Hosting);

    guest.shutdown().await;
    host.shutdown().await;
}


#[tokio::test(flavor = "multi_thread")]
async fn claim_endpoint_prevents_two_windows_from_sharing_one_helper() {
    let saves = temp_dir("claim");
    let app = start_app(&saves, 19420, 19420).await;
    assert!(app.try_claim("win-1").await);
    assert!(app.try_claim("win-1").await, "same window can refresh its claim");
    assert!(!app.try_claim("win-2").await, "second window must skip an already-claimed port");
    app.shutdown().await;
}


#[test]
fn guest_fleet_keys_are_isolated_per_helper_identity() {
    let dir = std::env::temp_dir().join(format!("coop-guest-iso-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let k1 = multiplayer_helper::extras::scoped_guest_key("nodeAAAA111122223333", "MN-123456");
    let k2 = multiplayer_helper::extras::scoped_guest_key("nodeBBBB444455556666", "MN-123456");
    assert_ne!(k1, k2);
    multiplayer_helper::extras::store_guest_fleet(&dir, &k1, "credits=100\n").unwrap();
    multiplayer_helper::extras::store_guest_fleet(&dir, &k2, "credits=250\n").unwrap();
    assert_eq!(multiplayer_helper::extras::load_guest_fleet(&dir, &k1).as_deref(), Some("credits=100\n"));
    assert_eq!(multiplayer_helper::extras::load_guest_fleet(&dir, &k2).as_deref(), Some("credits=250\n"));
    let _ = std::fs::remove_dir_all(&dir);
}

// ---------------------------------------------------------------------------
// 0.9.0
// ---------------------------------------------------------------------------

#[test]
fn helper_version_is_0_9_0() {
    assert_eq!(multiplayer_helper::VERSION, "1.1.0");
    // ../mod_info.json belongs to the Java mod and is bumped separately; report only.
    if let Ok(text) = std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("../mod_info.json")) {
        let v: Value = serde_json::from_str(&text).unwrap();
        if v["version"] != "1.1.0" {
            eprintln!("note: mod_info.json is still at {} (expected 0.9.0 once the mod build is updated)", v["version"]);
        }
    }
}

fn mtime(p: &Path) -> std::time::SystemTime {
    std::fs::metadata(p).unwrap().modified().unwrap()
}

fn set_old(p: &Path, t: std::time::SystemTime) {
    let mut o = std::fs::OpenOptions::new();
    o.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        o.custom_flags(0x0200_0000);
    }
    o.open(p).unwrap().set_modified(t).unwrap();
}

fn make_old(saves: &Path, name: &str) {
    let old = std::time::SystemTime::now() - Duration::from_secs(3 * 24 * 3600);
    let d = saves.join(name);
    for f in ["descriptor.xml", "campaign.xml"] {
        set_old(&d.join(f), old);
    }
    set_old(&d, old);
}

fn assert_newest(saves: &Path, target: &str) {
    let t = saves.join(target);
    for f in ["descriptor.xml", "campaign.xml"] {
        assert!(mtime(&t.join(f)) > std::time::SystemTime::now() - Duration::from_secs(600), "{target}/{f} not bumped");
    }
    for entry in std::fs::read_dir(saves).unwrap() {
        let p = entry.unwrap().path();
        if !p.is_dir() || p.file_name().unwrap() == target {
            continue;
        }
        assert!(mtime(&t) >= mtime(&p), "{target} folder is older than {}", p.display());
        for f in ["descriptor.xml", "campaign.xml"] {
            if p.join(f).is_file() {
                assert!(mtime(&t.join(f)) >= mtime(&p.join(f)), "{target}/{f} older than other save");
            }
        }
    }
}

#[test]
fn bump_save_mtime_makes_save_newest() {
    let saves = temp_dir("bump");
    make_save(&saves, "save_Target_1", "t");
    make_save(&saves, "save_Other_2", "o");
    make_old(&saves, "save_Target_1");
    assert!(mtime(&saves.join("save_Target_1")) < mtime(&saves.join("save_Other_2")));
    saves::bump_save_mtime(&saves, "save_Target_1").unwrap();
    assert_newest(&saves, "save_Target_1");
    assert!(saves::bump_save_mtime(&saves, "save_Missing_9").is_err());
    assert!(saves::bump_save_mtime(&saves, "../escape").is_err());
    let _ = std::fs::remove_dir_all(&saves);
}

#[tokio::test(flavor = "multi_thread")]
async fn host_start_bumps_selected_save_for_continue() {
    let saves = temp_dir("bump-host");
    make_save(&saves, "save_Hosted_1", "h");
    make_save(&saves, "save_Newer_2", "n");
    make_old(&saves, "save_Hosted_1");
    let host = start_app(&saves, free_port().await, free_port().await).await;
    host.host_start(HostStartRequest {
        save_name: Some("save_Hosted_1".into()),
        is_public: Some(false),
        ..Default::default()
    })
    .await
    .unwrap();
    assert_newest(&saves, "save_Hosted_1");
    host.shutdown().await;
    let _ = std::fs::remove_dir_all(&saves);
}

#[tokio::test(flavor = "multi_thread")]
async fn join_bumps_copied_save_and_matching_mods_connect() {
    let host_saves = temp_dir("bump-join-host");
    let guest_saves = temp_dir("bump-join-guest");
    make_save(&host_saves, "save_Shared_1", "s");
    make_save(&guest_saves, "save_Local_2", "l");
    let host = start_app(&host_saves, free_port().await, free_port().await).await;
    let guest = start_app(&guest_saves, free_port().await, free_port().await).await;
    let started = host
        .host_start(HostStartRequest {
            save_name: Some("save_Shared_1".into()),
            is_public: Some(false),
            enabled_mods: Some(vec!["multiplayer@0.9.0".into(), "lunalib@2.0".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("0.10.0".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    let addr = host.my_addr().await;
    let joined = guest
        .join(JoinRequest {
            room_code: lobby::encode_room_code(&addr),
            enabled_mods: Some(vec!["lunalib@2.0".into(), "multiplayer@0.9.0".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("0.10.0".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_Shared_1");
    assert_eq!(guest.status().await.state, State::Connected);
    // The copied save may carry old zip timestamps; it must still be the newest.
    assert_newest(&guest_saves, "save_Shared_1");
    guest.shutdown().await;
    host.shutdown().await;
    let _ = started;
}

#[tokio::test(flavor = "multi_thread")]
async fn mod_mismatch_is_reported_before_save_download() {
    let host_saves = temp_dir("mm-host");
    let guest_saves = temp_dir("mm-guest");
    make_save(&host_saves, "save_MM_1", "m");
    let host = start_app(&host_saves, free_port().await, free_port().await).await;
    let guest = start_app(&guest_saves, free_port().await, free_port().await).await;
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (tx, rx) = tokio::sync::watch::channel(false);
    tokio::spawn(bridge::serve(listener, guest.clone(), rx));

    let started = host
        .host_start(HostStartRequest {
            save_name: Some("save_MM_1".into()),
            is_public: Some(false),
            enabled_mods: Some(vec!["multiplayer@0.9.0".into(), "lunalib@2.0".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("0.10.0".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    let code = lobby::encode_room_code(&host.my_addr().await);
    let _ = started;

    let (c, v) = http(
        port,
        "POST",
        "/join",
        Some(json!({
            "roomCode": code,
            "enabledMods": ["multiplayer@0.9.0", "lunalib@2.0", "custom_autofit@1.0"],
            "gameVersion": "0.98.5a-RC10",
            "modVersion": "0.10.0"
        })),
    )
    .await;
    assert_eq!(c, 409, "{v}");
    assert_eq!(v["ok"], false);
    assert_eq!(v["state"], "mod_mismatch");

    let (c, v) = http(port, "GET", "/status", None).await;
    assert_eq!(c, 200);
    assert_eq!(v["state"], "mod_mismatch", "{v}");
    assert_eq!(v["hostMods"], json!(["multiplayer@0.9.0", "lunalib@2.0"]));
    assert_eq!(v["clientMods"], json!(["multiplayer@0.9.0", "lunalib@2.0", "custom_autofit@1.0"]));
    assert_eq!(v["hostGameVersion"], "0.98.5a-RC10");
    assert_eq!(v["clientGameVersion"], "0.98.5a-RC10");
    assert_eq!(v["hostModVersion"], "0.10.0");
    assert_eq!(v["clientModVersion"], "0.10.0");
    assert_eq!(v["bytesTransferred"], 0);
    assert!(!guest_saves.join("save_MM_1").exists(), "save must not be copied on mismatch");

    // Mod version difference alone is also a mismatch.
    let (c, _) = http(
        port,
        "POST",
        "/join",
        Some(json!({"roomCode": code, "enabledMods": ["multiplayer@0.9.0", "lunalib@2.0"], "modVersion": "0.8.0"})),
    )
    .await;
    assert_eq!(c, 409);
    let (_, v) = http(port, "GET", "/status", None).await;
    assert_eq!(v["state"], "mod_mismatch");
    assert_eq!(v["clientModVersion"], "0.8.0");

    // Matching lists connect, and the mismatch details disappear from /status.
    let (c, v) = http(
        port,
        "POST",
        "/join",
        Some(json!({"roomCode": code, "enabledMods": ["lunalib@2.0", "multiplayer@0.9.0"], "modVersion": "0.10.0"})),
    )
    .await;
    assert_eq!(c, 200, "{v}");
    let (_, v) = http(port, "GET", "/status", None).await;
    assert_eq!(v["state"], "connected");
    assert!(v["hostMods"].is_null());
    assert_eq!(v["helperVersion"], "1.1.0");

    let _ = tx.send(true);
    guest.shutdown().await;
    host.shutdown().await;
}

// ---------------------------------------------------------------------------
// Lobby browser ping probes
// ---------------------------------------------------------------------------

mod ping_probes {
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::{Duration, Instant};

    use iroh::EndpointAddr;
    use iroh::endpoint::presets;
    use iroh::protocol::Router;
    use iroh::{Endpoint, RelayMode, SecretKey};
    use multiplayer_helper::app::{HostStartRequest, JoinRequest};
    use multiplayer_helper::ping::{self, PingProber, PingResponder};

    use super::*;

    async fn local_endpoint() -> Endpoint {
        Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .secret_key(SecretKey::generate())
            .bind()
            .await
            .unwrap()
    }

    fn fake_addr(n: u8) -> EndpointAddr {
        EndpointAddr::new(SecretKey::from_bytes(&[n; 32]).public())
    }

    async fn wait_until_idle(p: &PingProber) {
        for _ in 0..500 {
            if p.in_flight_count().await == 0 {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("probes did not finish");
    }

    #[tokio::test]
    async fn real_iroh_ping_pong_between_two_endpoints_returns_rtt() {
        let host = local_endpoint().await;
        let router = Router::builder(host.clone())
            .accept(ping::PING_ALPN, PingResponder)
            .spawn();
        let guest = local_endpoint().await;

        let rtt = ping::measure_ping(&guest, host.addr(), ping::PROBE_TIMEOUT).await;
        let ms = rtt.expect("ping/pong should succeed");
        assert!(ms >= 1 && ms < 3500, "unexpected rtt {ms}");
        // A second probe on a fresh connection works too.
        assert!(ping::measure_ping(&guest, host.addr(), ping::PROBE_TIMEOUT).await.is_ok());

        guest.close().await;
        router.shutdown().await.unwrap();
    }

    #[tokio::test]
    async fn unreachable_host_times_out_within_limit() {
        let guest = local_endpoint().await;
        // Nobody listens on this node id.
        let dead = fake_addr(7);
        let started = Instant::now();
        let r = ping::measure_ping(&guest, dead, Duration::from_millis(800)).await;
        assert!(r.is_err());
        assert!(started.elapsed() < Duration::from_secs(3), "timeout not honoured");
        guest.close().await;
    }

    #[tokio::test]
    async fn fresh_cache_skips_reprobe_and_expired_entry_reprobes() {
        let p = Arc::new(PingProber::new());
        let calls = Arc::new(AtomicUsize::new(0));
        let probe = {
            let calls = calls.clone();
            move |_a: EndpointAddr| {
                let calls = calls.clone();
                async move {
                    calls.fetch_add(1, Ordering::SeqCst);
                    Some(42u32)
                }
            }
        };
        let targets = vec![("host-a".to_string(), fake_addr(1))];

        p.schedule(targets.clone(), probe.clone()).await;
        wait_until_idle(&p).await;
        assert_eq!(calls.load(Ordering::SeqCst), 1);
        assert_eq!(p.cached("host-a", Instant::now()).await, Some(Some(42)));

        // Within 30 s: cache hit, no new probe.
        p.schedule(targets.clone(), probe.clone()).await;
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 1);
        assert_eq!(p.cached("host-a", Instant::now() + Duration::from_secs(29)).await, Some(Some(42)));

        // After 30 s the entry has expired and is probed again.
        let later = Instant::now() + Duration::from_secs(31);
        assert_eq!(p.cached("host-a", later).await, None);
        p.age_all_for_test(Duration::from_secs(31)).await;
        p.schedule(targets, probe).await;
        wait_until_idle(&p).await;
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn failed_probe_is_backed_off_and_reports_unknown() {
        let p = Arc::new(PingProber::new());
        let calls = Arc::new(AtomicUsize::new(0));
        let probe = {
            let calls = calls.clone();
            move |_a: EndpointAddr| {
                let calls = calls.clone();
                async move {
                    calls.fetch_add(1, Ordering::SeqCst);
                    None::<u32>
                }
            }
        };
        let targets = vec![("dead".to_string(), fake_addr(2))];
        p.schedule(targets.clone(), probe.clone()).await;
        wait_until_idle(&p).await;
        assert_eq!(p.cached("dead", Instant::now()).await, Some(None));
        for _ in 0..5 {
            p.schedule(targets.clone(), probe.clone()).await;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 1, "dead host must not be hammered");
    }

    #[tokio::test]
    async fn at_most_four_probes_run_at_once_and_scheduling_never_blocks() {
        let p = Arc::new(PingProber::new());
        let gate = Arc::new(tokio::sync::Semaphore::new(0));
        let probe = {
            let gate = gate.clone();
            move |_a: EndpointAddr| {
                let gate = gate.clone();
                async move {
                    let _ = gate.acquire().await.map(|p| p.forget());
                    Some(10u32)
                }
            }
        };
        let targets: Vec<_> = (0..10).map(|i| (format!("h{i}"), fake_addr(10 + i))).collect();
        let started = Instant::now();
        p.schedule(targets.clone(), probe.clone()).await;
        // Repeated refreshes while probes are queued do not start duplicates.
        p.schedule(targets.clone(), probe.clone()).await;
        assert!(started.elapsed() < Duration::from_millis(500), "schedule blocked");
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert_eq!(p.probes_started(), 4, "only 4 probes should be running");
        assert_eq!(p.in_flight_count().await, 10);

        gate.add_permits(10);
        wait_until_idle(&p).await;
        assert_eq!(p.probes_started(), 10);
        assert!(p.peak_in_flight() <= 4, "peak {}", p.peak_in_flight());
        for i in 0..10 {
            assert_eq!(p.cached(&format!("h{i}"), Instant::now()).await, Some(Some(10)));
        }
    }

    #[tokio::test]
    async fn lobby_list_shows_measured_ping_for_remote_lobby_and_returns_fast() {
        let host_saves = temp_dir("ping-host");
        let guest_saves = temp_dir("ping-guest");
        make_save(&host_saves, "save_Ping_1", "p");
        let host = start_app(&host_saves, free_port().await, 0).await;
        let guest = start_app(&guest_saves, free_port().await, 0).await;
        let started = host
            .host_start(HostStartRequest {
                room_name: Some("Ping room".into()),
                save_name: Some("save_Ping_1".into()),
                is_public: Some(true),
                ..Default::default()
            })
            .await
            .unwrap();
        guest.introduce_lobby_peer(host.endpoint.addr()).await.unwrap();

        let mut found = false;
        for _ in 0..100 {
            if guest.lobbies().await.iter().any(|l| l.room_id == started.room_id) {
                found = true;
                break;
            }
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
        assert!(found, "lobby should appear");

        // Two helpers on one PC are reported as 1 ms without probing (existing behaviour).
        let l = guest.lobbies().await.into_iter().find(|l| l.room_id == started.room_id).unwrap();
        assert_eq!(l.ping_ms, Some(1));

        // Treat the host as remote: the list triggers a background probe and a later
        // refresh shows the measured round trip.
        guest.set_treat_local_as_remote_for_test(true);
        let t0 = Instant::now();
        let l = guest.lobbies().await.into_iter().find(|l| l.room_id == started.room_id).unwrap();
        assert!(t0.elapsed() < Duration::from_millis(500), "GET /lobbies must not wait for probes");
        assert_eq!(l.ping_ms, None, "not measured yet");

        let mut ping = None;
        for _ in 0..100 {
            let l = guest.lobbies().await.into_iter().find(|l| l.room_id == started.room_id).unwrap();
            if l.ping_ms.is_some() {
                ping = l.ping_ms;
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        let ms = ping.expect("measured ping should appear");
        assert!(ms >= 1 && ms < 3500, "unexpected ping {ms}");
        let json = serde_json::to_value(&guest.lobbies().await).unwrap();
        assert_eq!(json[0]["pingMs"].as_u64(), Some(ms as u64));
        assert_eq!(guest.ping_prober.probes_started(), 1);

        // Probing did not disturb the host: joining still works.
        let joined = guest
            .join(JoinRequest { room_code: started.room_code.clone(), ..Default::default() })
            .await;
        assert!(joined.is_ok(), "{joined:?}");
        guest.leave().await;
        guest.shutdown().await;
        host.shutdown().await;
    }
}

#[test]
fn lobby_ad_rules_default_true_for_older_messages_and_round_trip() {
    let key = SecretKey::generate();
    let ad = sample_ad(key.public(), "r-rules", 100);
    let mut val = serde_json::to_value(&ad).unwrap();
    val.as_object_mut().unwrap().remove("sharedRadar");
    val.as_object_mut().unwrap().remove("sharedSurveys");
    val.as_object_mut().unwrap().remove("lootSplit");
    let decoded: LobbyAd = serde_json::from_value(val).unwrap();
    assert!(decoded.shared_radar);
    assert!(decoded.shared_surveys);
    assert!(decoded.loot_split);

    let mut custom = sample_ad(key.public(), "r-custom", 200);
    custom.shared_radar = false;
    custom.shared_surveys = false;
    custom.loot_split = false;
    let mut tbl = LobbyTable::new();
    tbl.upsert(custom, 200);
    let views = tbl.list();
    assert_eq!(views.len(), 1);
    assert!(!views[0].shared_radar);
    assert!(!views[0].shared_surveys);
    assert!(!views[0].loot_split);
}


// ---------------------------------------------------------------------------
// Localhost bridge hardening (Origin / Host header checks)
// ---------------------------------------------------------------------------

async fn http_raw(port: u16, headers: &str) -> (u16, String) {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let req = format!("GET /health HTTP/1.1\r\n{headers}Content-Length: 0\r\n\r\n");
    s.write_all(req.as_bytes()).await.unwrap();
    let mut resp = Vec::new();
    s.read_to_end(&mut resp).await.unwrap();
    let text = String::from_utf8(resp).unwrap();
    let (head, body) = text.split_once("\r\n\r\n").unwrap();
    let code: u16 = head.split_whitespace().nth(1).unwrap().parse().unwrap();
    (code, body.to_string())
}

#[test]
fn bridge_header_rules() {
    use bridge::is_forbidden_local_request as f;
    assert!(!f(false, Some("127.0.0.1:19421")));
    assert!(!f(false, Some("127.0.0.1")));
    assert!(!f(false, Some("localhost:19421")));
    assert!(!f(false, Some("LocalHost")));
    assert!(!f(false, None));
    assert!(f(true, Some("127.0.0.1:19421")));
    assert!(f(true, None));
    assert!(f(false, Some("evil.com")));
    assert!(f(false, Some("evil.com:19421")));
    assert!(f(false, Some("127.0.0.1.evil.com")));
    assert!(f(false, Some("192.168.1.10:19421")));
}

#[tokio::test(flavor = "multi_thread")]
async fn bridge_rejects_browser_and_foreign_host_requests() {
    let saves = temp_dir("bridge-hardening");
    let app = start_app(&saves, 19420, 19420).await;
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (_tx, rx) = tokio::sync::watch::channel(false);
    tokio::spawn(bridge::serve(listener, app.clone(), rx));

    // Normal local Java requests succeed.
    let (code, body) = http_raw(port, &format!("Host: 127.0.0.1:{port}\r\n")).await;
    assert_eq!(code, 200, "{body}");
    let (code, _) = http_raw(port, &format!("Host: localhost:{port}\r\n")).await;
    assert_eq!(code, 200);
    let (code, _) = http_raw(port, "Host: 127.0.0.1\r\n").await;
    assert_eq!(code, 200);

    // Browser cross-origin request (Origin header) is rejected.
    let (code, body) = http_raw(port, &format!("Host: 127.0.0.1:{port}\r\nOrigin: http://evil.com\r\n")).await;
    assert_eq!(code, 403, "{body}");
    let (code, _) = http_raw(port, &format!("Host: localhost:{port}\r\nOrigin: null\r\n")).await;
    assert_eq!(code, 403);

    // DNS rebinding / non-loopback Host header is rejected.
    let (code, body) = http_raw(port, "Host: evil.com\r\n").await;
    assert_eq!(code, 403, "{body}");
    let (code, _) = http_raw(port, &format!("Host: evil.com:{port}\r\n")).await;
    assert_eq!(code, 403);
}

/// Raw HTTP helper allowing custom Origin and Host headers for negative CSRF/DNS-rebinding tests.
async fn http_raw_json(port: u16, method: &str, path: &str, host: &str, origin: Option<&str>, body: Option<Value>) -> (u16, Value) {
    let mut s = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let bytes = body.map(|v| serde_json::to_vec(&v).unwrap()).unwrap_or_default();
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n",
        bytes.len()
    );
    if let Some(o) = origin {
        req.push_str(&format!("Origin: {o}\r\n"));
    }
    req.push_str("\r\n");
    s.write_all(req.as_bytes()).await.unwrap();
    s.write_all(&bytes).await.unwrap();
    let mut resp = Vec::new();
    s.read_to_end(&mut resp).await.unwrap();
    let text = String::from_utf8(resp).unwrap();
    let (head, body_str) = text.split_once("\r\n\r\n").unwrap();
    let code: u16 = head.lines().next().unwrap().split_whitespace().nth(1).unwrap().parse().unwrap();
    (code, serde_json::from_str(body_str).unwrap())
}

#[tokio::test(flavor = "multi_thread")]
async fn host_unblock_and_debug_bundle_security() {
    let saves = temp_dir("sec_unblock_bundle");
    make_save(&saves, "save_Sec_1", "s");
    let app = start_app(&saves, 19430, 19430).await;
    let listener = bridge::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (tx, rx) = tokio::sync::watch::channel(false);
    tokio::spawn(bridge::serve(listener, app.clone(), rx));

    let valid_peer = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    // 1. Browser Origin header & non-loopback Host header refused on both endpoints (403).
    let (code, _) = http_raw_json(port, "POST", "/host/unblock", "127.0.0.1", Some("https://evil.example"), Some(json!({"nodeId": valid_peer}))).await;
    assert_eq!(code, 403, "Origin header must be rejected on /host/unblock");
    let (code, _) = http_raw_json(port, "POST", "/host/unblock", "evil.example", None, Some(json!({"nodeId": valid_peer}))).await;
    assert_eq!(code, 403, "Non-loopback Host header must be rejected on /host/unblock");
    let (code, _) = http_raw_json(port, "POST", "/debug/bundle", "127.0.0.1", Some("https://evil.example"), Some(json!({}))).await;
    assert_eq!(code, 403, "Origin header must be rejected on /debug/bundle");
    let (code, _) = http_raw_json(port, "POST", "/debug/bundle", "evil.example", None, Some(json!({}))).await;
    assert_eq!(code, 403, "Non-loopback Host header must be rejected on /debug/bundle");

    // 2. Non-Host (idle) cannot call /host/unblock (409).
    let (code, v) = http(port, "POST", "/host/unblock", Some(json!({"nodeId": valid_peer}))).await;
    assert_eq!(code, 409, "Non-host role must not be allowed to unblock: {v}");

    // 3. /debug/bundle rejects path traversal outputName and >64 KiB sessionSummary (400).
    let (code, _) = http(port, "POST", "/debug/bundle", Some(json!({"outputName": "../escape.zip"}))).await;
    assert_eq!(code, 400, "Traversal outputName must be rejected");
    let (code, _) = http(port, "POST", "/debug/bundle", Some(json!({"outputName": "/tmp/escape.zip"}))).await;
    assert_eq!(code, 400, "Absolute outputName must be rejected");
    let big_summary = "x".repeat(64 * 1024 + 1);
    let (code, _) = http(port, "POST", "/debug/bundle", Some(json!({"sessionSummary": big_summary}))).await;
    assert_eq!(code, 400, "Oversized sessionSummary (>64 KiB) must be rejected");

    // 4. Start hosting, then test malformed/oversized nodeId rejection and legitimate unblock.
    let (code, v) = http(
        port,
        "POST",
        "/host/start",
        Some(json!({"roomName": "SecRoom", "hostName": "H", "saveName": "save_Sec_1", "isPublic": false, "password": "", "modListHash": "m", "starsectorVersion": "0.98.5a-RC10"})),
    )
    .await;
    assert_eq!(code, 200, "{v}");

    for bad in [
        "",
        "   ",
        "../etc/passwd",
        "peer;rm -rf /",
        "peer\nheader",
        &"a".repeat(129),
    ] {
        let (c, resp) = http(port, "POST", "/host/unblock", Some(json!({"nodeId": bad}))).await;
        assert_eq!(c, 400, "Malformed/oversized nodeId {bad:?} must be rejected: {resp}");
    }

    // Positive: block then unblock a valid nodeId while hosting.
    assert!(app.block_node(valid_peer));
    let (code, v) = http(port, "POST", "/host/unblock", Some(json!({"nodeId": valid_peer}))).await;
    assert_eq!(code, 200, "Legitimate host unblock must succeed: {v}");
    assert_eq!(v["unblocked"], true);
    let (code, v) = http(port, "POST", "/host/unblock", Some(json!({"nodeId": valid_peer}))).await;
    assert_eq!(code, 200);
    assert_eq!(v["unblocked"], false);

    let _ = http(port, "POST", "/host/stop", Some(json!({}))).await;
    let _ = tx.send(true);
    app.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn host_cosmetic_mods_allow_exempt_extra_and_still_reject_non_exempt() {
    let host_saves = temp_dir("cosmetic-host");
    let guest_saves = temp_dir("cosmetic-guest");
    make_save(&host_saves, "save_Host_cosmetic", "cosmetic");

    let game_port = free_port().await;
    let guest_local_port = free_port().await;
    let host = start_app_dht(&host_saves, game_port, game_port, true).await;
    let guest = start_app_dht(&guest_saves, free_port().await, guest_local_port, true).await;

    let started = host
        .host_start(HostStartRequest {
            room_name: Some("CosmeticE2E".into()),
            save_name: Some("save_Host_cosmetic".into()),
            is_public: Some(false),
            password: Some("".into()),
            mod_list_hash: Some("hash-host-only-mp".into()),
            enabled_mods: Some(vec!["multiplayer@1.1.0".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("1.1.0".into()),
            cosmetic_mods: Some(vec!["larger_zoom_out".into()]),
            ..Default::default()
        })
        .await
        .unwrap();

    // Non-exempt mod is still refused, and MismatchInfo carries hostCosmeticMods.
    let err = guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: Some("".into()),
            mod_list_hash: Some("hash-guest-nex".into()),
            enabled_mods: Some(vec!["multiplayer@1.1.0".into(), "larger_zoom_out@1.0.0".into(), "nexerelin@0.11".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("1.1.0".into()),
            ..Default::default()
        })
        .await
        .unwrap_err();
    assert_eq!(err, "Your mods do not match the host's mods");
    let st = guest.status().await;
    assert_eq!(st.state, State::ModMismatch);
    assert_eq!(st.mismatch.host_cosmetic_mods, vec!["larger_zoom_out".to_string()]);

    // Exempted cosmetic mod (even with a different raw mod_list_hash) is accepted.
    let joined = guest
        .join(JoinRequest {
            room_code: started.room_code.clone(),
            password: Some("".into()),
            mod_list_hash: Some("hash-guest-zoom".into()),
            enabled_mods: Some(vec!["multiplayer@1.1.0".into(), "larger_zoom_out@1.0.0".into()]),
            game_version: Some("0.98.5a-RC10".into()),
            mod_version: Some("1.1.0".into()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(joined.save_name, "save_Host_cosmetic");

    guest.leave().await;
    host.host_stop().await;
}
