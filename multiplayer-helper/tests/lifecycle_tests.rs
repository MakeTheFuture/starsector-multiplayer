//! Lifecycle, heartbeat watchdog, restart reset, cancel, and timeout tests.

use std::path::{Path, PathBuf};
use std::time::Duration;

use multiplayer_helper::app::{
    App, Config, HostStartRequest, JoinRequest, SAVE_TRANSFER_TIMEOUT, SharedApp, State,
};
use multiplayer_helper::bridge;
use multiplayer_helper::tunnel::{RIDER_APPROVAL_TIMEOUT, SAVE_REPLY_TIMEOUT};

static COUNTER: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

fn temp_dir(tag: &str) -> PathBuf {
    let n = COUNTER.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    let p = std::env::temp_dir().join(format!(
        "multiplayer-helper-lifecycle-{tag}-{}-{n}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&p);
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn make_save(saves: &Path, name: &str) {
    let d = saves.join(name);
    std::fs::create_dir_all(&d).unwrap();
    std::fs::write(
        d.join("campaign.xml"),
        "<CampaignEngine cl=\"st\" z=\"1\"><seedString>lifecycle</seedString></CampaignEngine>",
    )
    .unwrap();
    std::fs::write(
        d.join("descriptor.xml"),
        "<SaveGameData><characterName>Tester</characterName></SaveGameData>",
    )
    .unwrap();
}

async fn start_test_app(
    saves: &Path,
    claim_ttl: Duration,
    watchdog_interval: Duration,
) -> SharedApp {
    App::start(Config {
        saves_dir: saves.to_path_buf(),
        bridge_port: 0,
        game_port: 19420,
        local_game_port: 0,
        display_name: "Tester".into(),
        online: false,
        use_dht: false,
        dht_bootstrap: None,
        udp_port: None,
        update_continue: false,
        prefs_path: None,
        identity_file: None,
        claim_ttl,
        watchdog_interval,
    })
    .await
    .unwrap()
}

async fn wait_for_state(app: &SharedApp, want: State, max: Duration) -> bool {
    let deadline = tokio::time::Instant::now() + max;
    while tokio::time::Instant::now() < deadline {
        if app.status().await.state == want {
            return true;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    app.status().await.state == want
}

#[tokio::test(flavor = "multi_thread")]
async fn never_claimed_helper_does_not_shutdown() {
    let saves = temp_dir("never-claimed");
    let app = start_test_app(&saves, Duration::from_millis(80), Duration::from_millis(20)).await;

    tokio::time::sleep(Duration::from_millis(260)).await;
    assert!(
        !app.shutdown_requested(),
        "a helper that has never been claimed by Starsector must keep waiting indefinitely"
    );
    app.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn expired_host_stops_advertising_and_signals_shutdown() {
    let saves = temp_dir("expired-host");
    make_save(&saves, "save_Host_1");
    let app = start_test_app(&saves, Duration::from_millis(120), Duration::from_millis(25)).await;

    assert!(app.try_claim("win-host").await);
    let started = app
        .host_start(HostStartRequest {
            room_name: Some("Watchdog Test".into()),
            host_name: Some("Host".into()),
            save_name: Some("save_Host_1".into()),
            is_public: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(!started.room_code.is_empty());
    assert_eq!(app.status().await.state, State::Hosting);

    let mut rx = app.subscribe_shutdown();
    tokio::time::timeout(Duration::from_secs(2), async {
        while !*rx.borrow() {
            if rx.changed().await.is_err() {
                break;
            }
        }
    })
    .await
    .expect("watchdog must signal clean shutdown after claim heartbeat expires");

    assert!(app.shutdown_requested());
    let st = app.status().await;
    assert_eq!(st.state, State::Idle, "hosting must be torn down on expiry");
    assert!(st.room_code.is_none(), "room code must be cleared on expiry");
    app.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn same_window_heartbeat_preserves_pending_join() {
    let host_saves = temp_dir("hb-host");
    let guest_saves = temp_dir("hb-guest");
    make_save(&host_saves, "save_Host_1");

    let host = start_test_app(&host_saves, Duration::from_secs(30), Duration::from_secs(5)).await;
    let guest = start_test_app(&guest_saves, Duration::from_millis(180), Duration::from_millis(30)).await;

    host.host_start(HostStartRequest {
        room_name: Some("Approval Hold".into()),
        host_name: Some("Host".into()),
        save_name: Some("save_Host_1".into()),
        is_public: Some(false),
        ..Default::default()
    })
    .await
    .unwrap();
    let addr_code = host.node_addr_code_for_test().await;

    assert!(guest.try_claim("win-guest").await);

    let guest_join = guest.clone();
    let join_task = tokio::spawn(async move {
        guest_join
            .join(JoinRequest {
                room_code: addr_code,
                rider_requested: true,
                player_name: Some("Rider".into()),
                ..Default::default()
            })
            .await
    });

    assert!(
        wait_for_state(&guest, State::AwaitingRiderApproval, Duration::from_secs(5)).await,
        "guest should reach AwaitingRiderApproval while waiting for host approval"
    );

    // Keep renewing the same window's heartbeat past the claim TTL.
    for _ in 0..6 {
        tokio::time::sleep(Duration::from_millis(55)).await;
        assert!(guest.try_claim("win-guest").await);
    }

    assert!(!guest.shutdown_requested(), "active heartbeat must not trigger shutdown");
    assert_eq!(
        guest.status().await.state,
        State::AwaitingRiderApproval,
        "same-window heartbeat must preserve the in-progress join"
    );
    assert!(!join_task.is_finished(), "pending join must still be waiting for approval");

    // Clean up via leave.
    assert!(guest.leave().await);
    let _ = tokio::time::timeout(Duration::from_secs(2), join_task).await;
    guest.shutdown().await;
    host.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn new_client_claim_resets_stale_join_state() {
    let host_saves = temp_dir("reclaim-host");
    let guest_saves = temp_dir("reclaim-guest");
    make_save(&host_saves, "save_Host_1");

    let host = start_test_app(&host_saves, Duration::from_secs(30), Duration::from_secs(5)).await;
    // Long watchdog interval so we specifically test /claim handover reset.
    let guest = start_test_app(&guest_saves, Duration::from_millis(80), Duration::from_secs(60)).await;

    host.host_start(HostStartRequest {
        room_name: Some("Restart Reset".into()),
        host_name: Some("Host".into()),
        save_name: Some("save_Host_1".into()),
        is_public: Some(false),
        ..Default::default()
    })
    .await
    .unwrap();
    let addr_code = host.node_addr_code_for_test().await;

    assert!(guest.try_claim("win-old").await);

    let guest_join = guest.clone();
    let join_task = tokio::spawn(async move {
        guest_join
            .join(JoinRequest {
                room_code: addr_code,
                rider_requested: true,
                player_name: Some("Rider".into()),
                ..Default::default()
            })
            .await
    });

    assert!(
        wait_for_state(&guest, State::AwaitingRiderApproval, Duration::from_secs(5)).await,
        "guest should enter AwaitingRiderApproval"
    );

    // Wait for win-old's lease to expire, then claim as a restarted Starsector window.
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(guest.try_claim("win-new").await, "new window should claim after expiry");

    let join_res = tokio::time::timeout(Duration::from_secs(3), join_task)
        .await
        .expect("cancelled join task must finish promptly")
        .unwrap();
    assert!(join_res.is_err(), "cancelled join must return Err");
    assert_eq!(
        guest.status().await.state,
        State::Idle,
        "new client claim must reset stale AwaitingRiderApproval back to Idle"
    );

    guest.shutdown().await;
    host.shutdown().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn leave_cancels_in_progress_join_and_returns_left_true() {
    let host_saves = temp_dir("leave-host");
    let guest_saves = temp_dir("leave-guest");
    make_save(&host_saves, "save_Host_1");

    let host = start_test_app(&host_saves, Duration::from_secs(30), Duration::from_secs(5)).await;
    let guest = start_test_app(&guest_saves, Duration::from_secs(30), Duration::from_secs(5)).await;

    host.host_start(HostStartRequest {
        room_name: Some("Cancel Test".into()),
        host_name: Some("Host".into()),
        save_name: Some("save_Host_1".into()),
        is_public: Some(false),
        ..Default::default()
    })
    .await
    .unwrap();
    let addr_code = host.node_addr_code_for_test().await;

    let guest_join = guest.clone();
    let join_task = tokio::spawn(async move {
        guest_join
            .join(JoinRequest {
                room_code: addr_code,
                rider_requested: true,
                player_name: Some("Rider".into()),
                ..Default::default()
            })
            .await
    });

    assert!(
        wait_for_state(&guest, State::AwaitingRiderApproval, Duration::from_secs(5)).await,
        "guest should reach AwaitingRiderApproval"
    );

    let (code, body) = bridge::route(
        &guest,
        &bridge::Request {
            method: "POST".into(),
            path: "/leave".into(),
            body: b"{}".to_vec(),
            forbidden: false,
        },
    )
    .await;
    assert_eq!(code, 200);
    assert_eq!(body["ok"], true);
    assert_eq!(body["left"], true, "/leave during an in-progress join must return left: true");

    let join_res = tokio::time::timeout(Duration::from_secs(3), join_task)
        .await
        .expect("cancelled join must terminate promptly")
        .unwrap();
    assert!(join_res.is_err());
    assert_eq!(guest.status().await.state, State::Idle);

    // Calling /leave again when already idle returns left: false.
    assert!(!guest.leave().await);

    guest.shutdown().await;
    host.shutdown().await;
}

#[test]
fn approval_and_reply_timeouts_are_60s_while_save_transfer_is_600s() {
    assert_eq!(RIDER_APPROVAL_TIMEOUT, Duration::from_secs(60));
    assert_eq!(SAVE_REPLY_TIMEOUT, Duration::from_secs(60));
    assert_eq!(SAVE_TRANSFER_TIMEOUT, Duration::from_secs(600));
}
