use multiplayer_helper::lobby::{LobbyAd, LobbyTable};
use multiplayer_helper::tunnel::HostStats;
use serde_json::{json, Value};

fn ad(portrait: Option<Value>) -> Value {
    let key = iroh::SecretKey::generate();
    let mut v = json!({
        "roomId":"ABCDE","roomName":"Friday Sector","hostName":"Sam",
        "starsectorVersion":"0.98.5a-RC10","modListHash":"",
        "hasPassword":false,"playerCount":1,"maxPlayers":4,
        "nodeAddr": iroh::EndpointAddr::new(key.public()),
        "timestamp":1
    });
    if let Some(p) = portrait { v["hostPortrait"] = p; }
    v
}

fn bad() -> Vec<Value> {
    vec![
        json!("graphics/portraits/../../secret.png"),
        json!("../graphics/portraits/portrait13.png"),
        json!(format!("graphics/portraits/{}.png", "a".repeat(5000))),
        json!("graphics/ships/wolf.png"),
        json!("/etc/passwd"),
        json!("C:\\Windows\\portrait.png"),
        json!("graphics\\portraits\\portrait13.png"),
        json!("graphics/portraits/%2e%2e/secret.png"),
        json!("https://example.com/portrait.png"),
        json!("graphics/portraits/portrait13.png\u{0000}"),
        json!("graphics/portraits/unknown.png"),
        json!(42),
        json!(["graphics/portraits/portrait13.png"]),
        Value::Null,
    ]
}

fn listed(v: Value) -> Value {
    let a: LobbyAd = serde_json::from_value(v).expect("advertisement remains readable");
    let mut t = LobbyTable::new();
    t.upsert(a, 1);
    serde_json::to_value(&t.list()[0]).unwrap()
}

#[test]
fn host_portrait_is_validated_before_listing() {
    let good = "graphics/portraits/portrait13.png";
    assert_eq!(listed(ad(Some(json!(good))))["hostPortrait"], json!(good));
    assert_eq!(listed(ad(None))["hostPortrait"], json!(""));
    for p in bad() {
        let out = listed(ad(Some(p.clone())));
        assert_eq!(out["hostPortrait"], json!(""), "malicious portrait was listed: {}", p);
    }
}

#[test]
fn blocked_player_metadata_is_validated_and_kept_for_the_session() {
    let s = HostStats::default();
    let good = "graphics/portraits/portrait13.png";
    assert!(s.block_node("node-good"));
    let ok = multiplayer_helper::metadata::BlockedMetadata::from_json(&json!({
        "name":"Ren","portrait":good,"blockedAt":1760000000000u64,"reason":"Griefing"
    }));
    assert!(s.set_blocked_metadata("node-good", ok));
    let saved = s.blocked_metadata("node-good").unwrap();
    assert_eq!(saved.name, "Ren");
    assert_eq!(saved.portrait, good);
    assert_eq!(saved.blocked_at, 1760000000000);
    assert_eq!(saved.reason, "Griefing");

    for p in bad() {
        let m = multiplayer_helper::metadata::BlockedMetadata::from_json(&json!({
            "name":"Ren","portrait":p,"blockedAt":1,"reason":""
        }));
        assert_eq!(m.portrait, "", "malicious blocked portrait was stored: {}", p);
    }
    let node = "a".repeat(64);
    let m = multiplayer_helper::metadata::BlockedMetadata::from_json(&json!({
        "name":node,"portrait":good,"blockedAt":-5,"reason":"x".repeat(5000)
    }));
    assert_eq!(m.name, "Blocked player");
    assert_eq!(m.blocked_at, 0);
    assert!(m.reason.chars().count() <= 60);

    assert!(!s.set_blocked_metadata("not-blocked", saved.clone()));
    assert!(s.unblock_node("node-good"));
    assert!(s.blocked_metadata("node-good").is_none());
    s.block_node("node-good");
    s.set_blocked_metadata("node-good", saved);
    s.clear_blocked();
    assert!(s.blocked_metadata("node-good").is_none());
}

#[test]
fn cosmetic_mods_metadata_is_validated_and_bounded() {
    let mut v = ad(None);
    v["modProfile"] = json!({
        "enabledMods": ["multiplayer@1.1.0"],
        "gameVersion": "0.98.5a-RC10",
        "modVersion": "1.1.0",
        "cosmeticMods": ["Larger_Zoom_Out"]
    });
    let out = listed(v);
    assert_eq!(out["modProfile"]["cosmeticMods"], json!(["larger_zoom_out"]));

    // Rejects multiplayer exemption and over-bound lists in untrusted ads.
    let mut bad_mp = ad(None);
    bad_mp["modProfile"] = json!({
        "enabledMods": ["multiplayer@1.1.0"],
        "cosmeticMods": ["multiplayer"]
    });
    assert!(listed(bad_mp).get("modProfile").is_none());

    let mut bad_many = ad(None);
    let too_many: Vec<String> = (0..65).map(|i| format!("mod_{i}")).collect();
    bad_many["modProfile"] = json!({
        "enabledMods": ["multiplayer@1.1.0"],
        "cosmeticMods": too_many
    });
    assert!(listed(bad_many).get("modProfile").is_none());
}
