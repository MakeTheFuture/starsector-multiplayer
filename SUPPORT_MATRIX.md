# Multiplayer: Support Matrix (1.0.0)

What Multiplayer for Starsector `0.98.5a-RC10` supports, what it deliberately does not support, what still needs testing or research, and how sync coverage has grown from `0.2.1` to `1.0.0`.

This document describes Multiplayer `1.0.0` throughout. The main body is rewritten for each release; the per-version columns in Section 6 are the version history. Players are called **Host** and **Guest** throughout.

---

## 1. Supported & Verified (Working in 1.0.0)

### Networking & sessions
- **Online play without port forwarding:** the bundled open-source **Multiplayer Helper** (Windows and Linux `x86_64`) connects players directly over encrypted `iroh` connections, using free public relays only when a direct connection cannot be made.
- **Public lobbies and room codes:** every hosted game is listed in the public lobby browser over the serverless Mainline DHT, with 5-character room codes, optional room passwords, and a live Ping column in the Lobby Browser.
- **Direct LAN:** play by address on the same PC or local network, which works without the Multiplayer Helper.
- **Up to 4 players by default (configurable 2 to 8):** every Guest uses the same sync path, relayed through the Host.
- **Host save transfer:** the Host's save is sent to each joining player, who loads the shared sector straight from the main menu.
- **Starting fleet & location:** joining Own Fleet players pick Start Fresh, Import from a local save (exact vents, capacitors, hull mods, S-mods, D-mods, weapons and fighter wings), or Clone Host. New Own Fleet guests start in Corvus unless Jangala's owner (the Hegemony in vanilla) is hostile to them; when it is hostile, they start at the home/capital market of the friendliest non-hostile faction, or the least unfriendly core market if every faction is hostile. Guest fleets persist per room across rejoins.
- **Strict parity (with Host-controlled `cosmeticMods`):** the Starsector version, Multiplayer version and enabled mod list must match, except for look-only mod IDs explicitly listed in the Host's `cosmeticMods` (empty by default; Guest lists never widen it, and `multiplayer` cannot be exempted). **Compare Mods** shows full real mod lists, marks Host-allowed entries, and lists the Host's allowed cosmetic mods when non-empty.
- **Reconnect and kick:** a dropped player can rejoin cleanly, and the Host can remove a player and block them from rejoining the session.

### Campaign map
- **Player fleets:** live position, heading, velocity, transponder, ship hulls, active abilities and activity labels for every player, with an always-visible map marker.
- **Shared NPC fleets and objects:** NPC fleets with their fitted ships, derelicts, debris fields, relays, caches, stations, dropped cargo pods, abandoned station storage, gates, megastructures and wormhole endpoints stay in step in the locations players are in.
- **Orbits and clock:** the campaign date and the orbits of planets, moons, jump points, stations and every other orbiting entity (including modded orbital stations) stay aligned for all players.
- **Region authority:** each star system and hyperspace area is run by one player, handed to another when that player is busy (in combat, a dialog or a menu), with a short hold so brief pauses do not flip it back and forth. NPC fleets stay visible during the change.
- **Hyperspace:** slipstreams, storms and jump points are shared.
- **Guest battles against shared NPC fleets:** results, battle XP, faction standing and post-battle debris are shared, and a battle lock stops two players fighting the same fleet.
- **Salvage lock:** only one player at a time can inspect the same salvage target.
- **Shared Radar:** teammates share sensor contacts, and a shared contact stays visible while any teammate still sees it.
- **Bombardment visuals:** other players in the system see the orbital bombardment effect when someone bombards a planet.
- **Ground raid visuals:** other players in the system see small flashes and hear quiet explosions on a colony when someone raids it.
- **Following:** Follow Partner, or right-click a teammate's fleet in open space, follows them with a light-gray dashed line and no "Laying in an intercept course" message. Following across systems and hyperspace uses the vanilla course.

### Economy, colonies & campaign progress
- **Markets:** live buying and selling of commodities, weapons, fighter wings, special items and ships updates shared stock, while each player's personal storage stays private.
- **Colonies:** founding, ownership, administrators, Free Port, industries, AI cores, special items, Story Point improvements, crises, and raid or bombardment disruptions stay aligned. Player colonies with orbital stations are preserved.
- **Player faction:** shared blueprints, doctrine, ship production and faction commission.
- **Factions:** shared player-to-faction reputation, and relations and wars between NPC factions.
- **Exploration & progress:** planet surveys, salvaged derelicts and scanned gates, comm relays, nav buoys, sensor arrays, cleared bounties, pirate bases and Luddic Path cells, and charted star systems.
- **Contacts & missions:** contacts, comm directory, hireable officers and administrators, bar events, and shared missions and bounties including stages, dialogue choices and quest items.
- **Shared time:** holding Shift asks for 2x speed and Space asks for a pause; the change happens once every player agrees, and any player can resume.

### Live combat
- **Live co-op battles:** join a teammate's battle as a human ally, including late, or after leaving, by clicking the teammate's fleet, the enemy fleet or the contested colony station.
- **PvP:** Real PvP battles with permanent results (within 900 units) and Simulated PvP battles that restore everything afterwards; on-screen Concede button; every game allows duels, and the challenged player must accept.
- **Fair deployment:** every player uses Starsector's own deployment picker showing only their own fleet, and mirrored teammate ships cost 0 DP.
- **Same battlefield:** every participant gets the same map size and Battle Objectives.
- **Battle sync:** ship position, hull, armor, flux, shields and facing, overloads, venting, ship systems, weapon fire, fighters, missiles and retreats are mirrored, and destroyed, disabled or retreated ships disappear for everyone at the same time.
- **3+ players** can fight in the same live battle.
- **Shuttle pod transfers** (Tab, then T) keep the local player in control of one of their own ships.
- **Campaign view of battles:** teammates fighting nearby show Starsector's own crossed-swords battle icon, which never changes the outcome of their fight.
- **Combat rules:** no combat pause or combat speed-up while linked.

### Player interaction & UI
- **Player trading:** a native trade screen with the partner's name, the trading partner's portrait in the top-left image box, and a live trade summary; both players confirm and goods and credits move together.
- **Ride in the Host's fleet** as a single ship (Partial — still in development and requires further testing, see Section 3).
- **Chat:** Enter opens chat, one Enter sends and closes it, and a scrollable history keeps joins, leaves, trades, quests and battle events.
- **Room host badge:** the [Host] badge in the Player List always marks the player hosting the room, and the Player Name column is wide enough for names and the badge.
- **Player List HUD** in the top-right with status, location, distance, credits, ships, colonies and ping, plus shared tactical map pings and distress beacons.
- **Optional LunaLib Mod Settings.**

---

## 2. Definitely Not Supported (Hard Limits or Deliberately Out of Scope)

- **Other mods officially supported:** only vanilla Starsector plus Multiplayer is officially supported. Other mods are best-effort only.
- **Mismatched mod lists:** players with different Starsector, Multiplayer or mod versions cannot join.
- **Combat pause or combat speed-up while linked:** disabled on purpose so every player fights in real time.
- **One player pausing or speeding up the campaign alone:** campaign speed-up and pause are shared and need everyone to agree.
- **Cross-platform Multiplayer Helper builds beyond Windows and Linux `x86_64`:** not bundled.
- **Dedicated servers or drop-in spectators:** not part of the design; every participant is a player running the game.
- **More than 8 players:** the Host setting goes up to 8.

---

## 3. Uncertain / Needs Testing or Research

- **Compatibility with overhaul and content mods** (for example Nexerelin, Industrial.Evolution, Ashes of the Domain): untested. Dynamic discovery gives other mods a better chance (orbits, cargo pods, storage, colony submarkets), but custom campaign scripts, factions and world generation may still cause differences.
- **Galatia tutorial start:** joining does not crash, but the tutorial is scripted per player, so each player should finish it (or pick a skip-tutorial start) before meeting up. Needs a live check of how the tutorial behaves in a shared session.
- **Shared mission edge cases:** the decided rules for tagged quest items, ordinary resources and dialogue choice authority (see `planned-shared-missions.md`) need broader live testing across many vanilla mission chains.
- **Four-player position drift:** a 4-player stress run (Scenario I) reported a teammate's fleet drifting about 397 units while that player had a dialog open. Needs a fresh 4-player re-run on `1.0.0` to confirm whether it still happens.
- **Long sessions and high latency over the internet:** most automated testing is on one machine; long online sessions between distant players need more real-world testing.
- **Ride in Host's Fleet:** Partial — still in development and requires further live testing.
- **Mac support:** the Multiplayer Helper is not built for macOS.

---

## 4. Known Limitations (Current Co-op Rules)

- Campaign speed-up (2x) and campaign pausing only happen when every linked player agrees.
- Combat pausing and combat speed changes are disabled while linked.
- Only vanilla Starsector plus Multiplayer is officially supported.
- Objects, stations and NPC fleets are shared for the star systems or hyperspace areas the players are currently in.
- Direct post-battle cargo loot stays with the player who fought; XP, faction standing and debris are shared.
- Real PvP challenges need both fleets in the same location and within 900 units.
- The Multiplayer Helper is a separate program because Starsector's built-in mod security stops mods from reading or copying save files or connecting players over the internet without port forwarding. Direct LAN works without it.
- The new-game tutorial (Galatia) should be finished by each player before meeting up.
- **Room host leaves:** when the player hosting the room quits, the other players are disconnected cleanly, their local NPC fleets are restored and they continue in single-player. The game shows that Multiplayer is waiting to reconnect and keeps retrying. The room host role does not move to another player.

---

## 5. Design Decisions

- **Host / Guest roles:** one Host runs the session and relays messages; other players are Guests. Responsibility for individual star systems can move between players while the session runs, but the room itself ends when its host leaves.
- **Shared Faction Reputation:** linked co-op players share player-to-faction standing, so patrols, markets and hostilities behave the same for everyone with Starsector's single player faction.
- **Vanilla-only official support with generic dynamic discovery:** the mod's own quality and stability come first; second to that, it discovers orbiting entities, cargo pods, storage and colony submarkets by behaviour instead of fixed vanilla lists, so other mods have a fighting chance.
- **`iroh` plus serverless Mainline DHT:** no central game server to host or pay for; encrypted peer-to-peer connections with public lobby discovery.
- **Strict mod-list parity:** everyone in a session runs the same Starsector version, Multiplayer version and enabled mods.
- **Vanilla look and feel:** mod features use Starsector's own screens and visuals where possible (native trade screen, native deployment picker, native battle icon, vanilla course lines).
- **Shared time by agreement:** no single player can pause or speed up the campaign for everyone.
- **Separate Multiplayer Helper:** required by the mod sandbox limits, and bundled with full source.

---

## 6. Sync Coverage % Tracker

An honest, item-counted total of how much of a shared multiplayer world is synced. Each row is one sync item. **Yes** = synced in that release, **Partial** = partly synced (counts as half), **No** = not synced. Percent = (Yes + half of Partial) / items.

How to read the columns:
- Columns are the major releases `0.2.1`, `0.3.0`, `0.4.0`, `0.5.0`, `0.6.0`, `0.7.0`, `0.8.0`, `0.9.0`, `0.10.0`, `0.10.1` and `1.0.0`. The `0.7.0` column is the `0.7.0` release itself, so features added in `0.7.1` to `0.7.6` (unified 3+ player sync, orbit and clock sync, native trade screen, per-region authority, shared missions, 3+ player battles, exact fleet import, Simulated PvP, strict mod parity) first appear as Yes in the `0.8.0` column.
- Version placement was checked against the git history, the README and HOOKS notes shipped in each release zip, and the network messages each release added.
- The item list is the full current scope of shared-world sync, which is why `0.5.0` sits well below 100%: live combat between players, more than two players, shared time, shared radar, contacts and much of the economy came later.
- `1.0.0` is not 100% because ground raid visual effects were not shown to other players in that release, and the room host role does not move to another player when the room host leaves.

### Star System

| # | Sync item | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 | 1.1.0 (in development) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | Partner fleet position, heading, velocity and transponder | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 2 | Partner fleet ship hulls and sprites | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 3 | Partner activity label (Paused, In Menu, In Combat) | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 4 | Partner always-visible map marker | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 5 | World-authority NPC fleets shown to other players | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 6 | Fitted ship variants of shown NPC fleets | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 7 | Guests can fight shown NPC fleets, with results applied | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 8 | Battle lock (one player per NPC fleet at a time) | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 9 | Derelict ships and other custom campaign objects | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 10 | Debris fields (shape, density and duration) | No | Partial | Partial | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 11 | Partner's active fleet abilities (Go Dark, Sustained Burn, Emergency Burn) | No | Yes | Yes | Yes | Partial | Partial | Yes | Yes | Yes | Yes | Yes | Yes |
| 12 | Orbital and market stations (presence, removal, faction ownership) | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 13 | Shared battle XP, faction standing and post-battle debris from Guest battles | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 14 | Guest mission and quest fleets shown to other players | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 15 | Planet, moon, jump-point and orbital-station orbits aligned | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 16 | Campaign clock / date aligned | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 17 | Every orbiting entity kept in step, including modded orbital stations (dynamic discovery) | No | No | No | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes |
| 18 | Comm relays, nav buoys and sensor arrays (build, claim, hack, destroy) | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 19 | Salvaged derelicts, caches and stations stay removed (no duplicate loot) | No | Partial | Partial | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes | Yes |
| 20 | Dropped cargo pods and abandoned station storage | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 21 | Gates and other megastructures, wormhole endpoints | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 22 | One player at a time inspecting a salvage target (salvage lock) | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 23 | Shared Radar (teammates' sensor contacts), held while any teammate sees them | No | No | No | No | No | No | No | Partial | Partial | Yes | Yes | Yes |
| 24 | Orbital bombardment visual effect shown to other players in the system | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 25 | Ground raid visual effect shown to other players in the system | No | No | No | No | No | No | No | No | No | No | No | Yes |
| 26 | NPC fleets stay visible across region authority changes | No | Partial | Partial | Partial | Partial | Partial | Partial | Partial | Partial | Yes | Yes | Yes |

**Star System: 0.2.1 = 5 / 26 (19%), 0.3.0 = 11.5 / 26 (44%), 0.4.0 = 14.5 / 26 (56%), 0.5.0 = 15 / 26 (58%), 0.6.0 = 14.5 / 26 (56%), 0.7.0 = 14.5 / 26 (56%), 0.8.0 = 19 / 26 (73%), 0.9.0 = 23.5 / 26 (90%), 0.10.0 = 23.5 / 26 (90%), 0.10.1 = 25 / 26 (96%), 1.0.0 = 25 / 26 (96%), 1.1.0 (in development) = 26 / 26 (100%)**

### Hyperspace

| # | Sync item | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | Partner fleet position, heading, velocity and transponder | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 2 | Partner fleet ship hulls | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 3 | Partner marker on the sector / hyperspace map | Yes | Yes | Yes | Partial | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 4 | World-authority NPC fleets shown in hyperspace | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 5 | Fitted ship variants of shown NPC fleets | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 6 | Guests can fight shown NPC fleets, with results applied | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 7 | Battle lock | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 8 | Derelict ships and other custom campaign objects | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 9 | Debris fields | No | Partial | Partial | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 10 | Partner's active fleet abilities | No | Yes | Yes | Yes | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 11 | Hyperspace slipstreams and hyperspace storms | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 12 | Jump points between hyperspace and star systems | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 13 | Star system <-> hyperspace transitions with no lingering ghost fleets | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 14 | Follow a partner across star systems and hyperspace | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 15 | Hyperspace region authority (visual-range bubbles) | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 16 | Charted star systems shared (system discovery) | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |

**Hyperspace: 0.2.1 = 5.5 / 16 (34%), 0.3.0 = 11 / 16 (69%), 0.4.0 = 11 / 16 (69%), 0.5.0 = 12.5 / 16 (78%), 0.6.0 = 13.5 / 16 (84%), 0.7.0 = 13.5 / 16 (84%), 0.8.0 = 15 / 16 (94%), 0.9.0 = 16 / 16 (100%), 0.10.0 = 16 / 16 (100%), 0.10.1 = 16 / 16 (100%), 1.0.0 = 16 / 16 (100%)**

### Tactical Combat

| # | Sync item | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | Real-time combat rules while linked (no combat pause or speed-up) | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 2 | Guests fight shown NPC fleets with normal vanilla combat | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 3 | Live co-op battle (partner joins as a human ally) | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 4 | Live player-vs-player battle | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 5 | Late join into a live battle in progress | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 6 | Mid-battle reinforcements arrive live | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 7 | Disconnect mid-battle hands ships back to local command | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 8 | Mirrored ships: position, hull, armor, flux, fighters and missiles | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 9 | Mirrored ships: weapon fire, engine flames, venting and destruction explosions | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 10 | 3+ players in the same live battle, shared DP budget and formation lanes | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 11 | Real vs Simulated PvP (Simulated restores everything afterwards) | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 12 | PvP Concede (on-screen button) | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 13 | PvP opponent ships mirrored with correct facing; no phantom reserve ships | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 14 | Shield facing, overload, ship systems, weapon-group fire and retreat mirrored | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 15 | Real PvP challenge only within 900 units | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 16 | PvE lobbies block PvP challenges (removed in 1.1.0) | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 17 | Every player uses the vanilla deployment picker with only their own fleet | No | No | No | No | No | No | No | No | Yes | Yes | Yes |
| 18 | Same battlefield size and Battle Objectives for every participant | No | No | No | No | No | No | No | No | Yes | Yes | Yes |
| 19 | Mirrored teammate and opponent ships deploy combat-ready with working AI | No | No | No | No | Partial | Partial | Partial | Partial | Yes | Yes | Yes |
| 20 | Native campaign skirmish icon while a teammate fights, without auto-resolve | No | No | No | No | No | No | No | No | Partial | Yes | Yes |
| 21 | Mirrored teammate ships cost 0 DP on the local side | No | No | No | No | No | No | No | No | No | Yes | Yes |
| 22 | Destroyed / disabled / retreated ships disappear for everyone; stale packets never revive them | No | No | No | No | Partial | Partial | Partial | Partial | Partial | Yes | Yes |
| 23 | Leave and rejoin a co-op battle, including contested colony stations | No | No | No | No | Partial | Partial | Partial | Partial | Partial | Yes | Yes |
| 24 | Shuttle pod ship transfer (Tab, T) keeps local control of an own ship | No | No | No | No | Partial | Partial | Partial | Partial | Partial | Yes | Yes |
| 25 | Shared-world updates (markets, colonies, missions) applied during battles | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |

**Tactical Combat: 0.2.1 = 1 / 25 (4%), 0.3.0 = 2 / 25 (8%), 0.4.0 = 2 / 25 (8%), 0.5.0 = 2 / 25 (8%), 0.6.0 = 10 / 25 (40%), 0.7.0 = 11 / 25 (44%), 0.8.0 = 17 / 25 (68%), 0.9.0 = 19 / 25 (76%), 0.10.0 = 22 / 25 (88%), 0.10.1 = 25 / 25 (100%), 1.0.0 = 25 / 25 (100%)**

### Economy, Colonies & Campaign

| # | Sync item | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | Market stock, prices and trade | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 2 | Live market transactions (commodities, weapons, fighters, special items, ships) | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 3 | Each player's personal storage kept private | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 4 | Colony founding, ownership, buildings and storage | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 5 | Industry construction, upgrades, AI cores, special items and Story Point improvements | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 6 | Colony administrators / governors and Free Port | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 7 | Colony crises and raid / bombardment disruptions | No | No | No | No | No | No | Partial | Yes | Yes | Yes | Yes |
| 8 | Planet-backed colonies with orbital stations preserved | No | No | Partial | Partial | Partial | Partial | Partial | Partial | Yes | Yes | Yes |
| 9 | Hireable administrators pool | No | No | No | No | No | No | No | No | Yes | Yes | Yes |
| 10 | Player faction blueprints, doctrine and ship production | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 11 | Faction commission | No | No | No | No | No | No | No | No | Yes | Yes | Yes |
| 12 | Shared player-to-faction reputation | No | No | Partial | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 13 | Hostility and posture of shown NPC fleets matches the authority | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 14 | Relations and wars between NPC factions | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 15 | Planet survey results and explored ruins | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 16 | Bounties, pirate bases and Luddic Path cells cleared for everyone | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 17 | Shared missions and bounties (Intel cards, markers, payouts) | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 18 | Shared mission stages, dialogue choices and quest items | No | No | No | No | No | No | Partial | Partial | Yes | Yes | Yes |
| 19 | Contacts, comm directory, hireable officers and bar events | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 20 | Shared campaign speed-up (2x) and shared pause by agreement | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 21 | Co-op bounty and salvage credit split | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 22 | Dynamic recognition of modded cargo pods, storage and colony submarkets | No | No | No | No | No | No | No | Partial | Partial | Yes | Yes |

**Economy, Colonies & Campaign: 0.2.1 = 0 / 22 (0%), 0.3.0 = 0 / 22 (0%), 0.4.0 = 1 / 22 (5%), 0.5.0 = 6.5 / 22 (30%), 0.6.0 = 6.5 / 22 (30%), 0.7.0 = 6.5 / 22 (30%), 0.8.0 = 11.5 / 22 (52%), 0.9.0 = 18.5 / 22 (84%), 0.10.0 = 21.5 / 22 (98%), 0.10.1 = 22 / 22 (100%), 1.0.0 = 22 / 22 (100%)**

### Networking, Lobbies & UI

| # | Sync item | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | Same-PC and Direct LAN connection | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 2 | Online play through the Multiplayer Helper (iroh, no port forwarding) | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 3 | Public lobby browsing (Mainline DHT) and 5-character room codes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 4 | Optional room password | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 5 | Host save transferred to joining players | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 6 | Joining player loads the shared save directly from the main menu | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 7 | In-game chat | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 8 | Chat: single Enter sends, scrollable history with multiplayer events | Partial | Partial | Partial | Partial | Partial | Partial | Partial | Yes | Yes | Yes | Yes |
| 9 | Mod-list comparison on connect | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 10 | Strict mod, game and Multiplayer version parity with mismatch window | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 11 | More than 2 players (default 4, configurable up to 8) | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 12 | Unified sync and relay for every Guest | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 13 | PvE / PvP lobby mode (removed in 1.1.0) | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes |
| 14 | Starting fleet choice (Fresh / Import / Clone) and fleet persistence | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 15 | Exact save-game fleet import (vents, capacitors, hull mods, S-mods, D-mods) | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 16 | Partner interaction menu (hail / chat, follow, trade) | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 17 | Trading credits, cargo and ships with another player | No | No | No | Partial | Partial | Partial | Yes | Yes | Yes | Yes | Yes |
| 18 | Native trade screen with partner name, portrait and live trade summary | No | No | No | No | No | No | Partial | Partial | Partial | Yes | Yes |
| 19 | Connection quality and ping indicator | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 20 | Top-right Player List HUD | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 21 | Optional LunaLib Mod Settings | No | No | No | No | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| 22 | World authority handoff while a player is busy (combat, dialog, menus) | No | No | No | No | No | No | Yes | Yes | Yes | Yes | Yes |
| 23 | Per-region authority with release debounce | No | No | No | No | No | No | Partial | Partial | Partial | Yes | Yes |
| 24 | Shared tactical map pings and distress beacons | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 25 | Ride in the host's fleet as a single ship | No | No | No | No | No | No | No | Yes | Yes | Yes | Partial |
| 26 | Seamless reconnect after a dropped connection | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 27 | Host can remove a player and block them from rejoining | No | No | No | No | No | No | No | Yes | Yes | Yes | Yes |
| 28 | Host migration when the host disconnects | No | No | No | No | No | No | No | No | Yes | Yes | No |
| 29 | Follow Partner and right-click follow without the vanilla intercept course | No | No | No | Partial | Partial | Partial | Partial | Partial | Partial | Yes | Yes |

**Networking, Lobbies & UI: 0.2.1 = 7.5 / 29 (26%), 0.3.0 = 7.5 / 29 (26%), 0.4.0 = 7.5 / 29 (26%), 0.5.0 = 12 / 29 (41%), 0.6.0 = 14 / 29 (48%), 0.7.0 = 16 / 29 (55%), 0.8.0 = 21 / 29 (72%), 0.9.0 = 26.5 / 29 (91%), 0.10.0 = 27.5 / 29 (95%), 0.10.1 = 29 / 29 (100%), 1.0.0 = 28 / 29 (97%)**

### Overall Summary

| Area | Items | 0.2.1 | 0.3.0 | 0.4.0 | 0.5.0 | 0.6.0 | 0.7.0 | 0.8.0 | 0.9.0 | 0.10.0 | 0.10.1 | 1.0.0 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Star System | 26 | 5 (19%) | 11.5 (44%) | 14.5 (56%) | 15 (58%) | 14.5 (56%) | 14.5 (56%) | 19 (73%) | 23.5 (90%) | 23.5 (90%) | 25 (96%) | 25 (96%) |
| Hyperspace | 16 | 5.5 (34%) | 11 (69%) | 11 (69%) | 12.5 (78%) | 13.5 (84%) | 13.5 (84%) | 15 (94%) | 16 (100%) | 16 (100%) | 16 (100%) | 16 (100%) |
| Tactical Combat | 25 | 1 (4%) | 2 (8%) | 2 (8%) | 2 (8%) | 10 (40%) | 11 (44%) | 17 (68%) | 19 (76%) | 22 (88%) | 25 (100%) | 25 (100%) |
| Economy, Colonies & Campaign | 22 | 0 (0%) | 0 (0%) | 1 (5%) | 6.5 (30%) | 6.5 (30%) | 6.5 (30%) | 11.5 (52%) | 18.5 (84%) | 21.5 (98%) | 22 (100%) | 22 (100%) |
| Networking, Lobbies & UI | 29 | 7.5 (26%) | 7.5 (26%) | 7.5 (26%) | 12 (41%) | 14 (48%) | 16 (55%) | 21 (72%) | 26.5 (91%) | 27.5 (95%) | 29 (100%) | 28 (97%) |
| **Overall** | **118** | **19 (16%)** | **32 (27%)** | **36 (31%)** | **48 (41%)** | **58.5 (50%)** | **61.5 (52%)** | **83.5 (71%)** | **103.5 (88%)** | **110.5 (94%)** | **117 (99%)** | **116 (98%)** |
