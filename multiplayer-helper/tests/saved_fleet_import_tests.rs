use multiplayer_helper::{extras, saves};
use std::fs;
use std::path::{Path, PathBuf};

const STOCK: &str = r#"<CampaignEngine><playerFleet ref="10"></playerFleet>
<Flt z="10"><fD><m>
<FMmbr z="11" sid="wayfarer_Starting" sN="ISS Warlock" t="SHIP"></FMmbr>
<FMmbr z="12" sid="kite_Starting" sN="ISS Cromo" t="SHIP"></FMmbr>
<FMmbr z="13" sid="wasp_wing" sN="Wasps" t="FIGHTER"></FMmbr>
<FMmbr z="14" sid="14" sN="Custom Wolf" t="SHIP"><savedVariant z="15" hId="wolf" hVId="wolf_Assault" s="REFIT" v="3"></savedVariant></FMmbr>
<FMmbr ref="11"></FMmbr>
</m><cargo z="20"><c z="21"><value>500</value></c></cargo></fD></Flt></CampaignEngine>"#;

const LOCAL: &str = r#"<CampaignEngine><playerFleet ref="10"></playerFleet>
<Flt z="10"><fD><m>
<FMmbr z="11" sid="wolf_Assault" sN="My Local Wolf" t="SHIP"></FMmbr>
</m><cargo z="20"></cargo></fD></Flt></CampaignEngine>"#;

struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        let p = std::env::temp_dir().join(format!("mp-saved-fleet-import-{:016x}", rand::random::<u64>()));
        fs::create_dir_all(&p).unwrap();
        Temp(p)
    }
}
impl Drop for Temp {
    fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
}

fn write_save(root: &Path, name: &str, xml: &str, captain: &str) {
    let d = root.join(name);
    fs::create_dir_all(&d).unwrap();
    fs::write(d.join("campaign.xml"), xml).unwrap();
    fs::write(d.join("descriptor.xml"), format!("<SaveGameData><characterName>{captain}</characterName></SaveGameData>")).unwrap();
}

fn leave(dir: &Path, name: &str, out: &saves::ExtractOutcome) {
    let target = dir.join(name);
    let mtime = fs::metadata(target.join("campaign.xml")).unwrap().modified().unwrap();
    assert!(saves::delete_temp_save_if_unmodified(&target, mtime));
    if let Some(b) = &out.backup {
        assert!(saves::restore_backup_save(dir, name, b).unwrap());
    }
}

#[test]
fn imports_vanilla_stock_ships_saved_only_by_variant_id() {
    let t = Temp::new();
    write_save(&t.0, "save_stock", STOCK, "Local");
    let out = extras::read_fleet_from_save(&t.0, "save_stock").unwrap();
    assert!(out.contains("ship|"), "{out}");
    let ships: Vec<Vec<&str>> = out.lines().filter(|l| l.starts_with("ship|")).map(|l| l.split('|').collect()).collect();
    assert_eq!(ships.len(), 3, "{out}");
    assert_eq!(&ships[0][2..5], &["wayfarer_Starting", "1", "ISS Warlock"]);
    assert_eq!(&ships[1][2..5], &["kite_Starting", "1", "ISS Cromo"]);
    assert_eq!(&ships[2][1..5], &["wolf", "wolf_Assault", "0", "Custom Wolf"]);
    assert!(out.starts_with("credits=500
"), "{out}");
}

#[test]
fn excludes_transferred_host_saves_and_keeps_local_saves_across_reconnect() {
    let t = Temp::new();
    let host = t.0.join("host");
    let guest = t.0.join("guest");
    write_save(&host, "save_Host_1", STOCK, "Host");
    write_save(&guest, "save_Local_2", LOCAL, "Guest");
    let zip = saves::zip_save(&host, "save_Host_1").unwrap();

    for _ in 0..2 {
        let out = saves::extract_save_zip(&zip, &guest, "save_Host_1").unwrap();
        let names: Vec<String> = saves::list_saves(&guest).into_iter().map(|s| s.name).collect();
        assert_eq!(names, vec!["save_Local_2".to_string()]);
        let err = extras::read_fleet_from_save(&guest, "save_Host_1").unwrap_err();
        assert!(format!("{err:#}").contains("temporary"), "{err:#}");
        assert!(guest.join("save_Host_1/campaign.xml").is_file(), "joined save must remain loadable");
        assert!(extras::read_fleet_from_save(&guest, "save_Local_2").unwrap().contains("My Local Wolf"));
        leave(&guest, "save_Host_1", &out);
    }
}

#[test]
fn same_named_local_save_remains_importable_while_host_copy_is_present() {
    let t = Temp::new();
    let host = t.0.join("host");
    let guest = t.0.join("guest");
    write_save(&host, "save_Shared_1", STOCK, "Host");
    write_save(&guest, "save_Shared_1", LOCAL, "Guest");
    let zip = saves::zip_save(&host, "save_Shared_1").unwrap();

    let first = saves::extract_save_zip(&zip, &guest, "save_Shared_1").unwrap();
    let list = saves::list_saves(&guest);
    assert_eq!(list.len(), 1);
    assert_eq!(list[0].character_name, "Guest");
    let fleet = extras::read_fleet_from_save(&guest, "save_Shared_1").unwrap();
    assert!(fleet.contains("My Local Wolf") && !fleet.contains("ISS Warlock"), "{fleet}");

    // A replacement transfer before leaving must still point at the guest's original save.
    let second = saves::extract_save_zip(&zip, &guest, "save_Shared_1").unwrap();
    let fleet = extras::read_fleet_from_save(&guest, "save_Shared_1").unwrap();
    assert!(fleet.contains("My Local Wolf") && !fleet.contains("ISS Warlock"), "{fleet}");
    let _ = first;
    leave(&guest, "save_Shared_1", &second);
    let fleet = extras::read_fleet_from_save(&guest, "save_Shared_1").unwrap();
    assert!(fleet.contains("My Local Wolf"), "{fleet}");
}

#[test]
fn malformed_and_empty_saves_return_concrete_errors() {
    let t = Temp::new();
    let missing = format!("{:#}", extras::read_fleet_from_save(&t.0, "save_missing").unwrap_err());
    assert!(missing.contains("save_missing") && missing.contains("campaign.xml"), "{missing}");

    for (xml, expected) in [
        ("", "empty"),
        (r#"<CampaignEngine></CampaignEngine>"#, "no player fleet"),
        (r#"<CampaignEngine><playerFleet ref="10"></playerFleet></CampaignEngine>"#, "player fleet not found"),
        (r#"<CampaignEngine><playerFleet ref="10"></playerFleet><Flt z="10"><fD></fD></Flt></CampaignEngine>"#, "no importable ships"),
        (r#"<CampaignEngine><playerFleet ref="10"></playerFleet><Flt z="10"><FMmbr z="11" sN="Broken" t="SHIP"></FMmbr></Flt></CampaignEngine>"#, "no importable ships"),
    ] {
        write_save(&t.0, "save_bad", xml, "Bad");
        let err = format!("{:#}", extras::read_fleet_from_save(&t.0, "save_bad").expect_err(xml));
        assert!(err.contains(expected), "expected {expected:?}, got {err:?}");
        assert!(err.contains("save_bad"), "{err}");
    }
}
