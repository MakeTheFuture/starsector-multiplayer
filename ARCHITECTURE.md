# Multiplayer Architecture

Technical notes for developers working on **Multiplayer 2.0.0** (Starsector 0.98.5a-RC10). This document describes the
current 2.0.0 design throughout; the compact version history is at the bottom. Players are called **Host** and **Guest**
throughout. For the Starsector API calls the mod makes, see [HOOKS.md](HOOKS.md).

## Contents

- [The Multiplayer Helper](#the-multiplayer-helper)
- [Design principle](#design-principle-mod-quality-first-dynamic-discovery-second)
- [Sessions: Host, Guests and N players](#sessions-host-guests-and-n-players)
- [Joining, parity and save transfer](#joining-parity-and-save-transfer)
- [Campaign authority](#campaign-authority)
- [Campaign map sync](#campaign-map-sync)
- [Shared campaign time](#shared-campaign-time)
- [Economy, colonies and campaign progress](#economy-colonies-and-campaign-progress)
- [Player trading](#player-trading)
- [Live combat](#live-combat)
- [Ride in Host's Fleet](#ride-in-hosts-fleet)
- [UI, chat and following](#ui-chat-and-following)
- [Spectator Mode](#spectator-mode-early-preview)
- [Modder sync API](#modder-sync-api)
- [Diagnostics](#diagnostics)
- [Diagrams](#diagrams)
- [Version history](#version-history)

## The Multiplayer Helper

The Multiplayer Helper (`multiplayer-helper/`) is a small standalone program that runs next to Starsector, outside the
mod sandbox. It finds public games, connects players through home routers, and copies the host's save to a
joining player. The Java mod talks to it only through a local connection on `127.0.0.1:19421`, so the mod
itself stays inside the sandbox rules.

## Why the External Multiplayer Helper Is Required

Starsector runs mods inside a security sandbox. Three sandbox limits mean the jobs below cannot be done by the Java mod alone, so they are handled by the separate Multiplayer Helper:

1. **No filesystem access.** Sandboxed mod scripts cannot freely read or write files on disk, so the mod cannot read the host's save folder, package a save, or write a received save into a joining player's `saves/` folder. The helper does the save transfer and lets a joining player import a fleet from one of their own saves.
2. **No native peer-to-peer NAT traversal.** The sandbox does not allow the mod to use native networking libraries such as `iroh`, which provide encrypted QUIC connections, UDP hole-punching through home routers, relay fallback, and public lobby discovery. The helper provides these, so players can connect over the internet without port forwarding.
3. **No `ProcessBuilder`.** The mod cannot start other programs, so it cannot launch the helper itself. Players start the helper with the bundled launcher scripts, including `start-helper-and-game` launchers that start both the helper and Starsector for up to four windows, and the mod talks to it over a local connection on `127.0.0.1`.

The full open-source Rust source code of the helper is included in `multiplayer-helper/` for transparency, and the ready-to-run binaries are in `helper/windows/` (Windows) and `helper/linux/` (Linux). Direct LAN connections by address work without the helper.

## Why the Multiplayer Helper is Written in Rust

**1. Memory safety without a garbage collector for long-running co-op sessions.**
Co-op sessions can last for hours, with a steady stream of fleet, combat and chat data flowing between the
players. Rust checks memory and thread safety when the program is built, so the helper avoids whole
classes of crashes and data races without needing a garbage collector. With no garbage collector there are
no periodic collection pauses, which keeps the relay of game traffic smooth and predictable during long
sessions.

**2. A single static binary with no runtime dependencies for Windows and Linux players.**
The helper is built as one self-contained executable per platform (for example `multiplayer-helper.exe` on
Windows). Players do not need to install a separate runtime, virtual machine or framework, and there are no
library versions to match. Installing it is just copying one file, which keeps setup simple and avoids
"works on my machine" problems.

**3. `iroh`'s Rust-first reference implementation is the best-supported path for connections.**
`iroh` is written in Rust first, and its Rust library gets new features and fixes before any other
language binding. Using it directly gives the helper the most complete and best-tested support for:
- QUIC over UDP, including UDP hole-punching so two players behind home routers can connect directly;
- `iroh-gossip` for publishing and finding public lobbies;
- relay fallback through the free public n0 relays when a direct connection cannot be made.

Building on the reference implementation avoids lagging behind upstream changes or depending on a thinner,
less-tested binding.
## Same-Machine Testing

The mod reaches the Multiplayer Helper on `127.0.0.1:<helperPort>`. `helperPort` is stored in
`saves/common/multiplayer_config.json` (default `19421`) and can be changed in the **Helper Port** field on the
**Advanced** tab of the Multiplayer window. `MultiplayerMenuUI` applies it with `MultiplayerHelperClient.setConfiguredPort()`
when the window opens and when **Save & Close** is clicked; if the port changed, the old connection is dropped and
the next request goes to the new port. Tests can still override the port with `setPortForTests()`.

Each Starsector window auto-claims the first unclaimed local Multiplayer Helper on ports 19421-19424 through
`POST /claim`. The claim is a lease renewed every 10 seconds (`MultiplayerHelperClient.CLAIM_HEARTBEAT_MS`) so the helper's
30-second lease does not expire while playing. A port saved in the shared settings file is only a starting hint and
does not pin the window; only a port the player sets on the Advanced tab (other than 19421) is pinned. The Advanced
tab's Helper Port field shows this window's configured port, and the line under it shows the active port.

For several Starsector instances on one PC, start extra helpers with different ports and their own identity, e.g.
`multiplayer-helper.exe --bridge-port 19422 --local-game-port 19425 --identity-file guest.key` (or the bundled
launchers for windows 2, 3 and 4 (`start-helper-2`, `start-helper-3`, `start-helper-4`) in `helper/windows/` and `helper/linux/`), then set **Helper Port** in the other games. Guest fleets are
stored per helper identity: the store folder sits next to the helper's identity file, and each key is prefixed with part
of that helper's node id (`scoped_guest_key`), so several windows on one PC never overwrite each other's guest fleets.

## Design Principle: Mod Quality First, Dynamic Discovery Second

1. **The mod's own functionality, robustness and stability always come first.** A change is only made when it keeps
   or improves correct sync for vanilla play.
2. **Second to that, prefer dynamic runtime discovery over hardcoded vanilla type or ID whitelists**, so other mods
   have a fighting chance to be compatible without sacrificing stability.

In practice this means identifying things by behaviour and traits rather than by a fixed list of vanilla ids: orbit
sync discovers every orbiting entity in a system, cargo pods are recognised by the vanilla cargo pods plugin or any
subclass, storage by the vanilla `StoragePlugin` or a subclass, and colony submarkets by the vanilla colony submarket plugins
or their subclasses. Discovery stays cheap: it reads only the lists of the star systems players are currently in (never
a full-sector scan every frame), leans on game events where they exist, and otherwise runs on the existing slow sync
cadences (for example the ~1.5 s orbit cadence), sending updates only when something changed.

All synchronization layers are written against Starsector's generic API interfaces (`SectorAPI`, `MarketAPI`,
`SubmarketAPI`, `SectorEntityToken`, `MemoryAPI`, `CombatEngineAPI`, `Tags`). Only vanilla Starsector plus Multiplayer is
officially supported; other mods are best-effort.

All mod classes live under `com.makethefuture.multiplayer` (protocol classes in `com.makethefuture.multiplayer.net`).

## Sessions: Host, Guests and N Players

- **Player count:** 4 players by default, configurable from 2 to 8 (`max_players`). Every Guest, whether the first or a later one to join,
  uses the same sync path.
- **Host side:** one `peers` map (`LinkedHashMap<String, PeerConn>`) keyed by stable peer ids (`peer_1`, `peer_2`, ...).
  Every incoming message is dispatched by `SessionMessageRouter` across six route handlers
  (`SessionHandshakeRoutes`, `SessionPresenceRoutes`, `SessionCombatTradeRoutes`, `SessionWorldRoutes`, `SessionPlayerInteractionRoutes`, and
  `SessionModSyncRoutes`) under the centralized `SessionAuthorityPolicy` (guest authentication, mid-session
  profile locking, ground-raid pre-stamp validation, Host-only guards, and world/region/clock/battle authority).
  Every outgoing sync is encoded through the unified `WireCodec` escaping/formatting layer and broadcast by iterating over
  that map. One peer leaving only removes that peer; it never drops the others. The Host relays messages between Guests.
- **Controller lifecycle (`ControllerLifecycle`):** ordered registries coordinate campaign save hooks (`beforeCampaignSave`
  / `afterCampaignSave`, keeping `PartnerFleetRegistry` and `RollingExitBackupController` isolated) and campaign/session
  disconnect cleanup across every sync controller.
- **Guest side:** one `hostLink` to the Host plus a `joinerRemotePeers` map of the other players, filled from the
  Host's roster and relayed messages.
- **Peer tagging:** the Host stamps relayed messages with the sender's peer id, and any sender can set `"to"` to a peer
  id for a targeted message (PvP, trade). The Host routes a targeted message straight to that peer instead of
  broadcasting it.
- **`ROSTER` message (Host broadcast):** lists every player with id, name, status, ping, credits, ships, colonies and
  location, plus `"you"` (the recipient's peer id) and `"auth"` (the current world authority), and the Host's Shared
  Radar setting, plus the fixed shared surveys and shared loot rules. Guests use it for the full Player List.
- **One stand-in fleet per peer:** `PartnerFleetRegistry` keeps one `PartnerFleetController` per peer id, so every
  other player's fleet is drawn on the campaign map with the same sprite, scaling and system handling. Mirrored
  locations for NPC, entity and hyperspace sync cover the union of all connected peers' locations.
- **Fixed game rules:** every game allows consent-based duels, splits co-op bounty and salvage credits, and shares surveys.
  The lobby listing, `HELLO`/`HELLO_ACK`, and `ROSTER` retain these wire fields and send them as enabled; receivers always
  apply the fixed rules.
- **Reconnect:** a returning peer replaces its stale peer slot, and partner fleets left by the old connection are
  removed so exactly one peer and one partner fleet remain. When the game is full, up to four additional sockets may
  handshake briefly. A reconnect waits up to 1.5 seconds for the old socket to close; an active peer is never evicted
  because another connection claims its node ID, and admitted players never exceed the player limit.
- **Host kick and rejoin block:** host-only removal with confirmation, `KICK` notice to the removed player, system chat
  broadcast, and optional session block by helper node ID (`REJECT_BLOCKED`). The block list lasts for the hosted session.
- **Host disconnect recovery (`RiderHostDisconnectController`):** when any linked Guest loses the Host, the campaign
  pauses once, the Player List shows "Host disconnected — reconnecting...", and the Guest retries for 30 seconds
  (`GRACE_WINDOW_MS`). The pause is only applied once, so the player can unpause or save during this window. A rider
  keeps its rider state so it can resume riding if the Host returns. The Host sends a fresh in-memory session id in its
  handshake; only the same session can resume play. If the Host restarted, reloaded or opened another room, or the
  30 seconds expire, the Guest stops retrying, clears shared editor and trade locks, releases any local rider fleet and
  returns to a playable single-player campaign. Only if releasing the rider fleet fails does the mod save and exit to
  the main menu. Host migration to another player is not enabled.
- **Per-campaign state:** `campaignPlayerKey(campaignId, playerNodeId)` preserves per-campaign Guest state across sessions.

## Joining, Parity and Save Transfer

1. The Host starts **Host Game**; the Host's helper publishes the lobby publicly and creates a 5-character room code. An optional password restricts entry while keeping the lobby listed. The helper retains an internal unlisted-room option for isolated testing; the Host Game screen always publishes publicly.
2. A Guest joins from the Lobby Browser, with a room code, or by Direct LAN address. Lobbies show a live Ping measured by
   background `iroh` ping probes (up to 4 concurrent, 3.5 s timeout, 30 s cache) that never block listing or game traffic.
3. The Host's helper zips the Host save and transfers it to the Guest's helper, which places it in `saves/`.
4. **Strict parity & Host-controlled `cosmeticMods`:** the helper compares the Starsector version, the Multiplayer version
   and the normalized enabled mod list before joining, and the Host checks them again on `HELLO`. On a mismatch it replies
   `REJECT (reason=mod_mismatch)` with the Host's full sorted mod list (and any Host `cosmeticMods`), and the Guest sees
   the alphabetical side-by-side **Compare Mods** table listing Missing, Extra and Version Mismatch entries. The join stops.
   The Host configures cosmetic exemptions in `saves/common/multiplayer_config.json`; the bundled default is in
   `data/config/multiplayer_defaults.json`. The helper's `parity.rs` and the Java mod normalize the IDs to lowercase,
   remove duplicates and reject invalid IDs; each ID is limited to 128 characters.
   `cosmeticMods` (empty `[]` by default, bounded to 64 normalized mod IDs) is strictly **Host-controlled**: only the Host's
   list counts across the lobby browser, helper handshake, `HELLO` re-check, Direct LAN, and rejoins; a Guest's own config or
   wire payload can never widen it. Listed cosmetic mods may be missing, extra, or any version, while Starsector version,
   Multiplayer version, and `multiplayer` itself remain strictly checked and cannot be exempted. Both sides always transmit
   their full real mod lists; **Compare Mods** marks exempted rows as `(Allowed by host)` and displays the Host's full
   allowed cosmetic mods list when non-empty (showing nothing extra when empty), and accepted joins with exemptions log one
   compact line.
5. **Direct save loading (`DirectSaveLoader`):** the Guest loads the received save straight from the main menu through
   Starsector's own save-load flow, without restarting or copying files. Temporary joined saves are cleaned up if left
   unmodified when the player leaves. Rolling save backups are kept in `saves/common/Multiplayer/save-backups/`.
6. **Starting fleet:** the Guest can choose before joining, and that choice is carried into the campaign.
   The Guest picks **Fresh** (a starter fleet preset from `StarterShipCatalog`, based on the installed game and mods),
   **Import** (bring a fleet from one of their own saves, including exact vents, capacitors, hull mods, S-mods, D-mods,
   weapons and fighter wings, parsed by `multiplayer-helper/src/extras.rs`), **Clone** (a copy of the Host's fleet), or
   **Ride in Host's Fleet** (requires Host approval before the save is sent), or **Spectator**.
   New Own Fleet guests are placed by `GuestSpawnSelector` in Corvus unless Jangala's owner is hostile to them;
   otherwise they start at the home market of the friendliest suitable faction.
   Guest fleets persist per room across rejoins, and changing between riding and Own Fleet requires rejoining.
7. The Guest sends `HELLO`; the Host replies with the welcome, roster and world snapshot.

## Campaign Authority

### Per-region authority

`RegionAuthorityModel` scopes world/NPC simulation authority per star system (`regionId = "sys:" + systemId`) and per
hyperspace bubble/chunk (split dynamically by visual/sensor range `R` with hysteresis: merge at `1.25R`, split beyond
`1.75R` to prevent boundary thrashing).

- **Incumbent-first assignment:** any player alone in a star system or hyperspace chunk is immediately authoritative for
  that region. A player arriving into an occupied region joins as a client; the incumbent keeps authority so live NPCs
  and orbits never jump.
- **Blocking:** a player in tactical combat, an interaction dialog, a core tab, the pause menu or a manual pause counts
  as blocked. `LocalFleetState.detectBlockingState` / `MultiplayerSession.setLocalBlockingState` audit every such state.
- **Debounce (`RegionAuthorityModel.BlockingDebouncer`):** blocking is debounced on the way in (1400 ms for transient
  pause/focus flickers, 300 ms for UI/combat transitions). On the way out, a blocked peer only counts as unblocked after
  it has stayed unblocked continuously for 600 ms (`UNBLOCK_DEBOUNCE_MS`), so 100-200 ms status flickers cannot hand
  region authority back and forth. World authority is decided only by this debounced per-region table.
- **Handoff:** when authority leaves, is blocked or disconnects, `REGION_TABLE` announces the new authority and its
  incremented `regionEpoch`. The new authority waits for the current NPC set and ship rosters before taking over.
  `NpcMirrorController` promotes only live mirrors with a real roster, never placeholders; a fallback takeover preserves
  local fleets it cannot replace. The next unblocked peer is chosen in that region (deterministic tie-break: longest tenure,
  Host, lowest peer ID). Clients ignore stale epochs or foreign regions.
- **Ride-Along riders:** riders and Spectators never become region authority; riders remain members of the shared fleet's region. If the Host is blocked and no independent Own-Fleet player can take over, the Host keeps authority.
- **HUD feedback:** every player currently holding authority for their own region renders with a green `Location` in the
  Player List.
- **Global clock:** the campaign date/time stays globally authoritative under the Host, including while the Host is blocked
  or in combat. World and region simulation can still be delegated to an unblocked Own-Fleet player.

### Host busy in combat

While the Host is in tactical combat, Starsector pauses the Host's campaign scripts. `CombatLockdownPlugin` keeps
pumping `MultiplayerSession.advance()` and the shared-world controllers from the combat loop, so chat, joins, the
roster, player fleet movement and shared-world sync stay live. The Host's availability for world broadcasts follows the
same debounced region table as everyone else; temporary authority goes to an unblocked peer, and the `ROSTER` `"auth"`
field and the Player List note show who currently holds it.

## Campaign Map Sync

- **Player fleets (`LocalFleetState`, `CampaignStateApplier`, `PartnerFleetController`):** each game sends its fleet
  state about 10 times per second (position, velocity, facing, transponder, burn level, location, status) and its hull
  roster (base hull ids, flagship first). Receivers apply every `FLEET_STATE` field and draw the stand-in interpolated
  about 150 ms behind real time. Stand-ins use the player faction (player-blue ring), are ignored by NPC fleets, are
  never saved, and show the player's name plus a status tag such as `[In Combat]`. Active campaign abilities (Sustained
  Burn, Emergency Burn, Go Dark) and their thruster and contrail visuals are mirrored.
- **Status priority:** In Combat > In Dialog > Refitting / In Menu > Paused > Flying.
- **Partner map marker (`PartnerIntelPlugin`):** an intel entry marks every other player on the Tab system map and the
  sector / hyperspace map while `alwaysShowPartner` is on.
- **NPC fleets (`NpcMirrorController`):** the region authority broadcasts `NPC_SNAPSHOT` for the locations players are
  in; other games replace their local NPC fleets there with mirrors that match name, faction, fitted hulls, flagship and
  motion. Mirrors can be engaged by Guests through `NpcBattleController`: battle results, shared battle XP, faction
  standing changes and a salvageable post-battle debris field are applied on the authority, with a battle lock so two
  players never fight the same fleet. When world authority changes, the current mirrors stay on screen until the new
  authority's first snapshot arrives, and that first snapshot is accepted even if its numbering restarted lower
  (`worldAuthSerial`). Players' own mission/quest fleets are detected generically through mission memory flags.
- **Stations and campaign objects (`CustomEntitySyncController`):** stations, derelicts and debris fields (including
  debris band parameters and orbits) stay aligned when built, destroyed, salvaged or captured. Station sync never
  touches planet-backed colonies with orbital stations (`isStandaloneStationMarket`).
- **Space objects (`SpaceEntitiesSyncController`):** dropped cargo pods (recognised by the vanilla cargo pods plugin or
  a subclass) and abandoned station storage (the vanilla storage submarket, or the first submarket backed by the vanilla
  `StoragePlugin` or a subclass), megastructure flags (gates, cryosleepers, coronal hypershunts) and wormhole endpoints
  A and B. `ENT_LOCK` with a 2-second heartbeat gives one player at a time exclusive inspection of a salvage target
  (derelicts, debris fields, abandoned stations, objectives); a refused attempt shows "Another player is currently
  inspecting this." once. `ENT_VFX` (`kind=bombard`) replays the native `MarketCMD.BombardmentAnimation` on the target
  planet for other players in the system. `ENT_VFX` (`kind=raid`) is sent once per completed ground raid through
  `GroundRaidObjectivesListener`. `GroundRaidVfxSync` validates the sender, target, system, coordinates and count,
  applies duplicate and rate limits, and shows a smaller transient effect with native hit glows to other players
  in the same star system.
- **Cargo pod motion:** the Host is authoritative for the location and orbit of existing dropped cargo pods;
  another player supplies them only when first creating a pod. Spectators cannot broadcast container changes.
- **Hyperspace (`HyperspaceSyncController`):** slipstreams, storms and jump point locations/destinations.
- **Clock and orbits (`OrbitAndClockSyncController`):**
  - The Host broadcasts `CLOCK_SYNC` (calendar timestamp, cycle, month, day) on link, on new peer join and
    periodically. Campaign timestamps before 1970 are negative and are valid; only a missing or malformed timestamp is ignored. Other clients snap their `CampaignClockAPI` when drift exceeds about 0.23 real seconds, and
    immediately on link or when returning from a blocking dialog, menu or battle.
  - Every ~1.5 seconds, each star system's region authority discovers every orbiting entity in its system (planets,
    moons, jump points, orbital and derelict stations, relays, caches, debris, colony orbital station fleets and modded
    orbital bodies) from that system's own entity and fleet lists, and broadcasts `ORBIT_SYNC` with orbital angles under
    stable keys:
    - `market_station:<marketId>` for a colony or market orbital station fleet (station fleet entity ids are random per game);
    - `entity:<entityId>` for any other orbiting entity that has an id;
    - `orbit:<type>:<focus>:<radius>:<name>` for orbiting entities without an id, with duplicates ordered deterministically;
  - Receivers snap an entity when its angle differs by more than 0.5 degrees (`OrbitAPI.setCurrAngle` +
    `updateLocation()`, or `setCircularOrbitAngle`). Entities without a resolvable orbit or with a zero period are
    skipped; mobile fleets are skipped because fleet state syncs them. This keeps stations such as Warion orbital
    stations in the same place for every player.
- **Shared Radar (`SharedRadarController`):** enabled by default in every game (host-configurable on **Host Game**,
  synced through `ROSTER`), with a saved personal opt-out in the Multiplayer window footer. It mirrors teammate sensor
  strength, nearby contacts and derelict/anomaly discoveries. A contact starts being shared only when a teammate sees it
  better than the local player; once shared it stays shared while any teammate still reports it
  (`shouldKeepShared`), so shared contacts do not flicker off. While Always Show Partner or Shared Radar is on,
  teammates stay identified even when their transponder is off.
- **Map pings and distress (`MapPingController`, `MapPingIntelPlugin`):** the Host tab's **Ping Location** button places a shared tactical ping and
  **Send Distress Ping** sends a distress beacon; teammates see pulsing markers with **Set Course** and **Dismiss**.

## Shared Campaign Time

`CampaignSpeedAndPauseController` makes campaign speed-up and pausing shared:

- 2x runs when every fleet captain (the Host and Own Fleet players) requests it by holding Shift, or by following a
  player who requests it, through any follow chain. Any release, unfollow, combat, dialog or newly joined player returns
  everyone to 1x.
- Space records a pause vote; when all fleet captains vote, everyone pauses. Every fleet captain must also agree to
  resume. With only the Host and riders, the Host controls campaign time.
- Riders and Spectators do not vote on campaign time. Riders' time signals appear in gray in the Players panel.
- A captain with a dialog, menu or core tab open counts as busy and cannot agree to shared speed-up.

Battle time is controlled by `CombatLockdownPlugin` and `CombatPauseController`; see **Live Combat**.

## Economy, Colonies and Campaign Progress

- **Market economy (`MarketEconomySyncController`, `MarketStockSync`):** the Host owns the stock of shared trade
  submarkets on markets registered with the economy, including open, black and military markets. When a guest opens
  a trade, fleet or refit screen, vanilla updates the submarket and the guest restores the last Host snapshot and sends
  `MKT_STOCK_REQ`. The Host runs vanilla's restock and sends the complete submarket contents in bounded `MKT_STOCK`
  chunks: commodities, weapons, fighter wings, special items, ships with their fittings, and restock timers. Guests
  validate the whole snapshot before replacing the submarket, reject stale revisions, and restore the Host's stock if
  their local game restocks independently.
- **Market trades:** Own-Fleet guests send buys and sells only to the Host (`MKT_TX`). The Host checks the authenticated
  sender, sequence, quantities and available stock, then applies the entire trade or rejects it. Ride-Along trades use
  the Host's atomic trade arbitrator. The Host publishes a new snapshot after trades and checks recently opened markets
  once per second for other Host-side changes. Spectators cannot trade or request stock.
- **Storage:** personal storage at NPC markets stays private to each player. Player-owned colony storage is a shared
  vault synchronized with `MKT_VAULT` and the colony-storage `STOCK_SYNC` / `STOCK_DELTA` messages. The Host sends its
  storage changes to Ride-Along players through rider-only `MKT_TX` messages. Player-to-player trade markets are temporary
  and are not part of market stock snapshots.
- **Colonies (`MKT_COLONY`, `ColonyDiffTracker`):** founding, decivilization, ownership, size, Free Port, immigration
  settings, administrators, stability, market conditions, and full industry lists (building/upgrading/disrupted, AI
  cores, special items, improvements), with echo suppression and last-writer-wins conflict resolution. A newly colonized
  market gets the four vanilla colony submarkets plus any other registered submarket whose plugin is one of those
  vanilla colony submarket plugins or a subclass.
- **Market condition safety (`isSafeSyncableCondition`):** intel-backed or parameterized conditions are never added with
  `addCondition(id)`: `pirate_activity`, `pather_cells` and `hostile_activity` (their `advance()` throws
  `NullPointerException` with a null param), and `blockaded`, `event_food_shortage` and `event_bounty` (they override
  `setParam`). Transient local conditions (`event_trade_disruption`, `event_smuggling`, `shipping_disruption`,
  `recent_unrest`, `dissident`, `comm_relay`, `stealth_minefields`, `orbital_station`, `battlestation`, `starfortress`,
  `rogue_ai_core`, `ai_core_admin`, `decivilized_subpop`, `luddic_majority`, `frontier`, `regional_capital`,
  `orbital_burns`, `piracy_respite`) are excluded so local economy and intel systems manage them.
- **Player faction (`PlayerFactionSyncController`):** blueprint union, priority settings, doctrine, production queue,
  and host-authoritative relations between NPC factions.
- **Faction reputation (`FactionRepSyncController`):** shared player-to-faction standing across all factions.
- **World progress (`WorldProgressSyncController`):** planet surveys (monotonic `NONE < SEEN < PRELIMINARY < FULL`),
  salvaged derelicts, caches, debris and scanned gates, relays/buoys/sensor arrays builds and claims, charted star
  systems, and filtered sector/faction memory flags (denylist `isSyncableMemoryKey`).
- **Contacts and world managers (`ContactsAndWorldManagersController`):** comm directories, contacts, hireable officers
  and administrators, bar event claims, colony crises, and host-authoritative world event managers.
- **Shared missions (`SharedMissionController`, `SharedMissionIntelPlugin`):** missions and bounties are shared rather
  than duplicated. The **Mission Owner** (the accepting player, or the Host for main story chains) runs the single
  authoritative vanilla mission script; the **Region Authority** simulates live mission fleets and combat in the target
  system. Intel cards and map markers are mirrored to other players (and removed before saving), battle outcomes are
  reported back to the Mission Owner, and credit/reputation payouts are shared.
- **Host-led storyline (StoryMissionGuard, StoryMissionCommands, StoryUnlockSync):**
  the Host owns storyline missions and missions with sector-global references, including Galatia Academy jobs.
  StoryMissionCommands checks Own-Fleet guests' dialogue rules before they execute and filters Host-only offers
  from mission hubs; SharedMissionController quarantines any such mission that starts locally on a guest.
  The Host announces each start in the campaign feed and multiplayer chat. Guests receive read-only Intel cards
  showing the current stage and no duplicate storyline credit payout. SpaceEntitiesSyncController sends the
  Host's effective gate activation, player access, and scanning flags, and StoryUnlockSync sends
  storyline abilities and scanned Gate destinations. Only the Host can publish these updates. The Janus Device is
  excluded from mission-item synchronization and lending.
- **Loot split (`MultiplayerLootSplitController`, `SharedLootController`):** conserved co-op bounty and salvage credit
  splitting in every game. When several separate fleets take part in a co-op battle, commodities from the Host's battle
  are divided evenly and weapons, fighter wings and special items are dealt out in turn. Riders share the Host's fleet
  and receive no separate share; `RiderLootPreviewController` streams them a read-only loot preview.
- **Shared market transaction rollback:** market sync accounts for items moved but not yet confirmed, and rejected
  Own Fleet market transactions restore the guest's credits, cargo and ships.
- **During combat:** campaign scripts do not run while a battle is on screen, so `CombatLockdownPlugin` also advances
  the shared-world sync controllers during combat.

## Player Trading

`NativeTradeSession`, `PlayerTradeSubmarketPlugin` and `PartnerTradeController`:

1. A player clicks **Trade** on a nearby teammate (or accepts a trade request); both open Starsector's native Cargo
   trade screen (`VisualPanelAPI.showCore(CoreUITabId.CARGO, partnerFleet, CoreUITradeMode.OPEN, listener)`).
2. The screen is backed by a temporary non-economy `MarketAPI` (never registered with `EconomyAPI`) and the
   `mp_player_trade` free-transfer submarket (`StoragePlugin` subclass, no tariff). Credits are represented by the
   `mp_trade_cash` commodity (1 Cash = 1 credit, 0 cargo space).
3. The temporary market always uses the player faction, so the header never shows "Neutral"; the partner's side is
   labelled "<Partner>'s Trade Offer". After `showCore` builds the screen, the trading partner's captain portrait is
   shown in the top-left picture and the original picture is restored on close.
4. The screen's own left panel (vanilla `campaign/ui/E`, reached through its public `getFlavorText()` with
   sandbox-safe `MethodHandles`) is filled with the live trade summary instead of vanilla port flavor text, and
   refreshed whenever offers or confirmations change and after tab switches or resizes. If the panel cannot be found,
   nothing is changed.
5. The screen uses the vanilla non-colony transfer layout and vanilla **Confirm** and **Abort** buttons; the native
   "Colony Info (M)" button is hidden in place so it never appears on Player Trade.
6. Offers update live (`TRADE_OFFER`); both players confirm, and `commitLiveTrade` performs an idempotent atomic swap
   that tolerates out-of-order `TRADE_COMMIT` packets. Goods, ships and credits move, and the screen closes and resets
   for the next trade. Cancel or disconnect rolls back.
   A rider trading with an Own Fleet player takes the shared fleet's single-editor lock through
   `RiderTradeLockController`, which also holds the Host's fleet in place until the trade ends.
7. Defensive `NativeTradeSession.cleanupAllLeaks` runs in `finally`, `beforeGameSave()`, `onGameLoad()` and on
   disconnect so Cash or temporary markets can never leak into a save.

## Live Combat

- **Starting a battle:** co-op join requests or PvP challenges are targeted messages. Co-op battles are announced only
  once the fighter is actually in live combat (never while only in an encounter dialog). The battle authority
  re-advertises an active co-op battle every 4 s (`COOP_REANNOUNCE_INTERVAL_MS`) with a `live` flag and, for stations,
  the station market id, so late joiners and players who left can rejoin by clicking the partner fleet, the enemy fleet
  or the contested colony/station. `checkBattleWatchdog()` recovers stuck phases.
- **Same battlefield (`SyncedBattleCreationPlugin`):** `MultiplayerCampaignPlugin.pickBattleCreationPlugin` supplies the
  battle creation plugin so every participant gets the same `mapWidth`, `mapHeight` and Battle Objectives (180-degree
  coordinate and owner flip in PvP). Every player enters with `owner == 0` on their own client.
- **Own fleet only:** `PartnerFleetController.hidePartnerFleetsForBattle` temporarily removes partner stand-in fleets
  before battle creation, so each player's native deployment picker shows only their own fleet. Mirrored teammate ships
  on the local side are never the local flagship and get `deployment_points_mod` multiplied by 0 under
  `mp_partner_dp_zero`, so teammates' ships never eat into the local DP budget.
- **Mirrored ships (`MirrorShipFactory`, `MirrorShipCapture`, `MirrorShipSpawner`, `MirrorShipGameAdapter`, `MirrorShipConditionSync`, `MirrorShipWeaponsSync`):**
  `MirrorShipCapture` captures rosters and live ship states; `MirrorShipSpawner` builds and spawns mirrored fleet members
  with `CR >= 0.25`, not mothballed, full crew, unlocked controls, and `RemoteMirrorShipAI` (a no-op `ShipAIPlugin`) so
  no disconnected-AI icon appears; `MirrorShipGameAdapter` bridges Starsector APIs to `MirrorShipFactory`'s pure appliers;
  `MirrorShipConditionSync` owns directional armor grids, EMP non-permanent disable/repair, and the local hull-death guard;
  and `MirrorShipWeaponsSync` preserves exact vanilla weapon cooldowns, turret slew, ammo, and carrier bay suppression.
  3 to 8 players spawn in collision-free lanes (`CombatProtocol.computeSpawnPosition`).
- **Ship state sync (`LiveCombatPlugin`, `CombatProtocol`):** position, facing, velocity, hull, armor, flux, shields and
  shield facing, phase cloak, overloads, venting, ship systems, weapon fire and weapon groups, fighters, missiles and
  retreats. Mid-battle reinforcements are deployed live.
- **Destruction replication:** when a previously deployed ship disappears from `engine.getShips()`, a terminal
  destroyed/disabled/retreated state is synthesized and re-sent a few times; receivers apply it and never let a stale
  out-of-order packet revive a destroyed ship, so ships disappear for everyone at the same time.
- **Local ship control and shuttle pods:** the local player (especially a late co-op joiner) always keeps control of one
  of their own ships, preferring their flagship and otherwise their highest-DP own ship. Control is never reassigned
  while the deployment dialog is open or during a vanilla Tab -> click ship -> X shuttle pod transfer, and mirrored ships never
  overwrite the local player's own ship or shuttle transfer target.
- **PvP:** each game sees itself at the bottom of the map, so the opponent's ships, velocities, facing, shield facing
  and weapon aim are mirrored across the map center (`CombatProtocol.mirrorPvpState`). Auto-deployed opponent reserves
  that the other player never deployed are removed (`suppressAutoDeployedEnemies`). **Real PvP** has permanent results
  and requires the same location and at most 900 su; otherwise a course is laid in toward the target. **Simulated PvP**
  (`KIND_PVP_SIM`) snapshots both fleets before the battle and restores ships, hull, crew and CR afterwards. After Real
  PvP, each player's own crew losses are applied with vanilla's crew-loss calculation, while the opponent's copies are
  left unchanged. Concede is
  available from the on-screen **Concede** button (`CB_CONCEDE`), below Search & Destroy and Retreat in the tactical map.
  `RiderInputGuards` blocks PvP challenges when either fleet has an active rider.
- **Campaign view of battles:** while a partner is actually in live combat, `LiveCombatGame` creates Starsector's own
  `BattleAPI` between the partner stand-in (anchored beside the enemy or colony station) and the enemy, showing the
  native crossed-swords icon. `pickBattleAutoresolverPlugin` returns a null autoresolver at `HIGHEST` priority for that
  visual-only battle, so it never changes fleet strength; all other battles keep vanilla auto-resolve.
- **Aftermath:** XP, faction standing changes and post-battle debris are shared; co-op cargo loot is divided between
  separate fleets as described under **Economy, Colonies and Campaign Progress**. Riders leave the Host's battle together
  with the Host. If a player disconnects mid-battle, their ships return to local AI.
- **Battle time (`CombatLockdownPlugin`, `CombatPauseController`):** in a linked co-op battle any fighting participant
  can pause or resume. PvP needs both opponents to pause and both to resume. `CB_TIME` messages carry each player's
  latest request and are resent periodically. Co-op battles run at 2x while every fighting participant holds Shift;
  otherwise `CombatLockdownPlugin` holds speed at 1.0 under `multiplayer_speed_lock`. PvP speed-up is disabled, and
  Spectators never vote. Solo battles keep the normal single-player controls.
- **Shared Claim Victory (`ClaimVictorySync`):** in co-op, the battle authority publishes `CB_CLAIM_STATE` when the
  enemy is in full retreat. A participant's confirmed request from the Escape menu is sent as `CB_CLAIM_REQ`; the
  authority checks the battle epoch, participant and current availability, then ends the battle for everyone. An
  unavailable claim is refused with `CB_CLAIM_NO`. Spectators cannot request it, and PvP uses Concede instead.

## Ride in Host's Fleet

- **Joining:** `RiderApprovalQueue` collects requests, and `RiderHostApprovalDialogPlugin` lets the Host approve the rider
  and assign or accept a ship using the native fleet picker. Returning riders use `RiderRejoinChoiceDialogPlugin` to
  choose their previous ship, bring ships from a save, receive a ship from the Host, or start with a fresh ship.
- **Shared fleet:** `RiderFleetController` and `RiderProtocol` assign each rider a real ship in the Host's fleet, saved
  against the rider's stable identity. `SharedFleetMirrorController` sends `SHARED_FLEET_SYNC` with ships, fittings,
  officers, cargo and credits. The Host grants one edit lock for the whole fleet and applies
  `SHARED_FLEET_EDIT_PUSH` only from its holder. `RiderOfficerController` represents riders as captains.
- **Campaign controls:** the rider's local fleet is hidden and follows the Host. The Host steers and handles map
  interactions; `RiderInputGuards` blocks rider actions reserved for the Host. `FleetWarningPopupController` shares
  fleet warnings.
- **Dialog voting:** `HostDialogMirrorBridge` reads the Host's native dialog text and options and shares them as
  `DIALOG_MIRROR_STATE` through `SharedScreenSyncController`. `RiderMirroredDialogPlugin` displays them in a native dialog.
  A rider's choice sends `DIALOG_SUGGEST` with the authenticated sender and dialog epoch. The Host decides which option
  to take, writes vote tags onto its options and broadcasts `DIALOG_SUGGEST_SYNC`.
- **Comm Directory:** the Host sends contacts with `COMM_DIR_SYNC`, and `COMM_DIR_RESYNC_REQUEST` requests a fresh copy.
  `RiderNativeCommDirectory` closes native popups, discovers contact cards and turns detected card clicks into
  `DIALOG_SUGGEST` votes. `CommDirectoryPortraitBadgePlugin` draws the vote badges. See [HOOKS.md](HOOKS.md) for its
  MethodHandle access to vanilla UI.
- **Combat and disconnects:** `RiderCombatParity` synchronizes rider piloting and ship transfers. If a rider disconnects,
  `RiderDisconnectDialogPlugin` lets the Host keep the ship under Host control, keep and mothball it, or remove it.

## Spectator Mode (Early Preview)

A Guest joins a running session as a read-only Spectator from the Join screen or fleet setup dialog and sends
`SPECTATOR_JOIN`. The Spectator follows the Host's campaign and receives the Host's dialogs without voting rights.
`LiveCombatController.enterSpectatorObservation()` enters the Host's co-op battle without deploying ships or using
deployment points; the Spectator leaves when that battle ends.

`SpectatorReadOnlyGuard` disables UI actions that change the game. The Host independently enforces the default-deny
allowlist `SessionAuthorityPolicy.isSpectatorAllowedHostMessage()`: only connection messages, chat, mod-sync messages
and Comm Directory resync requests are accepted from Spectators. Spectators do not vote on time or become region authority.

## Modder Sync API

`com.makethefuture.multiplayer.api.MultiplayerSyncAPI` lets other mods share custom state. It is disabled by default.
After authentication, opted-in peers exchange `MOD_SYNC_HELLO` and communicate only over channels for which both peers
registered the same name and version. `SessionModSyncRoutes` validates `MOD_SYNC` messages, stamps the authenticated
sender, enforces rate limits and route authority, and uses a separate bounded queue so mod traffic cannot starve
combat messages. Channels can target the Host, all matching peers, one peer or messages from the battle authority.
See [docs/MODDER_API.md](docs/MODDER_API.md).

## UI, Chat and Following

- **Main menu:** the **Multiplayer** button sits in the title screen's right-hand menu, below **Load Game**, and opens the
  Multiplayer window with **Lobbies**, **Host** and
  **Advanced** tabs (Direct LAN address and Helper Port live under Advanced). The Room Code and Password fields match in
  width, and Lobby Browser headings are centered.
- **Player List HUD (`MultiplayerHudPanel`):** top-right panel during open campaign flight. The summary line above the
  column headings reads `Players (N)`. Columns, left to right: Player, Status, Location, Distance (dotted-line icon),
  Credits (gold `$`), Supplies, Ships (ship icon) and Ping (hidden when the connection latency readout is off).
  The room host's name carries a `[Host]` badge. `PlayerListOrder` sorts both this panel and the In-Session Players list the same way on every client:
  Host, Own Fleet, Ride-Along, then Spectator, with case-insensitive alphabetical names and peer-id tie-breaking
  within each group. Riders are shown indented with a co-pilot icon, with `Co-Pilot` in Status, and `Aboard` in Distance on the Host's own screen.
  A green `Location` marks a player currently holding region authority for their own region. Status shows activity cues
  (`Ready`, `Following`, `In Battle`, `Paused`, `>> Ready`, `>> Follow`, `>> 2x`), a red `SOS` distress badge and an
  amber `FUEL` badge below 20% fuel. Supplies show count and days left, coloured by days remaining. Clicking a
  teammate's name lays in a course to them. The Host sees a red `×` kick button on every other player's row, which
  opens a confirmation with a block-rejoin option. A persisted minimize triangle collapses the panel to a compact
  square. It hides while a dialog, menu, core tab or battle is open. `PING`/`PONG` are answered on the socket
  reader thread so latency is not inflated by frame time. The panel rebuilds only when its roster or layout changes;
  changing values update existing labels and tooltip zones in place, keeping hovered tooltips open. Connection tooltips
  show the connection type, ping, and packet loss on separate lines. `ConnectionHistory` keeps a bounded 30-second
  window per peer to report peak ping and packet loss. Ride-Along players send their fast-forward and pause preferences
  through the existing fleet-state fields; the panel draws those signals in gray, and consensus ignores them.
- **Follow chains (`FollowTopology`, `FollowLinesRenderer`):** follow relationships between all players form chains.
  Loops are refused, and a chain stays together when vanilla clears the move destination on arrival. Follow lines are
  drawn for every player's follow target. When the leader of a chain turns Sustained Burn on or off, every follower in
  the chain matches it.
- **Follow Partner (`FollowPartnerController`, `MultiplayerHotkeyListener`):** following in the same location does not
  lay a vanilla course on the partner (which printed "Laying in an intercept course" and cancelled on arrival). The mod
  steers the follower itself and draws its own light-gray dashed follow line. **Follow Partner** in the partner menu and
  an open-space right-click on the partner stand-in both start this follow; right-clicks elsewhere are untouched so
  vanilla free-look keeps working. Cross-system follow still uses the vanilla course.
- **Supplies column:** each row shows the fleet's supplies and days left, for example `988 (99+d)`. The colour shows
  how long supplies last: green above 60 days, yellow from 30 to 60, orange from 15 to 30, red below 15, and gray when
  unknown. Days are rounded down so the column never overstates them. This column is the only low-supplies cue.
- **Player colours (`PlayerColors`):** when `colorCodePlayers` is on (default), each player gets one stable colour from
  a fixed palette, chosen from their peer id (the Host is sky blue), used in the Player List and chat.
- **Chat (`MultiplayerChatUI`):** Enter (or the rebindable chat key) opens chat in open flight; the teammate menu's **Hail / Chat** option also opens it.
  A single Enter press sends the message and closes the chat bar (Enter is handled on release because the text field
  consumes the first key-down), Send/Close line up with the input box, and a scrollable history (up to 200 entries)
  keeps multiplayer events (joins, leaves, trades, quests, combat, colony and reputation changes) without duplicates.
  Compact **All**, **Chat** and **Activity** filter tabs sit between the header and the log. Chat lines are escaped so a
  literal `%` in a message or sender name is displayed as typed.
- **Optional LunaLib:** `LunaSettingsBridge` reads `data/config/LunaSettings.csv` only when LunaLib is enabled; LunaLib is
  not a dependency.
- **Save hygiene:** the campaign loop, listeners and campaign plugin are transient; stand-in fleets, NPC mirrors, map
  markers, shared mission intel and temporary trade markets are removed in `beforeGameSave()` and swept on load, so
  nothing multiplayer-only is written into saves.

## Diagnostics

Multiplayer writes short, structured one-line entries to `starsector.log` for session start (version, role, room and
state), links and disconnects, authority handoffs, trades, battles and world-drift checks. Setting `verboseLogging` to
`true` in `saves/common/multiplayer_config.json` adds extra detail for bug reports.

`CrashForensicsRecorder` keeps a bounded, redacted timeline of session, screen and battle events, which is included in
debug bundles. Runtime logs, save backups, debug bundles and saved Guest fleets are organized under
`saves/common/Multiplayer/`.

## Diagrams

All diagrams below are Mermaid flowcharts that read from top to bottom.

### 1. System & Sandbox Boundary

<!-- diagram: docs/diagrams/01_system_overview.png -->
```mermaid
%%{init: {"flowchart": {"wrappingWidth": 320}}}%%
flowchart TD
    LA["start-helper-and-game launcher<br/>starts Host helper and Starsector"]
    subgraph PA["Host computer"]
        subgraph SA["Starsector mod sandbox"]
            AM["Other mods<br/>opt-in MultiplayerSyncAPI"] <--> MA["Multiplayer Java mod<br/>Host relays the shared session"]
        end
        HA["Multiplayer Helper Rust<br/>outside the mod sandbox"]
        FA["saves/ folder"]
        MA <-->|"local TCP"| HA
        HA <-->|"read / write saves"| FA
    end
    LA --> MA
    LA --> HA
    DHT[("Public lobbies<br/>Mainline DHT and iroh gossip")]
    HA <--> DHT
    subgraph PB["Guest computer: Own Fleet, Ride-Along or Spectator"]
        HB["Multiplayer Helper Rust<br/>outside the mod sandbox"]
        FB["saves/ folder"]
        subgraph SB["Starsector mod sandbox"]
            MB["Multiplayer Java mod"] <--> BM["Other mods<br/>opt-in MultiplayerSyncAPI"]
        end
        HB <-->|"read / write saves"| FB
        HB <-->|"local TCP"| MB
    end
    HA <-->|"iroh QUIC P2P<br/>hole punching or relay"| HB
    HB <--> DHT
    MA <-.->|"Direct LAN by address<br/>no helper needed"| MB
```

### 2. Join, Mod-Parity & Save Transfer

<!-- diagram: docs/diagrams/02_join_save_transfer.png -->
```mermaid
%%{init: {"flowchart": {"wrappingWidth": 320}}}%%
flowchart TD
    START["Host starts Host Game<br/>helper publishes lobby with Ping and password status"] --> CHOOSE["Guest chooses how to play and joins<br/>Lobby Browser, room code or Direct LAN"]
    CHOOSE --> PARITY{"Password, if required, is correct?<br/>Game, Multiplayer and mods match?"}
    PARITY -->|"mismatch or refused"| MISMATCH["Show the problem, including Compare Mods<br/>join stops"]
    PARITY -->|"match, including cosmetic mods<br/>allowed by the Host"| PRE{"Ride-Along joining online?"}
    PRE -->|"Yes"| APPROVE{"Host approves the rider,<br/>or approved them earlier?"}
    APPROVE -->|No| STOP["Join stops"]
    APPROVE -->|Yes| SAVE["Guest receives and loads the Host save<br/>DirectSaveLoader opens the shared sector"]
    PRE -->|"No"| SAVE
    SAVE --> HELLO["Guest sends HELLO<br/>Host checks versions and mods again"]
    HELLO --> WELCOME["Host sends welcome, roster<br/>and world snapshot"]
    WELCOME --> MODE{"Guest role"}
    MODE --> OWN["Own Fleet<br/>Fresh, Import or Clone"]
    MODE --> RIDE["Ride-Along<br/>pilot a ship in the Host's fleet<br/>returning riders can rejoin their ship"]
    MODE --> SPEC["Spectator Mode (early preview)<br/>read-only"]
    OWN --> MODS["Optional mod sync after authentication"]
    RIDE --> MODS
    SPEC --> MODS
    MODS --> CHANNEL["MOD_SYNC_HELLO negotiates channels<br/>matching name and version share MOD_SYNC"]
```

### 3. Live Combat Sync & Ownership

<!-- diagram: docs/diagrams/03_live_combat_sync.png -->
```mermaid
%%{init: {"flowchart": {"wrappingWidth": 320}}}%%
flowchart TD
    START["Accepted co-op request or PvP challenge"] --> ROSTER["Share combat roster<br/>ships, fits, CR, officers, weapon groups"]
    ROSTER --> BUILD["MirrorShipSpawner and MirrorShipGameAdapter<br/>build mirrored ships"]
    BUILD --> DEPLOY["Fighting players deploy their own ships<br/>mirrored allies cost 0 DP"]
    BUILD --> RIDE["Ride-Along players enter the Host's battle<br/>and pilot their assigned ships"]
    BUILD --> SPEC["Spectator watches the Host's co-op battle<br/>no deployed ships and no deployment points"]
    DEPLOY --> LOOP["During battle: each owner sends ship states<br/>position, hull, directional armor, flux,<br/>shields, weapons, fighters and missiles"]
    RIDE --> LOOP
    LOOP --> APPLY["MirrorShipFactory, MirrorShipConditionSync<br/>and MirrorShipWeaponsSync apply states"]
    APPLY --> SPECWATCH["Spectators receive battle updates<br/>and never pause, speed up or claim victory"]
    APPLY --> TERM["Destroyed, disabled or retreated ships<br/>ignore stale packets"]
    APPLY --> TIME["CB_TIME: shared pause and 2x speed<br/>co-op: any fighter pauses, all hold Shift for 2x<br/>PvP: both must agree to pause or resume"]
    APPLY --> CAMP["CombatLockdownPlugin also advances<br/>session and shared-world sync"]
    TERM --> END["Battle ends: victory, shared Claim Victory<br/>in co-op, or PvP result or concede"]
    TIME --> END
    END --> BACK["Return to campaign<br/>riders and Spectators leave the battle with it"]
```

### 4. N-Player Campaign Authority & Sync Topology

<!-- diagram: docs/diagrams/04_campaign_authority.png -->
```mermaid
%%{init: {"flowchart": {"wrappingWidth": 320}}}%%
flowchart TD
    H["Host: session relay, campaign clock<br/>and world authority"]

    subgraph CAMPAIGN["Campaign synchronization"]
        OWN["Own Fleet Guests exchange fleet,<br/>colony, space-entity and mission updates"]
        MARKET["Shared markets<br/>Host applies MKT_TX trades<br/>and sends authoritative MKT_STOCK"]
        RECEIVE["Receiving games apply fleets, space objects,<br/>colonies, missions and orbits"]
        OWN --> RECEIVE
        MARKET --> RECEIVE
    end

    subgraph TEAM["Ride-Along and Spectators"]
        RIDE["Ride-Along: shared Host fleet<br/>SHARED_FLEET_SYNC<br/>edits only from the lock holder"]
        DIALOG["Host shares dialogs and Comm Directory<br/>DIALOG_MIRROR_STATE / COMM_DIR_SYNC"]
        VOTE["Riders vote with DIALOG_SUGGEST<br/>Host decides and shares votes<br/>with DIALOG_SUGGEST_SYNC"]
        SPEC["Spectators: read-only campaign and dialogs<br/>Host rejects game-changing messages"]
        RIDE --> DIALOG --> VOTE
    end

    MODS["Optional mod sync through the Host<br/>MultiplayerSyncAPI / MOD_SYNC<br/>Host checks sender, channel, limits and authority"]

    subgraph CONTROL["Authority and Host disconnects"]
        AUTH["Busy region authority can hand over<br/>to an unblocked Own Fleet player<br/>never riders or Spectators"]
        BACK["After 600 ms unblocked, authority can return<br/>REGION_TABLE announces each change"]
        AUTH --> BACK
    end

    subgraph DROP["Host disconnect recovery"]
        LOST["Guest loses the Host<br/>campaign pauses and Guest retries for 30 seconds"]
        RESUME["Play continues"]
        SINGLE["Return to single-player<br/>keep playing or save"]
        LOST -->|"same Host session returns"| RESUME
        LOST -->|"timeout or different session"| SINGLE
    end

    H --> OWN
    H -->|"MKT_STOCK"| MARKET
    H --> RIDE
    H --> SPEC
    H <--> MODS
    CAMPAIGN ~~~ TEAM
    TEAM ~~~ MODS
    MODS ~~~ CONTROL
    CONTROL ~~~ DROP
```

### 5. Live Co-op / PvP Combat & Region Authority Handoff

<!-- diagram: docs/diagrams/05_live_combat_authority.png -->
```mermaid
%%{init: {"flowchart": {"wrappingWidth": 320}}}%%
flowchart TD
    F["Fighting player enters live combat<br/>with an NPC fleet or colony station"] --> INVITE["CB_INVITE every 4 seconds while the battle lasts<br/>live flag, enemy and station market id"]
    F --> VIS["Other players see a native skirmish visual<br/>autoresolver disabled"]
    F --> REGION["Fighter becomes blocked<br/>300 ms UI or 1400 ms transient-pause debounce"]
    REGION --> HANDOFF["REGION_TABLE moves region authority<br/>to an eligible unblocked player if available"]
    INVITE --> JOIN["Other players click partner fleet, enemy fleet<br/>or contested station to join the battle"]
    INVITE --> RIDER["Ride-Along players automatically join<br/>the Host's battle"]
    INVITE --> SPEC["Spectators watch the Host's co-op battle<br/>without deploying ships"]
    JOIN --> MAP["CB_MAP and enemy roster<br/>SyncedBattleCreationPlugin builds the same map"]
    MAP --> LIVE["Live battle: ship states, reinforcements<br/>and terminal states"]
    RIDER --> LIVE
    LIVE --> SPEC
    LIVE --> END["Battle ends and aftermath is shared<br/>XP, faction standing and debris"]
    END --> LOOT["Co-op loot shared between separate fleets<br/>riders share the Host's fleet"]
    END --> CLEAR["Skirmish visual cleared"]
    CLEAR --> RETURN["After 600 ms continuously unblocked,<br/>region authority returns<br/>NPC mirrors remain until a new snapshot"]
```

## Version History

| Version | Main architectural steps |
|---|---|
| 0.1.x | Two-player link over Direct LAN, partner stand-in fleet and map marker, shared clock rules, combat lockdown, first NPC fleet mirroring, main menu Multiplayer window, chat. |
| 0.2.x | Multiplayer Helper (Rust, iroh) with Lobby Browser, room codes and save transfer. |
| 0.3.0 - 0.4.1 | Shared campaign objects and debris, mirrored fleet abilities, Guest battles against shared NPC fleets, full star system station sync. Renamed from Co-op Fleets to Multiplayer in 0.4.0. |
| 0.5.0 | Partner menu and trading, Guest starting fleet setup, hyperspace sync, shared faction reputation, markets, colonies, surveys and missions. |
| 0.6.0 | Live co-op and PvP battles, top-right Player List HUD, cross-system follow, optional LunaLib. |
| 0.7.0 - 0.7.6 | Up to 4 players (configurable to 8), unified N-player peer maps, authority handoff while the Host is in combat, per-region authority, shared missions, deep colony sync, 3+ player battles, native trade screen, strict mod parity. |
| 0.8.0 | Generic market economy, world progress and combat state sync without hardcoded vanilla ids. |
| 0.9.0 | Direct save loading, live two-way player trading, Shared Radar, map pings and distress beacons, Ride in Host's Fleet, lobby ping, full shared world. |
| 0.10.0 | Rebuilt live combat deployment and Battle Objectives, native campaign skirmish visual, colony-backed station protection, host migration. |
| 0.10.1 | Fair deployment points, destruction replication, co-op rejoin, shuttle pod protection, dynamic orbit discovery, authority release debounce, NPC mirror preservation, Shared Radar hold, custom same-location follow, trade screen portrait and summary, Multiplayer version parity, native non-colony Player Trade with native Confirm/Abort, peer-id targeted trade and PvP, 1v1 PvP lifecycle and combat interpolation, Real PvP crew losses, relay handoff that keeps live entities, campaign interpolation and clock sync, universal follow lines and loop-safe follow chains with convoy burn, Supplies column, chat filter tabs and player colours, helper `windows/` and `linux/` subfolders, structured `starsector.log` diagnostics. |
| 1.0.0 | First public release. Vanilla explosions and hull-fragment breakup for destroyed ships in co-op battles, PvP R-targeting and AI combat restored, [Host] badge pinned to the room host with a wider Player Name column, Current transaction, Abort and Confirm (G) on the Trade Fleet (F) tab. |
| 2.0.0 | Read-only Spectator Mode preview, opt-in modder sync API, Host-approved Ride-Along with shared fleet editing, native dialog voting and Comm Directory, Host disconnect recovery, Host-controlled cosmetic mod exemptions, shared battle time controls and Claim Victory, directional armor sync and Host-authoritative market stock. |
