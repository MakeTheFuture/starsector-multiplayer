# Multiplayer

![Multiplayer banner](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/multiplayer-banner.jpg)

<p align="center"><b>Multiplayer 1.1 is here. The Sector is open for company.</b></p>

<p align="center"><b>The Sector is big. Bring backup. Or bring a rival.</b></p>

Starsector was built as a lonely job: one captain, one fleet, one very quiet bridge. Not anymore.

**Multiplayer** drops your friends into the same Sector, live. Fly wing to wing through the Core Worlds, jump into hyperspace together, trade cargo and ships face to face, and fight side by side in real battles. Or turn on PvP and settle who really owns the Persean Sector.

No port forwarding. No rented server. No save-file juggling. Start the Multiplayer Helper, host a game, and share a room code.

![The Multiplayer button sits right on the main menu.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/01_main_menu.png)
*The Multiplayer button sits right on the main menu.*

**Version 1.1.0** for Starsector **0.98.5a-RC10** · GNU AGPLv3 + Starsector Linking Exception · Full source bundled · Windows and Linux `x86_64`

## Find a crew

Browse public games, join a friend's game with a room code, or connect directly on your local network. See each lobby's ping before you join, pick a fresh starter fleet tailored to your installed ships, scroll through your existing saves to import a fleet, ride aboard the Host's fleet as a co-pilot, or join in **Spectator Mode** to watch live. Up to 4 players by default, and the Host can raise that up to 8.

![Hosting a game: pick a save and set a password if you want one.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/02_host_screen.png)
*Hosting a game: pick a save and set a password if you want one.*

![The Lobby Browser lists live public games with their ping.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/03_lobbies_screen.png)
*The Lobby Browser lists live public games with their ping.*

## One Sector, shared

- **Mixed lobbies — play your way together:** in the same room, some players can fly their own independent fleets, others can ride aboard the Host's fleet as co-pilots, and anyone can join as a **Live Read-Only Spectator** to watch the Host's campaign and battles without touching their fleet, cargo, or credits.
- **Fly together:** see every other player's fleet moving in real time, right-click a teammate's fleet in open space to follow them across star systems and hyperspace, and spot them on the sector map. When the lead fleet turns **Sustained Burn** on or off, every following fleet matches it automatically.
- **Same world:** NPC fleets, derelicts, stations, markets, colonies, surveys, contacts and missions stay in step for everyone.
- **Shared markets:** everyone sees the same goods and ships for sale, including on the black market and military market, and trades update those markets for all players. Your storage at other factions' markets stays private, while storage at your colonies is shared with the team.
- **Storyline:** the Host leads the storyline and Galatia Academy jobs, including Sebestyen's repeatable jobs. When the Host starts one, everyone sees a notice in the campaign feed and multiplayer chat. Players with their own fleets can follow its progress in a read-only Intel card and take their own personal contracts. The Host receives the storyline mission's credit reward.
- **Shared story unlocks:** when the Host unlocks Gates, scans Gate destinations, or gains storyline abilities such as Transverse Jump, every player gains that access or ability. The Janus Device and unique ships remain single objects and are not copied or lent to other players.
- **Shared time:** hold Shift to ask for 2x speed, or press Space to ask for a pause. It happens once everyone with their own fleet agrees. Co-pilots can use the same keys to signal that they want to speed up or pause; their signals appear as gray icons in the Players panel and do not change the shared time.
- **Shared Radar:** your teammates' sensors reveal contacts for you.
- **Raids and bombardments:** when someone raids a colony or bombards a planet, other players in the same star system see the effect on the campaign map.
- **Pings and distress calls:** mark a spot for the team or call for help with a distress beacon.

![Following a teammate across the campaign map.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/04_campaign_follow.png)
*Following a teammate across the campaign map.*

## Trade face to face

Hail a nearby teammate and open Starsector's own trade screen. Swap credits, fuel, supplies, weapons, fighters and whole ships, watch each other's offers update live, and confirm together.

![The live player trade window.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/05_player_trade.png)
*The live player trade window.*

## Fight together. Or don't.

- **Co-op battles:** jump into a teammate's fight as a human ally and take on pirates, fleets and stations together.
- **Shared Claim Victory:** when the enemy is in full retreat in a co-op battle, every player, including those riding in another player's fleet, sees **Claim Victory** in the Escape menu. Confirming it ends the battle in victory for everyone. PvP battles still use **Concede**.
- **Shared fleet retreat:** when your side orders a full retreat in a co-op battle, every player in the battle sees your fleet retreat.
- **Real PvP:** challenge a nearby player to a battle with permanent results. Ships you lose stay lost, and lost crew is counted just like in a normal battle.
- **Simulated PvP:** fight it out live, then get every ship, crew member and readiness point back afterwards. Bragging rights only.
- **Several players** can fight in the same battle.

![A Real PvP battle, side by side.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/06_pvp_battle.png)
*A Real PvP battle, side by side.*

![A co-op battle against a hostile fleet.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/07_coop_battle.png)
*A co-op battle against a hostile fleet.*

![Host and Guest fighting side by side in the same battle.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/08_splitscreen_combat.png)
*Host and Guest fighting side by side in the same battle.*

## Talk it out

Press Enter to chat with your crew. Joins, departures, trades and battles show up as notices, and you can scroll back through the session history. Small **All**, **Chat** and **Activity** tabs let you show everything, only player messages, or only event notices. If you like, each player can have their own colour in chat and in the Player List.

The Player List in the top-right corner shows who is doing what and where, along with everyone's credits, supplies, ships, and ping at a glance.

![In-game chat with session notices.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/09_ingame_chat.png)
*In-game chat with session notices.*

## Players HUD

While you fly on the campaign map, the **Players** panel in the top-right corner lists everyone in the game. Its header simply reads `Players (N)`, with the number of players listed.

Each row shows, from left to right: the player's name, their **Status**, their **Location**, their distance from your fleet, their credits (**$**), their **Supplies**, how many ships they have, and their **Ping**.

- **Player colours:** each player gets their own colour for their name in the Players panel and in chat, so it is easy to tell at a glance who is who. The Host is sky blue. To turn this off, set `colorCodePlayers` to `false` in `saves/common/multiplayer_config.json`, or untick **Color-Code Players** in LunaLib's Mod Settings.
- **`[Host]` badge:** the player hosting the room always has `[Host]` after their name.
- **Green Location:** a green location means that player is looking after the star system or area they are in, keeping it running for everyone there. Other locations are shown in a pale blue-gray.
- **Status:** shows what each player is doing, such as `Ready`, `Following`, `In Battle` or `Paused`. A player asking for 2x speed shows `>> Ready` (or `>> Follow` while following), and `>> 2x` once everyone is speeding up. Players riding in the Host's fleet show `Co-Pilot`, and players watching in read-only mode show `Spectating`.
- **Alerts:** a red `SOS` in Status means that player has sent a distress call. An amber `FUEL` means their fuel is running low (below 20%).
- **Credits:** shown in gold, shortened for large amounts, for example `48.5K` or `1.3M`.
- **Supplies:** shows how many supplies a fleet carries and how many days they will last, for example `40 (18d)`. The colour tells you how long they will last: green for more than 60 days, yellow for 30 to 60, orange for 15 to 30, and red for less than 15. Gray means unknown.
- **Time signals:** gray fast-forward or pause icons show that a co-pilot would like to speed up or pause. Co-pilots do not vote on shared time.
- **Ping:** your own row shows `You`. For other players, the ping is a calm blue when the connection is healthy, amber when they are connected through the relay, and red when the connection is slow (over 250 ms). Hover over a player's ping to see whether the connection is direct or relayed, and the current ping and packet loss alongside the worst values from the last 30 seconds.
- **Riders under the Host:** players who joined with **Ride in Host's Fleet** are listed indented under the Host's row, marked with `└`. If you are the Host, their distance reads `Aboard`.
- **Captain portraits:** during a multiplayer session, the Host's captain portrait has a gold star in the bottom-right corner, and other human players have a blue dot there. These marks disappear when the session ends and are not stored in saved games.
- **Click a teammate's name** to set a course to them. If they are in the same star system, the course leads to their fleet; if they are elsewhere, it leads to their star system or their spot in hyperspace. A short message confirms, for example `Course set to Alex in Corvus.`
- **Red `×` (Host only):** the Host sees a small red `×` at the right end of every other player's row. Clicking it asks `Are you sure you want to kick ...?`, with an option to block that player from rejoining this session.
- **Minimize:** click the small triangle in the panel's top-right corner to shrink it to a small square, and click the square to bring it back. Your choice is remembered the next time you play.
- **When it hides:** the panel steps aside while a dialog, menu, main tab or battle is open, and comes back when you return to flying.

## The Multiplayer Helper

The Multiplayer Helper is a small separate program that runs next to the game. Starsector's built-in mod security stops mods from reading or copying save files or connecting players over the internet without port forwarding, so the helper handles online lobbies, connections and save sharing for you. It comes ready to run for Windows and Linux (`x86_64`), with its full source included. Direct LAN play works without it.

![The Multiplayer Helper running next to the game.](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/screenshots/10_helper_running.png)
*The Multiplayer Helper running next to the game.*

## Download and install

Download `Multiplayer-1.1.0-0.98.5a-RC10.zip` from the [Releases page](https://github.com/MakeTheFuture/starsector-multiplayer/releases).

1. Extract it so you end up with `Starsector/mods/Multiplayer/mod_info.json`.
2. Enable **Multiplayer** in the launcher's Mods tab.
3. To play online, start the Multiplayer Helper: on Windows run `start-multiplayer-helper.bat` (or `start-multiplayer-helper-and-game.bat` to launch both the helper and Starsector together) in `mods/Multiplayer/helper/windows`; on Linux run `start-multiplayer-helper.sh` (or `start-multiplayer-helper-and-game.sh`) in `mods/Multiplayer/helper/linux`.
4. Click **Multiplayer** on the main menu to host or join.

Every game you host appears in the public Lobby Browser and also has a room code you can share with friends. To limit who can join, tick **Require a password** on the **Host Game** tab and enter a password. Password-protected games remain listed, and joining players must enter the correct password. If you try to join one without entering a password, the Join Game screen asks you to enter it before continuing. When you ask to ride in the Host's fleet, the joining screen tells you that it is waiting for the Host to approve; the save transfer progress bar appears once the Host approves and the transfer begins.

Every game uses the same rules. Players can challenge each other to a duel, which starts only if the challenged player accepts. Co-op bounty and salvage credits are split among teammates, and planet surveys and charted star systems are shared with everyone. Under **More Game Settings** on the **Host Game** tab, the Host can change the maximum number of players and turn Shared Radar on or off.

**Requirements:** Starsector 0.98.5a-RC10. No other mods are required. LunaLib is optional and only adds Multiplayer entries to its Mod Settings menu.

**Official support:** vanilla Starsector plus Multiplayer only. Multiplayer identifies things in the game by how they behave rather than by fixed vanilla lists, which gives other mods a better chance of working, but other mods are not officially supported yet.

**Everyone needs:** the same Starsector version, the same Multiplayer version and the same enabled mods. Before joining, select a game in the Lobby Browser and click **Compare Mods** in the Selected Game Details panel on the right to see whether your Starsector versions match, followed by both players' mods and their versions. The Host's game version shows as Unknown if the Host's game does not report it. If the Host hasn't shared a mod list, your mods are checked when you join. If something differs, a Mod List Mismatch window shows exactly what.

## Controls

| Keys | What it does |
|---|---|
| **Enter** | Open chat while flying on the campaign map. Press Enter again to send and close, or Escape to close without sending. |
| **Right-click a teammate's fleet** | Follow them in open space. Right-clicking anywhere else still moves the camera as usual. |
| **Alt + P** | Ping your current location on the campaign map for all teammates (open flight only). |
| **Alt + B** | Send a Distress Beacon at your current location for all teammates (open flight only). |

When you ride in the Host's fleet, press **Escape** in a shared conversation to return to the campaign map. You'll stay there until you click the station, planet, or fleet the Host is interacting with, or until the Host opens a new conversation or starts a battle. Choosing **Leave** in the conversation itself suggests leaving to the Host.

Clicking a teammate's fleet on the campaign map opens their menu: **Hail / Chat**, **Follow Partner**, **Trade**, and battle options.

## Settings

If you use LunaLib, you can change the Multiplayer panel, connection latency readout, teammate visibility on the sector map and chat key from LunaLib's Mod Settings.

Other settings live in `saves/common/multiplayer_config.json`:

| Setting | Default | Meaning |
|---|---|---|
| `role` | `"auto"` | `"auto"` picks Host or Guest automatically. You can also choose `"host"` or `"join"`. |
| `hostAddress` | `"127.0.0.1"` | Address of the Host's PC for Direct LAN play (`127.0.0.1` means the same PC). |
| `port` | `19420` | Port used for Direct LAN play. |
| `callsign` | `""` | Name other players see. |
| `autoConnect` | `true` | Connect automatically when a campaign loads. |
| `combatLockdown` | `true` | While playing together, battles cannot be paused, sped up or slowed down. |
| `showStatusBanner` | `true` | Show the small Multiplayer status line. |
| `updatesPerSecond` | `10` | How often fleet positions are shared (1 to 20). |
| `cosmeticMods` | `[]` | Ids of look-only mods that may differ between players. |
| `roomPassword` | `""` | Optional room password. |
| `helperPort` | `19421` | Local port of the Multiplayer Helper. Change it only to run a second helper on the same PC. It can also be set on the **Advanced** tab of the Multiplayer window. |
| `alwaysShowPartner` | `true` | Always see teammates and their map markers, or follow normal sensor range. |
| `hostSharedRadar` | `true` | Host setting: teammates share sensor contacts. |
| `colorCodePlayers` | `true` | Give each player their own colour in the Player List and in chat. |
| `verboseLogging` | `false` | Write extra detail to `starsector.log` when tracking down a bug report. |

## Multiple games on one PC

You can run up to four independent copies of Starsector on the same computer to test hosting, joining, co-piloting, or spectating locally:

1. Run `start-multiplayer-helper-and-game.bat` (Windows) or `./start-multiplayer-helper-and-game.sh` (Linux) for the first window.
2. Run the bundled second-, third-, or fourth-window launchers (`start-multiplayer-helper-and-game-second-window.bat`, etc.) for additional windows — or start just the helper with `start-multiplayer-helper-second-window.bat` and set **Helper Port** (`19422`, `19423`, or `19424`) on the **Advanced** tab.
3. Each window automatically keeps its own player profile and helper port so windows do not overwrite each other's settings.

## Good to know

- **Player List Supplies colors:** the Supplies column shows days of supplies remaining — green above 60 days, yellow from 30 to 60, orange from 15 to 30, and red below 15.
- Campaign speed-up and pausing are shared: they happen once every player agrees.
- Combat pause and combat speed-up are off while playing together.
- Each player should finish the Galatia tutorial, or pick a skip-tutorial start, before meeting up.
- Shared objects, stations and NPC fleets cover the star systems or hyperspace areas the players are currently in.
- Battle experience, faction standing and post-battle debris fields are shared; cargo loot after a battle stays with the player who fought.
- **If the player hosting the room leaves**, the other players are disconnected cleanly and return to single-player with their own local fleets. The game then shows that Multiplayer is waiting to reconnect and keeps retrying. Hosting does not move to another player, so the room ends when its host leaves. Save your game and start a new room if you want to keep playing together.
- **Ride in Host's Fleet** (joining as a single ship inside the Host's fleet) is still in development and requires further testing. Please report anything odd you see.
- **Upcoming teaser video:** A short gameplay teaser (under 2 minutes) showing a player joining a Host lobby, trading with the Host, starting and conceding a PvP battle, following the Host, and flying off together is planned.

<details>
<summary>Technical Details & Architecture</summary>

For the curious: here is how Multiplayer fits together behind the scenes. Full details are in [ARCHITECTURE.md](ARCHITECTURE.md) and [HOOKS.md](HOOKS.md) (the Starsector API calls the mod uses), and what is supported, untested or out of scope is listed in [SUPPORT_MATRIX.md](SUPPORT_MATRIX.md).

**1. System & Sandbox Boundary**

The Java mod runs inside Starsector and talks to the local Multiplayer Helper, which handles save files and online connections through iroh peer-to-peer links and public lobby discovery over the Mainline DHT.

![System and sandbox boundary](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/diagrams/01_system_overview.png)

**2. Join, Mod-Parity & Save Transfer**

How a player joins: the Host's save is packed and sent, the mod list and versions are checked, and the joining player loads the shared sector and picks a starting fleet.

![Join, mod parity and save transfer](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/diagrams/02_join_save_transfer.png)

**3. Live Combat Sync & Ownership**

How live co-op and PvP battles start, how each player deploys only their own ships, and how ship states and destroyed ships are shared during the fight.

![Live combat sync and ownership](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/diagrams/03_live_combat_sync.png)

**4. N-Player Campaign Authority & Sync Topology**

How the Host relays updates between players, how world authority moves temporarily when the Host is busy, and how each game applies fleet, space object, market, mission and orbit updates.

![N-player campaign authority and sync topology](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/diagrams/04_campaign_authority.png)

**5. Live Co-op / PvP Combat & Region Authority Handoff**

How co-op battles are announced and joined late, and how region authority moves away from and back to a fighting player.

![Live combat and region authority handoff](https://raw.githubusercontent.com/MakeTheFuture/starsector-multiplayer/main/docs/diagrams/05_live_combat_authority.png)

</details>

## Troubleshooting

### Saving a Debug Bundle

If something goes wrong while playing Multiplayer, you can save a debug bundle and attach it to your bug report.

- **Where the button is:** open the **Multiplayer** window from the main menu. The **Save Debug Bundle** button is at the bottom-left of the window, on every tab.
- **When to click it:** right after the problem happens, and **before** you restart Starsector. Starsector clears `starsector.log` each time it starts, so restarting first loses the details of the problem.
- **What is saved:** one zip file containing a copy of `starsector.log`, the Multiplayer Helper's own logs, your list of enabled mods (`mods/enabled_mods.json`), and a short summary with the Multiplayer and Starsector versions, your operating system, your UI scale, whether you were hosting or joining, and the latest combat and sync events.
- **Your privacy:** room passwords, private keys, login tokens and your Starsector serial key are removed from the bundle automatically.
- **Automatic session timeline:** Multiplayer keeps a short rolling timeline of recent session, screen, and battle events in memory (with secrets scrubbed automatically) and includes it in the debug bundle to make rare bugs much easier to track down.
- **Where Multiplayer stores its files:** all Multiplayer runtime folders (`logs`, `save-backups`, `debug-bundles`, and `guest-fleets`) live neatly under `saves/common/Multiplayer/` inside your Starsector folder. When a debug bundle is saved, the Multiplayer window shows the full zip path so you can attach it to your bug report.

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for the full version history.

### 1.1.0

- **Live Read-Only Spectator Mode:** join any running session as a spectator to watch the Host's campaign and battles live without flying a fleet or editing their ships, cargo, or credits.
- **Dynamic starter fleets & scrollable save picker:** when joining with your own fleet, pick from fresh starter fleet presets built from your installed ships, or scroll cleanly through all of your existing saves to import a fleet.
- **One-click paired launchers & per-window profiles:** new helper-and-game launchers start both the Multiplayer Helper and Starsector together, and extra windows on the same PC keep separate profiles automatically.
- **Combat & campaign fidelity:** exact directional armor-grid sync, multi-module ship parity, smooth cargo pod orbits around planets and stars, and a fix for ships lingering as 1-HP husks at the end of battle.
- **Crash Forensics & Debug Bundles:** one-click **Save Debug Bundle** now includes a scrubbed rolling timeline of recent session and battle events, and all Multiplayer runtime folders live neatly under `saves/common/Multiplayer/`.
- **Single AGPLv3 license:** the entire mod (code, assets, and APIs) is now licensed under GNU AGPLv3 with a Section 7 Starsector Linking Exception.

### 1.0

- **First public release** of Multiplayer.
- **Real explosions in co-op battles:** ships destroyed in co-op battles explode and break apart into drifting hull fragments on every player's screen, just like in single-player.
- **PvP targeting and AI:** in PvP battles, ships can be targeted with R as usual, and computer-controlled ships keep fighting.
- **Clear Host badge:** the [Host] badge in the Player List always marks the player hosting the room, and the wider Player Name column fits names without cutting them off.
- **Trade on every tab:** the Fleet (F) tab of a player trade shows the Current transaction summary with the Abort and Confirm (G) buttons, just like the Cargo tab.

### 0.10.1

- **Player trade overhaul:** trade uses Starsector's own transfer screen, with its native Confirm and Abort buttons, and trades are matched to the right player every time.
- **Real and Simulated PvP:** 1v1 PvP battles run and sync reliably. Real PvP keeps ship losses and applies your own crew losses; Simulated PvP gives everything back afterwards. Concede ends a PvP battle.
- **Smoother campaign:** other players' fleets and orbits move more smoothly, and the shared world stays steady when responsibility for a star system passes to another player.
- **Follow chains:** follow lines show who follows whom for every player, and a whole chain of following fleets turns Sustained Burn on or off together with the leader.
- **Supplies column:** the Player List shows each player's supplies and days left, coloured green, yellow, orange or red.
- **Chat:** compact All / Chat / Activity tabs, optional player colours, and messages containing `%` display correctly.
- **Bug reports:** `starsector.log` records short, structured Multiplayer entries that make problems easier to diagnose afterwards.

## Building from source

- **Java mod (`jars/Multiplayer.jar`):** compile `src/` with JDK 17 against Starsector's `starfarer.api.jar`, `starfarer_obf.jar`, `lwjgl.jar`, `lwjgl_util.jar`, `log4j-1.2.9.jar`, `xstream-1.4.10.jar`, `json.jar`, and `janino.jar`, then package the compiled classes into `jars/Multiplayer.jar`.
- **Multiplayer Helper (`helper/`):** run `cargo build --release` inside `multiplayer-helper/` (Rust 2021 edition, pinned dependencies in `Cargo.lock`) and copy the built binary to `helper/windows/multiplayer-helper.exe` (Windows) or `helper/linux/multiplayer-helper` (Linux `x86_64`).

## License

Licensed under **GNU AGPLv3** (`AGPL-3.0-or-later`) with a **Section 7 Starsector Linking Exception** (allowing linking with Starsector and allowing other Starsector mods to call `MultiplayerSyncAPI`), Copyright (c) 2026 MakeTheFuture. See [LICENSE](LICENSE). Source is bundled in the download and on [GitHub](https://github.com/MakeTheFuture/starsector-multiplayer).

---

If you enjoy my mods and want to support development, you can do so on [Ko-fi](https://ko-fi.com/makethefuture).
