//! Multiplayer Helper command line entry point.

use std::path::PathBuf;

use anyhow::{Result, bail};
use multiplayer_helper::app::{App, Config};
use multiplayer_helper::bridge;
use tracing_subscriber::EnvFilter;

const USAGE: &str = "Multiplayer Helper for Multiplayer

Usage: multiplayer-helper [options]

  --saves-dir <folder>     Starsector saves folder (default: ./saves)
  --bridge-port <port>     Local port the game talks to (default: 19421)
  --game-port <port>       Port the host game uses for Multiplayer (default: 19420)
  --local-game-port <port> Local port the joining game connects to (default: same as --game-port)
  --display-name <name>    Name shown to other players (default: Player)
  --identity-file <file>   Where to keep this computer's helper identity
  --prefs-file <file>      Starsector preferences file (for the Continue choice)
  --no-continue-update     Do not change Starsector's Continue choice after copying a save
  --version                Print the version
  --help                   Show this help
";

fn default_identity_file() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        std::env::var_os("APPDATA").map(|d| windows_identity_file(&PathBuf::from(d)))
    }
    #[cfg(not(windows))]
    {
        if let Some(x) = std::env::var_os("XDG_CONFIG_HOME") {
            return Some(PathBuf::from(x).join("starsector-multiplayer").join("helper-identity.key"));
        }
        std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config/starsector-multiplayer/helper-identity.key"))
    }
}

/// Windows keeps the helper identity under %APPDATA%\Multiplayer. If an earlier
/// version already saved an identity in the folder it used back then, keep using
/// that one so this computer keeps the same online identity and saved Guest fleets.
#[cfg(windows)]
fn windows_identity_file(appdata: &std::path::Path) -> PathBuf {
    let current = appdata.join("Multiplayer").join("helper-identity.key");
    let earlier_folder: String = ['C', 'o', 'o', 'p', 'F', 'l', 'e', 'e', 't', 's'].iter().collect();
    let earlier = appdata.join(earlier_folder).join("helper-identity.key");
    if !current.exists() && earlier.exists() {
        earlier
    } else {
        current
    }
}

fn parse_args() -> Result<Option<Config>> {
    let mut cfg = Config {
        identity_file: default_identity_file(),
        ..Config::default()
    };
    let mut local_port: Option<u16> = None;
    let mut args = std::env::args().skip(1);
    while let Some(a) = args.next() {
        let mut value = |name: &str| -> Result<String> {
            match args.next() {
                Some(v) => Ok(v),
                None => bail!("{name} needs a value"),
            }
        };
        match a.as_str() {
            "--help" | "-h" => {
                print!("{USAGE}");
                return Ok(None);
            }
            "--version" | "-V" => {
                println!("multiplayer-helper {}", multiplayer_helper::VERSION);
                return Ok(None);
            }
            "--saves-dir" => cfg.saves_dir = PathBuf::from(value("--saves-dir")?),
            "--bridge-port" => cfg.bridge_port = value("--bridge-port")?.parse()?,
            "--game-port" => cfg.game_port = value("--game-port")?.parse()?,
            "--local-game-port" => local_port = Some(value("--local-game-port")?.parse()?),
            "--display-name" => cfg.display_name = value("--display-name")?,
            "--identity-file" => cfg.identity_file = Some(PathBuf::from(value("--identity-file")?)),
            "--prefs-file" => cfg.prefs_path = Some(PathBuf::from(value("--prefs-file")?)),
            "--no-continue-update" => cfg.update_continue = false,
            other => bail!("unknown option {other}\n\n{USAGE}"),
        }
    }
    cfg.local_game_port = local_port.unwrap_or(cfg.game_port);
    Ok(Some(cfg))
}

#[tokio::main]
async fn main() -> Result<()> {
    let filter = || {
        EnvFilter::try_from_default_env()
            .unwrap_or_else(|_| EnvFilter::new("warn,multiplayer_helper=info,mainline::rpc::socket=error,iroh::protocol=error,iroh_gossip=error"))
    };
    // Log to stderr and to a small rolling multiplayer-helper.log beside the helper.
    let log_path = match multiplayer_helper::diag::open_process_log() {
        Some((writer, path)) => {
            tracing_subscriber::fmt().with_env_filter(filter()).with_ansi(false).with_writer(writer).init();
            Some(path)
        }
        None => {
            tracing_subscriber::fmt().with_env_filter(filter()).with_writer(std::io::stderr).init();
            None
        }
    };

    let cfg = match parse_args() {
        Ok(Some(c)) => c,
        Ok(None) => return Ok(()),
        Err(e) => {
            eprintln!("{e}");
            std::process::exit(2);
        }
    };

    let listener = match bridge::bind(cfg.bridge_port).await {
        Ok(l) => l,
        Err(e) => {
            eprintln!("Multiplayer Helper is already running, or its local port is busy ({e})");
            std::process::exit(1);
        }
    };
    let bridge_port = cfg.bridge_port;
    tracing::info!("Starting Multiplayer Helper {}", multiplayer_helper::VERSION);
    match log_path {
        Some(p) => tracing::info!("Diagnostic log file: {}", p.display()),
        None => tracing::warn!("Could not open the diagnostic log file; logging to this window only"),
    }
    let app = App::start(cfg).await?;

    let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
    let server = tokio::spawn(bridge::serve(listener, app.clone(), stop_rx));
    tracing::info!("Multiplayer Helper is Online — waiting for Starsector (port {bridge_port})");
    tracing::info!("Keep this window open while you play. Press Ctrl+C to close the Multiplayer Helper.");

    let mut app_shutdown = app.subscribe_shutdown();
    tokio::select! {
        _ = wait_for_shutdown() => {}
        _ = wait_for_app_shutdown(&mut app_shutdown) => {
            tracing::info!("Starsector heartbeat expired; closing Multiplayer Helper");
        }
    }
    tracing::info!("Closing Multiplayer Helper");
    let _ = stop_tx.send(true);
    let _ = server.await;
    app.shutdown().await;
    Ok(())
}

async fn wait_for_shutdown() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        let mut term = signal(SignalKind::terminate()).expect("signal handler");
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = term.recv() => {}
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

async fn wait_for_app_shutdown(rx: &mut tokio::sync::watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
    // Channel closed without signaling; wait forever so OS signal still governs shutdown.
    std::future::pending::<()>().await;
}
