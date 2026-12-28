# Changelog

All notable changes to **Multiplayer** for Starsector 0.98.5a-RC10.

## 1.1.0

### New features

- **Live Read-Only Spectator Mode:** join any running session as a read-only spectator from the Join screen or fleet setup dialog to watch the Host's campaign, dialogues, and battles live without modifying fleets, cargo, markets, or missions. Spectators appear with a muted `Spectating` status in the Players panel.
- **Dynamic starter fleet presets:** joining players who start a fresh fleet can choose from starter fleet presets generated dynamically from their installed ships.
- **Scrollable Import from Save picker:** players with many saves can now scroll cleanly through their full save list when importing a fleet into a friend's Sector.
- **Paired helper-and-game launchers & per-window profiles:** added one-click launchers that start both the Multiplayer Helper and Starsector together (for up to four windows on one PC), with separate per-window profiles so extra windows do not overwrite each other's settings.
- **Crash Forensics & Debug Bundle timeline:** **Save Debug Bundle** now packs a rolling, secret-scrubbed timeline of recent session, screen, and battle events alongside logs and mod lists so bug reports can be diagnosed quickly.

### Battles & campaign

- **Directional armor & multi-module parity:** mirrored ships and multi-module capitals/stations now sync exact directional armor grids, weapon ammo, EMP disables, flux/venting, and fighter launch bays without smearing damage across the hull.
- **Cargo pod orbits:** dropped cargo pods orbit planets and stars smoothly under Host authority instead of jittering or drifting out of sync.
- **No more 1-HP combat husks:** fixed ships occasionally surviving at 1 HP on another player's screen at battle exit, and flushed final ship states cleanly when leaving combat early.
- **Mission & storyline isolation:** the Host leads storyline and Galatia Academy missions while Own-Fleet teammates follow read-only storyline Intel cards and run independent personal contracts without duplicate rewards.
- **Ride-Along captain lock:** Host and other human players' captains are now locked in the Ride-Along Fleet screen using Starsector's native unremovable captain lock, preventing accidental reassignment and live sync flicker loops while keeping full Host reassignment authority.
- **Players HUD & UI polish:** cleaner Supplies column spacing, wider Join password input, colored dialogue vote tags with Comm Directory mirroring, and smoother post-battle summaries.

### Storage & security

- **Consistent market stock:** every player now sees the same commodities, weapons, fighters and ships when opening a market or refit screen, and markets update for everyone after a trade. Personal storage at other factions' markets is kept private.

- **Organized runtime folders:** relocated logs, save backups, debug bundles, and saved guest fleets under `saves/common/Multiplayer/`.
- **Hardened local helper endpoints:** added Host-only and strict peer-ID validation to `/host/unblock` and full CSRF/path-traversal/secret-scrubbing checks on `/debug/bundle`.

### License

- Switched the entire mod (all Java and Rust code, assets, and APIs) to **GNU AGPLv3** (`AGPL-3.0-or-later`, Copyright (c) 2026 MakeTheFuture) with a **Section 7 Starsector Linking Exception** allowing linking with Starsector and allowing other Starsector mods to call `MultiplayerSyncAPI`.

## 1.0.0

The first public release of Multiplayer.

### Battles

- Ships destroyed in co-op battles explode and break apart into drifting hull fragments on every player's screen, just like in single-player.
- In PvP battles, ships can be targeted with R as usual, and computer-controlled ships keep fighting instead of sitting idle.

### Player List

- The [Host] badge always marks the player who is hosting the room.
- The Player Name column is wider, so names and the [Host] badge fit without being cut off.

### Player trade

- The Fleet (F) tab of a player trade shows the Current transaction summary with the Abort and Confirm (G) buttons, the same as the Cargo tab.

## 0.10.1

### Player trade

- Player trade uses Starsector's own non-colony transfer screen with the native **Confirm** and **Abort** buttons.
- Fixed trades losing items, and trades and PvP challenges now always go to the player you picked.
- The trade header shows your faction, the other side is labelled with your trading partner's name, and your partner's portrait and the live trade summary appear in the left panel.
- The trade confirmation is checked on both sides, and a trade that stalls after confirming times out safely instead of hanging.
- Fixed a crash when closing Player Trade; the Colony Info (M) button is hidden on the trade screen.

### PvP and battles

- Fixed the 1v1 PvP battle start, end and live sync, and added smooth movement for ships you see from the other player.
- PvP battles are mirrored correctly so each player sees their own fleet at the bottom, and turret aim is synced.
- Real PvP keeps ship losses and applies your own crew losses like a normal battle. Simulated PvP returns every ship, crew member and readiness point afterwards.
- **Concede** (on-screen button or Ctrl+Shift+X) ends a PvP battle.
- Your deployment points only count your own ships, destroyed ships disappear for everyone at the same time, and players who left or arrived late can rejoin a running co-op battle.
- Switching ships with Tab, then T works normally in shared battles, and you always keep control of one of your own ships.

### Campaign

- Other players' fleets move more smoothly using the sender's timing, and orbits and the shared clock are synced more steadily.
- When responsibility for a star system passes to another player, live fleets and objects stay on screen instead of blinking out.
- Planets, moons, stations and other orbiting objects, including orbital stations from other mods, stay in the same place for everyone.
- Star systems no longer flip back and forth between players when someone briefly pauses.
- A periodic check compares the shared world between players and reports differences in `starsector.log`.
- With 3 or more players, stand-in fleets no longer collide, names assigned by the Host are unique, riders appear in the Players list, and new Guests are placed sensibly.

### Following

- Follow lines show who follows whom for every player.
- Following works in chains across all players without loops, and convoys no longer drop the follow when they arrive.
- When the lead fleet turns Sustained Burn on or off, every fleet following in the chain matches it automatically.
- Right-click a teammate's fleet in open space to follow them.

### Player List and chat

- A colour-coded **Supplies** column shows each player's supplies and days left: green above 60 days, yellow from 30 to 60, orange from 15 to 30, red below 15.
- Compact **All**, **Chat** and **Activity** filter tabs in chat.
- Optional player colours in the Player List and chat (`colorCodePlayers`).
- Chat messages containing `%` display correctly instead of breaking the chat box.
- One press of Enter sends your message and closes the chat.

### Multiplayer Helper and diagnostics

- Helper launchers live in `helper/windows/` and `helper/linux/` with lowercase names, and the helper finds the Starsector install from those subfolders.
- `starsector.log` gets short, structured Multiplayer entries for key events, with optional extra detail via `verboseLogging`.
- Everyone must run the same Multiplayer version, and a clear message explains it when they don't.

## 0.10.0

- Rebuilt live co-op and PvP combat deployment and Battle Objectives, native campaign battle visual, colony-backed station protection and host migration.

## 0.9.0

- Direct save loading, live two-way player trading, Shared Radar, map pings and distress beacons, Ride in Host's Fleet, lobby ping and a fuller shared world.

## 0.8.0

- Shared markets, world progress and combat state without relying on fixed vanilla lists.

## 0.7.0 - 0.7.6

- Up to 4 players (configurable up to 8), responsibility for each star system shared between players, shared missions, deeper colony sync, battles with 3 or more players, Starsector's own trade screen, and strict mod list matching.

## 0.6.0

- Live co-op and PvP battles, top-right Player List, following across star systems, optional LunaLib.

## 0.5.0
