# Multiplayer: Starsector API Hooks

Every Starsector mod API class and method that **Multiplayer 2.0.0** actually calls, grouped by subsystem.
Verified against the public API of **Starsector 0.98.5a-RC10** (`starfarer.api.jar`) by compiling with JDK 17 (`--release 17`).
Use this list when porting to a future Starsector version: re-check each signature below.

This document describes 2.0.0 throughout. Players are called **Host** and **Guest**; the player currently running a
star system or hyperspace area is its **region authority**. For how these pieces fit together, see [ARCHITECTURE.md](ARCHITECTURE.md).

---

## 1. Campaign & Lifecycle

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.BaseModPlugin` | `onApplicationLoad()` | `MultiplayerModPlugin` | Loads settings once when the game starts and logs the chosen role. |
| `BaseModPlugin` | `onGameLoad(boolean newGame)` | `MultiplayerModPlugin` | Registers the co-op campaign loop and hotkeys every time a campaign is loaded, and removes any leftover partner fleet. Called for new games and loaded saves. |
| `BaseModPlugin` | `beforeGameSave()` | `MultiplayerModPlugin` | Removes the partner's stand-in fleet before the save is written, so it is never baked into a save file. |
| `BaseModPlugin` | `afterGameSave()` | `MultiplayerModPlugin` | Lets the stand-in fleet reappear on the next frame after saving. |
| `BaseModPlugin` | `onGameSaveFailed()` | `MultiplayerModPlugin` | Same as `afterGameSave()` if saving fails. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `addTransientScript(EveryFrameScript)` | `MultiplayerModPlugin` | Adds the co-op loop as a *transient* script, so it is not stored in saves and is re-added on every load. |
| `SectorAPI` | `removeTransientScriptsOfClass(Class)` | `MultiplayerModPlugin` | Avoids duplicate loops when a game is loaded again. |
| `SectorAPI` | `getListenerManager()` | `MultiplayerModPlugin` | Gets the listener manager for hotkeys. |
| `com.fs.starfarer.api.campaign.listeners.ListenerManagerAPI` | `addListener(Object, boolean isTransient)` | `MultiplayerModPlugin` | Registers the hotkey listener as transient (not saved). |
| `ListenerManagerAPI` | `removeListenerOfClass(Class<?>)` | `MultiplayerModPlugin` | Avoids duplicate hotkey listeners. |
| `com.fs.starfarer.api.EveryFrameScript` | `isDone()`, `runWhilePaused()`, `advance(float)` | `MultiplayerCampaignScript` | The campaign loop contract. `runWhilePaused()` returns `true`, so the link, heartbeat and partner fleet keep updating while paused or in menus. |
| `com.fs.starfarer.api.Global` | `getSector()`, `getSettings()`, `getFactory()`, `getLogger(Class)` | everywhere | Entry points to the game, settings, fleet factory and logging. |
| `BaseModPlugin` | `beforeGameSave()`, `afterGameSave()`, `onGameSaveFailed()`, `onGameLoad(boolean)` | `MultiplayerModPlugin`, `ControllerLifecycle` | Ordered save hygiene via `ControllerLifecycle`: remove mirrors and restore hidden NPCs before saving and on load. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `registerPlugin(CampaignPlugin)`, `unregisterPlugin(String)` | `MultiplayerCampaignPlugin.register` | Registers the transient click handler on every game load, replacing any earlier copy. |
| `com.fs.starfarer.api.campaign.BaseCampaignPlugin` | `getId()`, `isTransient()` (returns `true`), `pickInteractionDialogPlugin(SectorEntityToken)` | `MultiplayerCampaignPlugin` | Transient, so it is never written into saves. Returns the mirror dialog with `PickPriority.HIGHEST` when the target has `$multiplayerNpcMirror`. |
| `com.fs.starfarer.api.PluginPick` | `new PluginPick(plugin, PickPriority)` | `MultiplayerCampaignPlugin` | Picks the mirror dialog ahead of other dialog plugins. |
| `BaseCampaignPlugin` | `pickBattleCreationPlugin(SectorEntityToken)` | `MultiplayerCampaignPlugin` | Supplies `SyncedBattleCreationPlugin` so joining players receive identical map dimensions and Battle Objectives. |
| `BaseCampaignPlugin` | `pickBattleAutoresolverPlugin(BattleAPI)` | `MultiplayerCampaignPlugin` | Returns PluginPick(null, HIGHEST) for the visual-only campaign skirmish BattleAPI that shows a partner fighting on the campaign map (LiveCombatGame.isVisualSkirmishBattle). Battle.doAutoresolveRound returns immediately when no autoresolver is picked, so the native crossed-swords battle icon and flashes stay visible without auto-resolve damage ticks changing either fleet. Returns null for every other battle, so vanilla auto-resolve is untouched. |

### Local fleet state and status

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `SectorAPI` | `getPlayerFleet()` | `LocalFleetState`, `PartnerFleetController` | Reads the local player's fleet; also used as a spawn anchor. |
| `SectorAPI` | `isPaused()` | `LocalFleetState` | Status `Paused`; also read by the "keep running" check. |
| `CampaignFleetAPI` | `getLocation()`, `getVelocity()`, `getFacing()`, `isTransponderOn()`, `getCurrBurnLevel()`, `getName()`, `getContainingLocation()` | `LocalFleetState` | Local fleet position, motion, facing, transponder, burn level, name and location sent 10 times per second. |
| `CampaignFleetAPI` | `getFlagship()`, `getFleetData()` | `LocalFleetState` | Reads the local fleet's ships, flagship first, for the ship list (`FLEET_ROSTER`). |
| `com.fs.starfarer.api.campaign.FleetDataAPI` | `getMembersListCopy()` | `LocalFleetState`, `PartnerFleetController` | Lists the ships of the local fleet (to send) and of the stand-in (to replace). |
| `com.fs.starfarer.api.fleet.FleetMemberAPI` | `getHullSpec()` | `LocalFleetState` | Gets a ship's hull spec to find its base hull id. |
| `FleetMemberAPI` | `isFighterWing()` | `LocalFleetState` | Fighter wings are left out of the ship list. |
| `FleetMemberAPI` | `getHullId()` | `LocalFleetState`, `PartnerFleetController` | Used if the hull spec has no usable id, and for logging the stand-in's first ship. |
| `com.fs.starfarer.api.combat.ShipHullSpecAPI` | `getBaseHullId()` | `LocalFleetState` | Sends base hull ids, because refitted or auto-generated variants often have variant ids the partner's game does not have. |
| `ShipHullSpecAPI` | `getHullId()` | `LocalFleetState` | Used when `getBaseHullId()` is empty. |
| `com.fs.starfarer.api.campaign.LocationAPI` | `isHyperspace()`, `getId()` | `LocalFleetState`, `PartnerFleetController` | Location id; hyperspace is sent as `hyperspace`. |
| `SectorAPI` | `getCampaignUI()` | `LocalFleetState`, `MultiplayerCampaignScript` | UI state and messages. |
| `com.fs.starfarer.api.SettingsAPI` | `getCurrentState()` | `LocalFleetState`, `MultiplayerCampaignScript` | Returns `GameState.COMBAT` while a battle is on screen: status `In Combat`; also used so the "keep running" check never touches battles. |
| `com.fs.starfarer.api.GameState` | `COMBAT` | `LocalFleetState` | Compared with `getCurrentState()`. |
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `isShowingDialog()` | `LocalFleetState`, `MultiplayerCampaignScript` | Status `In Dialog`; also stops the "keep running" check while a dialog is open. |
| `CampaignUIAPI` | `isShowingMenu()` | `LocalFleetState`, `MultiplayerCampaignScript` | Status `In Menu` (or `Refitting`); also stops the "keep running" check while a menu is open. |
| `CampaignUIAPI` | `getCurrentCoreTab()` | `LocalFleetState` | `CoreUITabId.REFIT` means status `Refitting`. |
| `CampaignUIAPI` | `addMessage(String)` / `addMessage(String, Color)` | `MultiplayerCampaignScript` | Connection, disconnection and Mod List Mismatch notices in the campaign message feed. |
| `CampaignUIAPI` | `getMessageDisplay()` | `MultiplayerCampaignScript` | Gets the on-screen message area for the status line. |
| `com.fs.starfarer.api.campaign.MessageDisplayAPI` | `addMessage(String, Color)`, `removeMessage(String)` | `MultiplayerCampaignScript` | Shows and replaces the small "Multiplayer connection: ..." status line. |
| `com.fs.starfarer.api.util.Misc` | `getTextColor()`, `getHighlightColor()`, `getPositiveHighlightColor()`, `getNegativeHighlightColor()` | `MultiplayerCampaignScript` | Standard message colours. |
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `isShowingDialog()`, `getCurrentInteractionDialog()`, `getCurrentCoreTab()`, `isShowingMenu()` | `LocalFleetState`, `MultiplayerCampaignScript`, `MultiplayerHudPanel` | Full blocking-state audit for world authority handoff and HUD/toast visibility. |

### Shared campaign time

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `isShowingDialog()`, `getCurrentInteractionDialog()`, `getCurrentCoreTab()`, `isShowingMenu()` | `CampaignSpeedAndPauseController`, `LocalFleetState` | Runs the campaign at 2x and applies or lifts the shared pause when the fleet captains agree; riders and Spectators do not vote. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `setInFastAdvance(boolean)`, `isPaused()`, `setPaused(boolean)` | `CampaignSpeedAndPauseController` | Runs the campaign at 2x only while every player agrees, and applies or lifts the shared pause. |
| `SectorAPI` | `setPaused(boolean)` | `MultiplayerCampaignScript` | While linked and `keepUnpausedWhileLinked` is on, lifts a campaign pause caused by this window losing focus. Never while a dialog or menu is open, or during a battle. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `isPaused()`, `setPaused(false)` | `MultiplayerCampaignScript.keepRunningIfWanted` | While linked and `keepUnpausedWhileLinked` is on, a campaign pause that is not a shared pause (`CampaignSpeedAndPauseController.isSharedPaused()`) is lifted on the next frame, including a pause from Space. Shared pauses agreed by all players are kept. |
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `isShowingDialog()`, `isShowingMenu()` | `MultiplayerCampaignScript` | The pause is left alone while an interaction dialog or a menu / core UI screen (including the Escape menu) is open, so those screens still work normally. |
| `com.fs.starfarer.api.SettingsAPI` | `getCurrentState() == GameState.COMBAT` | `MultiplayerCampaignScript` | Battles are left to the combat plugin. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `isInFastAdvance()`, `setInFastAdvance(boolean)` | `CampaignSpeedAndPauseController` | Reads campaign speed and applies shared 2x or returns to normal speed. |

### Campaign clock and orbit sync

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.CampaignClockAPI` | `getTimestamp()`, `getCycle()`, `getMonth()`, `getDay()`, `set(int, int, int)`, `getCal()` | `OrbitAndClockSyncController` | Broadcasts and snaps the campaign date/clock from the Host to all guests. |
| `com.fs.starfarer.api.campaign.SectorEntityToken` / `PlanetAPI` / `JumpPointAPI` | `getOrbit()`, `getOrbitFocus()`, `getCircularOrbitAngle()`, `getCircularOrbitPeriod()`, `setCircularOrbitAngle(float)` | `OrbitAndClockSyncController` | Syncs planetary, jump-point, and orbital-station angles across occupied star systems. |
| `com.fs.starfarer.api.campaign.OrbitAPI` | `updateLocation()` | `OrbitAndClockSyncController` | Immediately updates entity world coordinates after snapping a drifted orbital angle. |
| `LocationAPI` | `getAllEntities(), getFleets(), getPlanets()` | `OrbitAndClockSyncController` | Dynamic orbit discovery: every orbiting entity in an occupied star system (planets, moons, jump points, orbital and derelict stations, relays, caches, debris, colony orbital station fleets, and modded orbital bodies) is found from that system's own entity and fleet lists instead of a fixed vanilla type list. Mobile fleets and player/partner stand-in fleets are skipped because fleet state syncs them. No full-sector scan; runs only on the ~1.5 s orbit sync cadence. |
| `OrbitAPI` | `getFocus(), getOrbitalPeriod(), getCurrAngle(), setCurrAngle(float)` | `OrbitAndClockSyncController` | Keeps every discovered orbiting entity at the same orbital angle on every player's map (snap threshold 0.5 degrees). Entities without a resolvable orbit, or with a zero orbital period, are skipped. |
| `MarketAPI` | `getStation(), market id` | `OrbitAndClockSyncController` | Colony orbital station fleets are keyed by their market id (market_station:<marketId>) because station fleet entity ids differ between games, so modded orbital stations such as Warion stations follow the same orbit on every client. |

### Guest starting fleet and Ride in Host's Fleet

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.FleetDataAPI` / `FactoryAPI` | `getMembersListCopy()`, `addFleetMember(...)`, `removeFleetMember(...)`, `createFleetMember(FleetMemberType, String)` | `PlayerGoods`, `GuestFleetController`, `WorldStateSyncController`, `MarketStockSync` | Applies Guest starting fleet setup/persistence, partner ship trades, and shared market ship snapshots and colony storage ship changes. |
| `com.fs.starfarer.api.campaign.FleetDataAPI` | `addFleetMember`, `removeFleetMember`, `getMembersListCopy()` | `RiderFleetController`, `SharedFleetMirrorController` | Manages riders' ships and mirrors the shared Host fleet; handles keeping or removing a rider's ship when the rider disconnects. |
| `Vanilla main-menu internals (public methods only)` | `title-screen save load entry points, reached through `java.lang.invoke.MethodHandles`` | `DirectSaveLoader` | Loads the Host's save received by the Multiplayer Helper straight from the main menu, without restarting Starsector. If direct loading is unavailable, the player can still use Continue or Load Game. |

## 2. Fleet & Entity Sync

### Partner stand-in fleets

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `SectorAPI` | `getHyperspace()`, `getStarSystems()` | `PartnerFleetController` | Finds the location the partner is in, and sweeps leftovers. |
| `com.fs.starfarer.api.FactoryAPI` | `createEmptyFleet(String factionId, String name, boolean inflated)` | `PartnerFleetController` | Creates the partner's stand-in fleet (player faction, inflated). |
| `com.fs.starfarer.api.impl.campaign.ids.Factions` | `PLAYER` | `PartnerFleetController` | The stand-in uses the player faction so it gets the player-blue fleet ring and minimap marker and is easy to spot. |
| `CampaignFleetAPI` | `getFleetData()` | `PartnerFleetController` | Access to the stand-in's ships. |
| `com.fs.starfarer.api.campaign.FleetDataAPI` | `addFleetMember(String variantId)` | `PartnerFleetController` | Adds one `hound_Standard` placeholder when the stand-in is spawned, before the partner's ship list arrives, and if no ship could be built. |
| `FleetDataAPI` | `addFleetMember(FleetMemberAPI)` | `PartnerFleetController` | Adds the copies of the partner's ships. |
| `FleetDataAPI` | `removeFleetMember(FleetMemberAPI)` | `PartnerFleetController` | Removes the old ships before the new ship list is added. |
| `FleetDataAPI` | `setSyncNeeded()` | `PartnerFleetController` | Marks the stand-in's fleet data for a refresh after its ships change. |
| `FleetDataAPI` | `syncIfNeeded()` | `PartnerFleetController` | Refreshes the stand-in's fleet data (fleet stats, flagship) after its ships change. |
| `CampaignFleetAPI` | `forceSync()` | `PartnerFleetController` | Forces the stand-in fleet to rebuild its stats and visuals so the ships show up on the map straight away. |
| `FleetDataAPI` | `getNumMembers()` | `PartnerFleetController` | Checks whether the stand-in has any ships, and for logging. |
| `FleetDataAPI` | `setFlagship(FleetMemberAPI)` | `PartnerFleetController` | Makes the partner's first ship (their flagship) the stand-in's flagship, so its sprite is the one drawn on the map. |
| `com.fs.starfarer.api.fleet.FleetMemberAPI` | `setFlagship(boolean)` | `PartnerFleetController` | Marks that ship as the flagship. |
| `CampaignFleetAPI` | `getStats()` | `PartnerFleetController` | Gets the stand-in's fleet stats. |
| `com.fs.starfarer.api.fleet.MutableFleetStatsAPI` | `getDetectedRangeMod()` | `PartnerFleetController` | Gets the detection-range bonus of the stand-in. |
| `com.fs.starfarer.api.combat.StatBonus` | `modifyFlat(String id, float value)` | `PartnerFleetController` | Adds detection range under the id `multiplayer_visible`, so the stand-in shows on radar and is not hidden by sensor range. `+100000` while `alwaysShowPartner` is on (re-applied every frame). |
| `com.fs.starfarer.api.combat.StatBonus` | `unmodify(String id)` | `PartnerFleetController` | While `alwaysShowPartner` is off, removes the `multiplayer_visible` bonus so the partner follows normal Starsector sensor range (including transponder on/off). |
| `com.fs.starfarer.api.campaign.SectorEntityToken` | `setDiscoverable(Boolean)` | `PartnerFleetController` | Called with `Boolean.FALSE` so the stand-in is never treated as an undiscovered contact. |
| `com.fs.starfarer.api.SettingsAPI` | `getHullSpec(String hullId)` | `PartnerFleetController` | Checks whether a hull from the partner's ship list exists in this game. A missing hull throws, which is caught and treated as "unknown". |
| `SettingsAPI` | `createEmptyVariant(String variantId, ShipHullSpecAPI hullSpec)` | `PartnerFleetController` | Builds a plain, unfitted variant of a known hull (`<hullId>_Hull`), so no variant ids need to match between games. |
| `com.fs.starfarer.api.FactoryAPI` | `createFleetMember(FleetMemberType, ShipVariantAPI)` | `PartnerFleetController` | Turns that empty variant into a ship for the stand-in. |
| `FactoryAPI` | `createFleetMember(FleetMemberType, String specId)` | `PartnerFleetController` | Builds the `hound_Standard` placeholder if the Hound hull spec cannot be found. |
| `com.fs.starfarer.api.fleet.FleetMemberType` | `SHIP` | `PartnerFleetController` | Member type for the ships above. |
| `CampaignFleetAPI` | `setNoFactionInName(boolean)` | `PartnerFleetController` | Shows the stand-in name without a faction prefix. |
| `CampaignFleetAPI` | `setName(String)`, `getName()` | `PartnerFleetController` | Dynamic name plus status tag, e.g. "<Player name>'s Fleet [In Combat]". |
| `CampaignFleetAPI` | `setDoNotAdvanceAI(Boolean)` | `PartnerFleetController` | Stops the stand-in's own AI from moving it. |
| `CampaignFleetAPI` | `setNoAutoDespawn(Boolean)` | `PartnerFleetController` | Keeps the stand-in from being removed automatically. |
| `CampaignFleetAPI` | `clearAssignments()` | `PartnerFleetController` | Removes any AI assignments. |
| `CampaignFleetAPI` | `setLocation(float, float)` | `PartnerFleetController` | Places the stand-in at the interpolated position every frame. |
| `CampaignFleetAPI` | `setVelocity(float, float)` | `PartnerFleetController` | Copies the partner's velocity so movement looks natural. |
| `CampaignFleetAPI` | `isAlive()`, `isDespawning()`, `isPlayerFleet()` | `PartnerFleetController` | Detects a removed stand-in and never touches the player's own fleet. |
| `com.fs.starfarer.api.campaign.SectorEntityToken` | `setFacing(float)`, `getFacing()` | `PartnerFleetController`, `LocalFleetState` | Facing, blended along the shortest turn. |
| `SectorEntityToken` | `isTransponderOn()`, `setTransponderOn(boolean)` | `PartnerFleetController`, `LocalFleetState` | Mirrors the partner's transponder. |
| `SectorEntityToken` | `getContainingLocation()`, `setContainingLocation(LocationAPI)` | `PartnerFleetController` | Moves the stand-in between systems and hyperspace. |
| `SectorEntityToken` | `getMemoryWithoutUpdate()` | `PartnerFleetController` | Sets flags without triggering memory expiry checks. |
| `com.fs.starfarer.api.campaign.rules.MemoryAPI` | `set(String, Object)`, `contains(String)` | `PartnerFleetController` | Marks the stand-in with `$cfai_ignoredByOtherFleets` and our own `$multiplayerPartnerFleet` marker. |
| `com.fs.starfarer.api.impl.campaign.ids.MemFlags` | `FLEET_IGNORED_BY_OTHER_FLEETS` | `PartnerFleetController` | NPC fleets ignore the stand-in (no chasing or attacking). |
| `LocationAPI` | `spawnFleet(SectorEntityToken anchor, float xOffset, float yOffset, CampaignFleetAPI)` | `PartnerFleetController` | Adds the stand-in to the partner's location. |
| `LocationAPI` | `addEntity(SectorEntityToken)` | `PartnerFleetController` | Used when the location has no anchor, and when moving between locations. |
| `LocationAPI` | `removeEntity(SectorEntityToken)` | `PartnerFleetController` | Removes the stand-in on disconnect, save or location change. |
| `LocationAPI` | `getFleets()`, `getPlanets()` | `PartnerFleetController` | Finds an anchor and sweeps leftovers. |
| `com.fs.starfarer.api.characters.AbilityPlugin` | `isOnCooldown()`, `setCooldownLeft(float)`, `activate()`, `deactivate()` | `PartnerFleetController` | Ensures mirrored campaign abilities fire reliably without stale cooldown rejection. |
| `com.fs.starfarer.api.fleet.FleetMemberViewAPI` | `getContrailColor()`, `getEngineGlowSizeMult()`, `getEngineHeightMult()`, `getEngineWidthMult()`, `getContrailWidthMult()` | `PartnerFleetController` | Drives visible Sustained Burn, Emergency Burn, and Go Dark thruster plumes and contrails on remote partner fleets. |

### Partner map markers, map pings and distress beacons

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin` | `extended by `PartnerIntelPlugin` | `PartnerIntelPlugin` | Base class for the partner's map marker. Intel entries are drawn by the game on both the Tab system map and the zoomed-out sector / hyperspace map, which is how one marker covers both. |
| `BaseIntelPlugin` | `getMapLocation(SectorMapAPI map)` | `PartnerIntelPlugin` | Returns the partner's stand-in fleet when it is on the map; otherwise, if the partner's location id is a star system, that system's `getCenter()` (or `getHyperspaceAnchor()` if it has no center); otherwise `null`. |
| `BaseIntelPlugin` | `getName()`, `getSmallDescriptionTitle()` | `PartnerIntelPlugin` | Marker name, e.g. "<Player name>'s Fleet (Paused)". |
| `BaseIntelPlugin` | `createSmallDescription(TooltipMakerAPI info, float width, float height)` | `PartnerIntelPlugin` | Short summary: partner name and role, status, and current star system or Hyperspace. |
| `BaseIntelPlugin` | `getIcon()` | `PartnerIntelPlugin` | Icon `Global.getSettings().getSpriteName("intel", "fleet_log")`. |
| `BaseIntelPlugin` | `isHidden()`, `shouldRemoveIntel()`, `endImmediately()` | `PartnerIntelPlugin` | Never hidden; removed once marked ended. |
| `com.fs.starfarer.api.ui.SectorMapAPI` | `parameter of `getMapLocation` / `getIntelTags` | `PartnerIntelPlugin` | The map being drawn (system map or sector map). |
| `com.fs.starfarer.api.ui.TooltipMakerAPI` | `addPara(String, float)` | `PartnerIntelPlugin` | Lines of the marker summary. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `getIntelManager()` | `PartnerFleetController`, `PartnerIntelPlugin` | Gets the intel manager. |
| `com.fs.starfarer.api.campaign.comm.IntelManagerAPI` | `addIntel(IntelInfoPlugin, boolean forceNoMessage)` | `PartnerFleetController` | Adds the single partner marker with no "new intel" message, while linked and `alwaysShowPartner` is on. |
| `IntelManagerAPI` | `removeIntel(IntelInfoPlugin)` | `PartnerIntelPlugin` | Removes the marker when `alwaysShowPartner` is turned off, on disconnect, before saving, and when sweeping leftovers. |
| `IntelManagerAPI` | `getIntel(Class)` | `PartnerIntelPlugin` | Finds every `PartnerIntelPlugin` (returns a `List`) for removal and the load-time sweep. |
| `IntelManagerAPI` | `hasIntel(IntelInfoPlugin)` | `PartnerFleetController` | Checks that the marker is still registered, so it is re-added after a save. |
| `com.fs.starfarer.api.SettingsAPI` | `getSpriteName(String category, String id)` | `PartnerIntelPlugin` | Looks up the built-in `intel` / `fleet_log` icon. |
| `com.fs.starfarer.api.campaign.StarSystemAPI` | `getCenter()`, `getHyperspaceAnchor()` | `PartnerIntelPlugin` | Fallback marker position when the stand-in fleet is not on the map. |
| `com.fs.starfarer.api.campaign.LocationAPI` | `getName()` | `PartnerIntelPlugin` | Star system name in the marker summary. |
| `com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin` | `isImportant`, `hasImportantButton`, `canTurnImportantOff`, `getIntelTags`, `getMapLocation` | `PartnerIntelPlugin` | Ensures the partner location marker is never filtered out on the Sector/Hyperspace map and points to the partner star system hyperspace anchor when in another area. |
| `com.fs.starfarer.api.campaign.comm.IntelManagerAPI` | `addIntel(IntelInfoPlugin, boolean)`, `removeIntel(IntelInfoPlugin)` | `MapPingController`, `MapPingIntelPlugin`, `PartnerIntelPlugin` | Displays pulsing tactical map pings, distress beacons, and per-player Sector Map system markers with Set Course and Dismiss actions. |

### NPC fleet mirroring

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `SectorAPI` | `getAllLocations()` | `NpcMirrorController` | Sweeps every location for mirrors and hidden local NPCs (hyperspace and star systems are added as well, in case a location is missing). |
| `SectorAPI` | `getHyperspace()`, `getStarSystems()`, `getPlayerFleet()` | `NpcMirrorController` | Location lists and the local player's location. |
| `LocationAPI` | `getFleets()`, `getId()`, `getName()`, `isHyperspace()` | `NpcMirrorController` | Scans NPC fleets; location id is sent in messages; name used in log summaries. |
| `LocationAPI` | `spawnFleet(anchor, 0, 0, fleet)`, `addEntity(fleet)`, `removeEntity(fleet)` | `NpcMirrorController` | Spawns mirrors; removes mirrors (mirrors have no route, so removing them is safe). Local NPCs are never removed. |
| `CampaignFleetAPI` | `getId()` | `NpcMirrorController` (region authority) | Stable fleet id used to match mirrors. |
| `CampaignFleetAPI` | `getName()`, `setName(String)`, `getFaction()`, `setFaction(String, boolean)` | `NpcMirrorController` (both sides) | Copies the NPC fleet's name and faction to its mirror. |
| `CampaignFleetAPI` | `isPlayerFleet()`, `isStationMode()`, `isAlive()`, `isDespawning()` | `NpcMirrorController` (both sides) | Filters: skip the player fleet and stations. |
| `CampaignFleetAPI` | `isInflated()`, `inflateIfNeeded()` | `NpcMirrorController` (region authority) | Far-away fleets can be stubs; fill in their ships before reading the roster. |
| `CampaignFleetAPI` | `getFlagship()`, `getFleetData()`; `FleetDataAPI.getMembersListCopy()`, `setFlagship`, `ensureHasFlagship` | `NpcMirrorController` (both sides) | Reads hulls and flagship index; builds mirror ships and sets the same flagship. |
| `FleetMemberAPI` | `getHullSpec()`, `getHullId()`, `isFighterWing()`; `ShipHullSpecAPI.getBaseHullId()` | `NpcMirrorController` (both sides) | Base hull ids, which also work when variant ids differ. |
| `CampaignFleetAPI` | `setHidden(Boolean)`, `isHidden()` | `NpcMirrorController` (receiving player) | Hides local NPC fleets while linked. The previous value is remembered and restored. |
| `CampaignFleetAPI` | `setDoNotAdvanceAI(Boolean)`, `isDoNotAdvanceAI()` | `NpcMirrorController` (receiving player) | Freezes hidden local NPCs and mirrors. Previous value remembered and restored. |
| `CampaignFleetAPI` | `setNoAutoDespawn(Boolean)`, `clearAssignments()`, `forceSync()` | `NpcMirrorController` (receiving player) | Keeps mirrors on the map and in sync. |
| `CampaignFleetAPI` | `setLocation`, `setFacing`, `setVelocity`, `getLocation()`, `getVelocity()`, `getFacing()`, `isTransponderOn()`, `setTransponderOn(boolean)` | `NpcMirrorController` (both sides) | Motion sync and smooth movement of mirrors. |
| `SectorEntityToken` | `getMemoryWithoutUpdate()`, `getContainingLocation()` | `NpcMirrorController` (both sides) | Memory flags and location checks. |
| `MemoryAPI` | `set`, `get`, `contains`, `unset` | `NpcMirrorController` (both sides) | Flags: `$multiplayerNpcMirror` (mirror, value = authority fleet id), `$multiplayerHiddenLocalNpc`, `$multiplayerHiddenLocalNpcPrevHidden`, `$multiplayerHiddenLocalNpcPrevNoAI`, `$multiplayerPartnerFleet`. |
| `MemFlags` | `STATION_FLEET` (`$stationFleet`), `STATION_BASE_FLEET` (`$stationBaseFleet`) | `NpcMirrorController` (both sides) | Stations are never shared or hidden. |
| `MemFlags` | `MEMORY_KEY_MISSION_IMPORTANT` (`$missionImportant`) | `NpcMirrorController` (receiving player) | A receiving player's own quest fleets are not hidden, so quests keep working. |
| `MemFlags` | `FLEET_IGNORED_BY_OTHER_FLEETS` | `NpcMirrorController` (receiving player), `PartnerFleetController` | NPC fleets ignore mirrored NPC fleets. The flag also stays on the partner stand-in fleet. |
| `FactoryAPI` | `createEmptyFleet(String factionId, String name, boolean)`, `createFleetMember(FleetMemberType, ShipVariantAPI)` | `NpcMirrorController` (receiving player) | Builds mirrors. |
| `SettingsAPI` | `getHullSpec`, `createEmptyVariant`, `getFactionSpec` | `NpcMirrorController` (receiving player) | Builds plain hulls; unknown hulls are skipped. An unknown faction uses Independent instead. |
| `com.fs.starfarer.api.impl.campaign.ids.MemFlags` | `MEMORY_KEY_MISSION_IMPORTANT`, `ENTITY_MISSION_IMPORTANT`, `STORY_CRITICAL`, `MEMORY_KEY_MAKE_HOSTILE`, `MEMORY_KEY_LOW_REP_IMPACT`, `MEMORY_KEY_NO_REP_IMPACT`, `FLEET_IGNORED_BY_OTHER_FLEETS` | `NpcMirrorController` | Generic detection of players' mission/quest fleets (no hardcoded quest IDs) and isolation of mirrored quest fleets on other players' maps. |
| `com.fs.starfarer.api.campaign.rules.MemoryAPI` | `getKeys()`, `get(String)`, `getExpire(String)`, `set(String, Object)`, `unset(String)`, `getBoolean(String)` | `NpcMirrorController`, `WorldStateSyncController` | Mirrors NPC fleet hostility/posture memory flags and synchronizes non-transient sector story/mission/bounty progression flags. |

### Stations, debris fields, space objects and salvage locks

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.econ.MarketAPI` | `isPlanetConditionMarketOnly()`, `isInEconomy()`, `getFactionId()`, `setFactionId(String)`, `getId()` | `CustomEntitySyncController` | Detects orbital/market stations, syncs station faction ownership, and restores market state cleanly on save/disconnect. |
| `com.fs.starfarer.api.campaign.econ.EconomyAPI` | `removeMarket(MarketAPI)`, `addMarket(MarketAPI, boolean)`, `getMarket(String)` | `CustomEntitySyncController` | Detaches and restores stashed local station markets on a receiving game, and removes station markets when the station is destroyed on the authority. |
| `com.fs.starfarer.api.campaign.SectorEntityToken` | `setMarket(MarketAPI)`, `setLocation(float, float)` | `CustomEntitySyncController`, `NpcBattleController` | Restores stashed station market links and positions post-battle debris fields. |
| `com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin` | `getParams`, `computeDetectionRange` | `CustomEntitySyncController` | Syncs exact debris band width, middle radius, piece sizes, density, source, sensor profile, and circular orbit around stars/planets. |
| `com.fs.starfarer.api.campaign.rules.MemoryAPI` | `megastructure and progress flags` | `SpaceEntitiesSyncController` | Shares gate, cryosleeper, and hypershunt progress. |
| `SectorEntityToken` | `getId(), getCustomEntityType()` | `OrbitAndClockSyncController, SpaceEntitiesSyncController` | Orbit keys for other entities: entity:<entityId> when the entity has an id, otherwise orbit:<type>:<focus>:<radius>:<name> from stable orbit traits. Cargo pods are recognised dynamically: the vanilla cargo_pods type, or any custom entity whose plugin is the vanilla cargo pods plugin or a subclass. |
| `SubmarketAPI / SubmarketPlugin` | `getPlugin(), getSpecId()` | `SpaceEntitiesSyncController, MarketEconomySyncController` | Abandoned-station storage is the vanilla storage submarket, otherwise the first submarket backed by the vanilla StoragePlugin (or a subclass). A newly colonized market gets the four vanilla colony submarkets plus any other registered submarket whose plugin is one of those vanilla colony submarket plugins or a subclass; military, player-trade and special submarkets are never added this way. |
| `ColonyPlayerHostileActListener` | `reportTacticalBombardmentFinished(...), reportSaturationBombardmentFinished(...)` | `SpaceEntitiesSyncController` | Transient listener that broadcasts `ENT_VFX` (kind=`bombard`) when the local player bombards a colony. The two legacy raid callbacks remain empty because ground raids use the single callback below. |
| `MarketCMD.BombardmentAnimation` | `new BombardmentAnimation(count, target), added as a script to the target's location` | `SpaceEntitiesSyncController` | Replays the native orbital bombardment animation on the target planet for other players in the system. |
| `GroundRaidObjectivesListener` | `reportRaidObjectivesAchieved(...)` | `GroundRaidVfxSync` | Transient listener that sends `ENT_VFX` (kind=`raid`) once when the local player completes a ground raid. |
| `SectorAPI`, `Misc` | `addTransientScript(...), Misc.addHitGlow(...)` | `GroundRaidVfxSync` | Shows a short, small raid effect with quiet native sounds to other players in the same star system; the effect is not saved. |
| `Interaction with non-fleet entities` | `ENT_LOCK message with a 2-second heartbeat` | `SpaceEntitiesSyncController` | Single-player salvage lock: while one player inspects a derelict, debris field, abandoned station or objective, other players are refused with "Another player is currently inspecting this.", shown once per attempt. |

### Hyperspace

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.LocationAPI` / `HyperspaceTerrainPlugin` / `JumpPointAPI` | `getTerrainCopy()`, `getJumpPoints()`, `getTiles()`, `setTile(...)`, `getPlugin()` | `HyperspaceSyncController` | Synchronizes hyperspace slipstreams, hyperspace storms, and jump point locations/destinations. |

### Shared Radar

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.SectorEntityToken` | `setDiscoverable(Boolean)`, `getVisibilityLevelToPlayerFleet()`, `getSensorStrengthMod()` | `SharedRadarController` | Mirrors teammate sensor strength, nearby contacts, and derelict/anomaly discoveries while Shared Radar is active. |
| `SectorEntityToken` | `setForceSensorFaderBrightness(float), detected range` | `SharedRadarController` | Shared Radar hold: a contact starts being shared only when a teammate sees it better than the local player, and once shown it stays shown while any teammate still reports it. Without this hold, the local detected-range boost made the game report the contact as fully visible on the next tick, so shared contacts flickered off. |

## 3. Tactical Combat

### Combat rules and combat-time sync

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin` | `init(CombatEngineAPI)`, `advance(float, List<InputEventAPI>)` | `CombatLockdownPlugin` | Per-battle plugin. Campaign scripts do not run during combat, so this plugin also keeps the Multiplayer connection and fleet updates alive in battle. |
| `data/scripts/plugins/MultiplayerCombatPlugin.java` | `extends `CombatLockdownPlugin` | mod data | Starsector automatically loads every `BaseEveryFrameCombatPlugin` in `data/scripts/plugins` at the start of each battle. |
| `com.fs.starfarer.api.combat.CombatEngineAPI` | `isInCampaign()` | `CombatLockdownPlugin` | Only applies rules to campaign battles, not missions or simulations. |
| `CombatEngineAPI` | `isPaused()`, `setPaused(boolean)` | `CombatLockdownPlugin` | Applies the shared battle pause in linked battles; also lifts other combat pauses while linked and lockdown is on. |
| `CombatEngineAPI` | `getTimeMult()` | `CombatLockdownPlugin` | Gets the combat speed multiplier. |
| `com.fs.starfarer.api.combat.MutableStat` | `getModifiedValue()`, `modifyMult(String, float)`, `unmodifyMult(String)`, `getMultStatMod(String)` | `CombatLockdownPlugin` | Applies 2x when every fighting participant agrees to speed up in co-op; otherwise holds combat speed at 1.0 under `multiplayer_speed_lock`. PvP speed-up is disabled. |
| `CombatEngineAPI` | `isCombatOver()` | `CombatLockdownPlugin` | Stops enforcing once the battle is over. |
| `CombatEngineAPI` | `getCombatUI()` | `CombatLockdownPlugin` | Shows the combat message. |
| `com.fs.starfarer.api.combat.CombatUIAPI` | `addMessage(int, Object...)` | `CombatLockdownPlugin` | Shows shared combat pause and speed-up notices. |
| `com.fs.starfarer.api.combat.CombatEngineAPI` | `isUIShowingDialog()` | `LiveCombatPlugin` | Leaves a combat pause alone while a combat dialog is open (deployment and similar screens), so the dialog is not disturbed. |
| `CombatEngineAPI` | `isPaused()`, `setPaused(boolean)` | `CombatLockdownPlugin` | Applies the shared battle pause in linked battles; otherwise controls local combat pauses while linked and `combatLockdown` is on. |
| `CombatEngineAPI` | `getTimeMult()` | `CombatLockdownPlugin` | Combat speed control. The engine multiplies frame time by `getTimeMult().getModifiedValue()` and then by the `combatSpeedMult` setting (1 by default in the base game). There is no separate API to turn off the player's speed-up, so the mod counters whatever `getTimeMult()` reports. |
| `com.fs.starfarer.api.combat.MutableStat` | `getModifiedValue()`, `modifyMult`, `unmodifyMult`, `getMultStatMod` | `CombatLockdownPlugin` | Applies 2x when every fighting participant agrees to speed up in co-op; otherwise holds combat speed at 1.0 under `multiplayer_speed_lock`. PvP speed-up is disabled. |
| `CombatEngineAPI` | `getCombatUI()`; `CombatUIAPI.addMessage(int, Object...)` | `CombatLockdownPlugin` | Shows combat pause and speed-up notices. |
| `CombatUIAPI` | `isShowingDeploymentDialog()` | `CombatLockdownPlugin` | Allows the initial deployment dialog; combat Space input is routed to the shared battle pause controls. |
| `com.fs.starfarer.api.combat.CombatEngineAPI` | `combat every-frame `advance` | `CombatLockdownPlugin` | Campaign scripts pause during combat, so shared-world sync (markets, colonies, faction, space objects, contacts, missions) is advanced from the combat plugin as well. |

### Battles against shared NPC fleets

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.FactionAPI` | `getRelationship(String)`, `adjustRelationship(String, float)` | `NpcBattleController` | Tracks the fighting player's standing change during a battle against a shared NPC fleet and applies it on the region authority. |
| `com.fs.starfarer.api.characters.MutableCharacterStatsAPI` | `getXP()`, `addXP(long)` | `NpcBattleController` | Tracks battle XP earned by the fighting player and awards shared battle XP on the region authority. |
| `com.fs.starfarer.api.util.Misc` | `addDebrisField(LocationAPI, DebrisFieldParams, Random)` | `NpcBattleController` | Spawns a salvageable post-battle debris field on the region authority at the battle site (shared with other players through `CustomEntitySyncController`). |

### Live co-op and PvP battles

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `startBattle`, `clearLaidInCourse`, `getUltimateCourseTarget`, `getNextStepForCourse` | `LiveCombatGame`, `FollowPartnerController` | Launches matching live co-op/PvP battles and handles native cross-system Follow Partner autopilot with left-mouse micro-corrections. |
| `com.fs.starfarer.api.combat.CombatEngineAPI` | `getShips`, `getFleetManager`, `isCombatOver`, `addPlugin`, `getPlayerShip` | `CombatLockdownPlugin`, `LiveCombatPlugin` | Runs live real-time ship state sync, mid-battle reinforcement deployment, and post-battle aftermath capture. |
| `com.fs.starfarer.api.combat.ShipAPI` | `getLocation`, `getFacing`, `getVelocity`, `setFacing`, `setAngularVelocity`, `setHitpoints`, `getFluxTracker`, `getShield`, `useSystem`, `setShipAI`, `resetDefaultAI` | `LiveCombatPlugin` | Smoothly applies partner-controlled ship state without fighting local AI, and hands ships back to local AI on disconnect. |
| `com.fs.starfarer.api.combat.CombatFleetManagerAPI` | `addToReserves`, `spawnFleetMember` | `MirrorShipSpawner` | Spawns partner ships and mid-battle reinforcements onto the battlefield. |
| `com.fs.starfarer.api.combat.WeaponAPI` / `ShipAPI` / `CombatEngineAPI` | `setForceFireOneFrame(boolean)`, `giveCommand(ShipCommand, Object, int)`, `spawnExplosion(...)`, `applyDamage(...)` | `MirrorShipWeaponsSync`, `MirrorShipGameAdapter` | Mirrors weapon fire, engine flames, venting VFX, and ship destruction explosions in live tactical combat. |
| `com.fs.starfarer.api.combat.CombatFleetManagerAPI` | `spawnFleetMember(FleetMemberAPI, Vector2f, float, float)` | `MirrorShipSpawner` | Spawns 3–8 player fleets in collision-free lateral formation lanes computed by `CombatProtocol.computeSpawnPosition`. |
| `ShipAIPlugin` | `RemoteMirrorShipAI` stub | `LiveCombatPlugin` | Replaces `setShipAI(null)` on mirrored ships so Starsector never renders the disconnected red lightning bolt icon. |
| `CustomPanelAPI` | `ModMismatchDialog`, `ConcedeButtonPlugin` | `ModMismatchDialog`, `LiveCombatPlugin` | Native scaled UI overlays for the alphabetical Host-vs-Client Mod List Mismatch window and the PvP Concede button, which attaches to the tactical map when it is open and to the combat screen otherwise. |
| `com.fs.starfarer.api.combat.ShieldAPI` | `getFacing()`, `forceFacing(float)` | `LiveCombatPlugin` | Mirrors exact omni/directional shield facing angles on remote ships in real time. |
| `com.fs.starfarer.api.combat.FluxTrackerAPI` | `isOverloaded()`, `beginOverloadWithTotalBaseDuration(float)`, `stopOverload()`, `stopVenting()` | `MirrorShipConditionSync` | Synchronizes overload and venting visual/gameplay states accurately on mirrored combat ships. |
| `com.fs.starfarer.api.combat.ShipSystemAPI` | `deactivate()` | `MirrorShipConditionSync` | Cleanly deactivates toggleable ship systems on mirrored ships when turned off remotely. |
| `com.fs.starfarer.api.combat.ShipAPI` | `setRetreating(boolean, boolean)`, `getWeaponGroupsCopy()` | `LiveCombatPlugin` | Mirrors ship retreat commands and active weapon-group firing cues on remote combat ships. |
| `CombatFleetManagerAPI` | `setSuppressDeploymentMessages(boolean)` | `LiveCombatPlugin` | Prevents duplicate deployment message spam when spawning synchronized mirror ships. |
| `ShipAPI` | `setControlsLocked(boolean)`, `setCurrentCR(float)`, `setCRAtDeployment(float)` | `MirrorShipSpawner`, `MirrorShipGameAdapter` | Ensures mirrored ships deploy combat-ready without triggering vanilla's mothballed/controls-locked overlay. |
| `FactoryAPI / BattleAPI` | `createBattle(CampaignFleetAPI, CampaignFleetAPI), isDone()` | `LiveCombatGame` | The native skirmish visual is created only while the partner is actually in live combat (never while they are only in an encounter dialog), and the partner stand-in is anchored beside the enemy or colony station so the battle icon never drifts away. |
| `FleetMemberAPI / MutableShipStatsAPI` | `getStats().getDynamic().getMod("deployment_points_mod").modifyMult("mp_partner_dp_zero", 0f), setFlagship(false), updateStats()` | `MirrorShipSpawner`, `LiveCombatPlugin` | Mirrored teammate ships on the local player's side are never the local flagship and cost 0 local deployment points, so each player's deployment picker shows only their own DP budget while teammates deploy their own ships from theirs. |
| `CombatEngineAPI` | `getShips(), setPlayerShipExternal(ShipAPI), applyDamage(...)` | `LiveCombatPlugin` | Keeps the local player in control of one of their own ships after command transfers or losses, stays out of the way of the deployment dialog and vanilla Tab -> click ship -> X shuttle pod transfers, and applies the terminal destroyed/disabled/retreated state of a remote ship that vanished from the battlefield so destroyed ships disappear on every client. |
| `ShipAPI` | `isShuttlePod(), getParentStation(), isHulk(), isRetreating(), setControlsLocked(boolean)` | `LiveCombatPlugin` | Shuttle pod transfer protection and terminal ship-state detection. |
| `CombatEngine` / `CombatState` / deployment dialog (`fdd`) | `setShowDeploymentDialog(boolean)`, `CombatState.fdd`, `dismiss(int)` (MethodHandle via `GameClassMetadata`) | `ClaimVictorySync`, `LiveCombatPlugin` | Suppresses and natively dismisses the vanilla ship-deployment modal for read-only Spectators without adding hardcoded obfuscated class names. |

## 4. Economy, Colonies & Trade

### Markets, colonies, factions and progress

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.CargoAPI` / `CargoStackAPI` / `SpecialItemData` | `getCredits()`, `getStacksCopy()`, `getQuantity(...)`, `addItems(...)`, `removeItems(...)`, `clear()`, `getMothballedShips()` | `PlayerGoods`, `PartnerTradeController`, `WorldStateSyncController` | Transfers credits, cargo items, special items, and ships during partner trading and keeps submarket/colony storage stock aligned. |
| `com.fs.starfarer.api.campaign.FactionAPI` / `SectorAPI` | `getAllFactions()`, `getFaction(String)`, `getRelationship(String)`, `setRelationship(String, float)` | `FactionRepSyncController` | Shares player-to-faction reputation snapshots and two-way standing deltas across all factions. |
| `com.fs.starfarer.api.campaign.PlanetAPI` / `MarketAPI` | `getPlanets()`, `getMarket()`, `getSurveyLevel()`, `setSurveyLevel(SurveyLevel)` | `WorldStateSyncController` | Two-way planet survey sharing (higher survey level wins). |
| `com.fs.starfarer.api.campaign.econ.EconomyAPI` / `MarketAPI` / `SubmarketAPI` / `Industry` | `getMarketsCopy()`, `getMarket(String)`, `getMarkets(LocationAPI)`, `setFactionId`, `setPlayerOwned`, `setSize`, `getStability()`, `getTariff()`, `getIndustries()`, `addIndustry`, `removeIndustry`, `reapplyIndustries()`, `setAICoreId`, `setSpecialItem`, `setImproved`, `setDisrupted`, `getSubmarketsCopy()`, `getSubmarket(String)` | `WorldStateSyncController` | Synchronizes market ownership, size, stability, tariffs, colony industries/buildings/AI cores/special items, and submarket & colony storage stock. |
| `com.fs.starfarer.api.campaign.comm.IntelManagerAPI` / `IntelInfoPlugin` | `getIntel()`, `getIntelTags(SectorMapAPI)`, `removeIntel(IntelInfoPlugin)` | `WorldStateSyncController` | Synchronizes completion/removal of shared system bounties, person bounties, and mission intel. |
| `com.fs.starfarer.api.campaign.econ.MarketAPI` | `setName`, `setPlanetConditionMarketOnly`, `isFreePort`/`setFreePort`, `isImmigrationIncentivesOn`/`setImmigrationIncentivesOn`, `getIncentiveCredits`/`setIncentiveCredits`, `getPopulation()`/`setWeight`, `getAccessibilityMod()`, `getAdmin()`/`setAdmin` | `WorldStateSyncController` | Synchronizes player colony founding, custom names, free port, immigration incentives, population growth, accessibility, and colony administrators without duplicating characters. |
| `com.fs.starfarer.api.campaign.econ.EconomyAPI` | `addMarket(MarketAPI, boolean)`, `forceStockpileUpdate(MarketAPI)` | `WorldStateSyncController` | Registers newly founded colonies on peer clients and refreshes colony stockpiles after validated stock deltas. |
| `com.fs.starfarer.api.campaign.econ.Industry` | `startUpgrading()`, `cancelUpgrade()`, `finishBuildingOrUpgrading()`, `setAICoreId`, `setSpecialItem`, `setImproved`, `setDisrupted` | `WorldStateSyncController` | Synchronizes industry construction, upgrades, cancellations, AI cores, SpecialItemData, Story Point improvements, and disruptions generically. |
| `com.fs.starfarer.api.impl.campaign.intel.events.BaseEventIntel` | `getProgress()`, `setProgress(int)`, `getMaxProgress()`, `getLastActiveStage(boolean)` | `WorldStateSyncController` | Synchronizes active colony crisis progress generically across linked players. |
| `com.fs.starfarer.api.campaign.listeners.ColonyInteractionListener` | `reportPlayerOpenedMarketAndCargoUpdated(MarketAPI)`, `reportPlayerMarketTransaction(PlayerMarketTransaction)`, `reportPlayerClosedMarket(MarketAPI)` | `MarketEconomySyncController`, `PlayerTradeSubmarketPlugin` | Transient listener requesting Host market stock after the trade screen updates cargo, capturing player market buys/sells (`MKT_TX`), and sending immediate colony edits on market close (`MKT_COLONY`). |
| `com.fs.starfarer.api.campaign.listeners.SubmarketUpdateListener` | `reportSubmarketCargoAndShipsUpdated(SubmarketAPI)` | `MarketEconomySyncController` | Called after vanilla updates each submarket for trade, fleet and refit screens. Guests restore the last Host snapshot and request current stock; the Host publishes changed stock. |
| `com.fs.starfarer.api.campaign.PlayerMarketTransaction` | `getMarket()`, `getSubmarket()`, `getBought()`, `getSold()`, `getShipsBought()`, `getShipsSold()` | `MarketEconomySyncController` | Extracts exact commodity, weapon, fighter wing, special item, and ship deltas from every shared-submarket transaction. |
| `com.fs.starfarer.api.campaign.CargoStackAPI` | `getWeaponSpecIfWeapon()`, `getFighterWingSpecIfWing()`, `getSpecialDataIfSpecial()`, `getCommodityId()` | `MarketEconomySyncController` | Generically inspects bought/sold cargo stacks without hardcoding item IDs. |
| `com.fs.starfarer.api.campaign.econ.MarketAPI` | `setPlanetConditionMarketOnly(boolean)`, `isInEconomy()`, `setFreePort(boolean)`, `setPlayerOwned(boolean)`, `setAdmin(PersonAPI)`, `getSurveyLevel()`, `setSurveyLevel(SurveyLevel)` | `MarketEconomySyncController`, `WorldProgressSyncController` | Syncs colony founding, decivilization, ownership, Free Port, governor, and monotonic planet survey upgrades. |
| `com.fs.starfarer.api.util.Misc` | `setFullySurveyed(MarketAPI, TextPanelAPI, boolean)`, `setSalvageSpecial(SectorEntityToken, Object)` | `WorldProgressSyncController` | Applies shared full planet surveys cleanly and clears remote salvage specials after a peer salvages a derelict/cache. |
| `com.fs.starfarer.api.impl.campaign.ids.Tags` | `COMM_RELAY`, `NAV_BUOY`, `SENSOR_ARRAY`, `OBJECTIVE`, `MAKESHIFT`, `GATE`, `SALVAGEABLE`, `DEBRIS_FIELD` | `WorldProgressSyncController` | Generically identifies relays, buoys, sensor arrays, salvageable entities, and gates across Vanilla and modded star systems. |
| `com.fs.starfarer.api.campaign.rules.MemoryAPI` | `getKeys()`, `get(String)`, `getExpire(String)`, `set(String, Object)`, `unset(String)` | `WorldProgressSyncController` | Syncs filtered sector & faction progression flags, `$ruinsExplored`, `$salvaged`, `$explored`, `$gateScanned`, `$hacked`, and `$jammed`. |
| `com.fs.starfarer.api.campaign.econ.SubmarketAPI` | `getCargoNullOk()` | `MarketEconomySyncController.applyMarketTx` | Tells whether a submarket's stock was ever created. `updateCargoPrePlayerInteraction()` is called only in that case, because on stocked markets it re-runs restocking and would change stock on top of a remote trade. |
| Vanilla market trade transfer handler com.fs.starfarer.campaign.ui.trade.F (internal, public methods only) | `getBought()`, `getSold()`, `getPickedUpStack()`, `transactionExists()`, `getOrigStackSource()`, `getManifestTwo()`, plus `getSubmarketTradedWith()` and `getManifestOne()` (also on `CargoTransferHandlerAPI`) | `VanillaScreenRefreshBridge.getStagedMarketTrade`, `MarketStockSync` | Reads, without changing it, the unconfirmed transaction on an open vanilla Market Trade screen: staged buys, staged sells, and an item held on the cursor. `getOrigStackSource()` compared with `getManifestOne()` / `getManifestTwo()` tells whether the cursor item came from the market. Market stock sync leaves these staged amounts out of synchronized stock, so they are not counted twice or lost before Confirm or Abort. The methods are reached through `java.lang.invoke.MethodHandles` (sandbox-safe, no obfuscated fields). If the trade screen or a method cannot be read, no staged adjustment is applied. |
| `SubmarketAPI` / `SubmarketPlugin` / `BaseSubmarketPlugin` | `getMarket()`, `getCargoNullOk()`, `getCargo()`, `isFreeTransfer()`, `updateCargoPrePlayerInteraction()`, `getSinceLastCargoUpdate()`, `setSinceLastCargoUpdate()`, `getSinceSWUpdate()`, `setSinceSWUpdate()` | `MarketStockSync` | The Host runs vanilla restocking when a guest requests a market and sends complete stock snapshots. Guests copy the Host's restock timers. Storage and free-transfer submarkets are excluded. |
| `com.fs.starfarer.api.campaign.comm.CommDirectoryAPI` | `directory entries` | `ContactsAndWorldManagersController`, `SharedMissionController` | Keeps station contacts and mission contacts aligned. |
| `com.fs.starfarer.api.campaign.StarSystemAPI` | `setEnteredByPlayer(boolean)`, planet `MarketAPI.setSurveyLevel` | `WorldStateSyncController` | Shares charted star systems, planet survey levels, and conserved co-op bounty/salvage credit splits. |

### Shared missions and bounties

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel` | `isAccepted()`, `isCompleted()`, `isFailed()`, `isAbandoned()`, `isCancelled()`, `getDuration()`, `getElapsedDays()`, `endMission()` | `SharedMissionController` | Detects locally owned accepted missions/bounties, tracks progress/expiry, and completes a vanilla mission cleanly when another player finishes an objective in another region. |
| `com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin` | `createIntelInfo(...)`, `createSmallDescription(...)`, `getIntelTags(...)`, `getMapLocation(...)`, `getFactionForUIColors()` | `SharedMissionIntelPlugin` | Renders peer-side mirrored Intel cards and map markers for shared missions and bounties (removed before save so they never bake into saves). |
| `com.fs.starfarer.api.campaign.comm.IntelManagerAPI` | `getIntel()`, `addIntel(IntelInfoPlugin, boolean)`, `hasIntel(IntelInfoPlugin)`, `removeIntel(IntelInfoPlugin)` | `SharedMissionController`, `SharedMissionIntelPlugin` | Scans active missions/bounties generically (no hardcoded vanilla IDs) and manages mirrored peer Intel entries cleanly across save/load/disconnect. |

| com.fs.starfarer.campaign.rules.Rules, Starsector 0.98.5a-RC10 rule and expression classes | Rule list, runScript(...), expression command class | StoryMissionCommands, StoryMissionGuard | Inserts a check before Own-Fleet guest dialogue rules that begin or accept missions, filters mission-hub offers, discovers modded abilities granted by dialogue, and restores the original rule scripts when the session ends. |
| com.fs.starfarer.api.impl.campaign.GateEntityPlugin | GATES_ACTIVE, PLAYER_CAN_USE_GATES, CAN_SCAN_GATES, GATE_DATA | SpaceEntitiesSyncController, StoryUnlockSync | Shares the Host's Gate access and scanned destinations. |

### Player trading

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.VisualPanelAPI` | `showCore(CoreUITabId, SectorEntityToken, CoreUITradeMode, CoreInteractionListener)` | `NativeTradeSession` | Opens Starsector's native Cargo / Fleet Market UI against a partner stand-in fleet. |
| `com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin` | `isFreeTransfer()`, `getTariff()`, `isParticipatesInEconomy()`, `showInCargoScreen()`, `showInFleetScreen()`, `isIllegalOnSubmarket(...)`, `getOnClickAction(CoreUIAPI)` | `PlayerTradeSubmarketPlugin` | Free-transfer, zero-tariff, non-economy submarket for native player trading. |
| `com.fs.starfarer.api.campaign.FactoryAPI` / `MarketAPI` | `createMarket(String, String, int)`, `addSubmarket(String)`, `getSubmarket(String)`, `SectorEntityToken.setMarket(MarketAPI)` | `NativeTradeSession` | Temporary non-economy trade market (never registered with `EconomyAPI`) with defensive cleanup. |
| `com.fs.starfarer.api.campaign.SubmarketPlugin` | `transient player trade submarket` | `NativeTradeSession`, `PlayerTradeSubmarketPlugin` | Hosts the native two-way player trade screen for commodities, weapons, fighter wings, credits, and ships. |
| `ShipVariantAPI` | `setNumFluxVents(int)`, `setNumFluxCapacitors(int)`, `addMod(String)`, `addPermaMod(String, boolean)`, `getSMods()`, `getSModdedBuiltIns()` | `PlayerGoods` | Restores exact flux vents, flux capacitors, regular hull mods, S-mods, and D-mods on save-game fleet import and live trade/combat ship sync. |
| `InteractionDialogAPI / VisualPanelAPI` | `showCore(CoreUITabId.CARGO, ...), showPersonInfo(PersonAPI, boolean)` | `NativeTradeSession` | The Trade screen's temporary market always uses the player faction (the header never shows "Neutral"), is fully surveyed and hidden, and the partner portrait is shown again after showCore builds the screen. The partner's side of the screen is labelled with the partner's name (for example "Rin's Trade Offer"). |
| Vanilla trade screen com.fs.starfarer.campaign.ui.E (internal, public method only) | `getFlavorText() (returns a TextPanelAPI)` | `NativeTradeSession` | The Trade screen fills its own left panel with vanilla port flavor text from the TradePanelFlavorText rules when it lays itself out (after showCore, and again on tab switches or resizes). NativeTradeSession finds the screen by walking the current screen panel and reaches its public getFlavorText() through java.lang.invoke.MethodHandles (sandbox-safe, no obfuscated fields) to keep the partner portrait and live trade summary in that panel. If the panel cannot be found, nothing is changed. |
| `TextPanelAPI` | `clear(), addSkillPanel(PersonAPI, boolean), addPara(String, Color)` | `NativeTradeSession` | Writes the live trade summary (both offers and confirmation state) into the Trade screen's left panel. |

## 5. UI, HUD, Chat & Following

### Main menu window, hotkeys, HUD and chat

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.InteractionDialogPlugin` | `init`, `optionSelected`, `optionMousedOver`, `advance`, `backFromEngagement`, `getContext`, `getMemoryMap` | `PartnerInteractionDialogPlugin`, `GuestFleetSetupDialogPlugin` | Clicking the partner's fleet opens Hail/Chat, Follow Partner, and Trade; first join opens the Guest fleet setup choice. |
| `com.fs.starfarer.api.campaign.listeners.CampaignInputListener` | `getListenerInputPriority()`, `processCampaignInputPreCore(List)`, `processCampaignInputPreFleetControl(List)`, `processCampaignInputPostCore(List)` | `MultiplayerHotkeyListener` | Enter opens chat; right-clicking a teammate's fleet follows them; shared Space/Shift time controls and rider input guards. |
| `com.fs.starfarer.api.input.InputEventAPI` | `isConsumed()`, `consume()`, `isKeyboardEvent()`, `isKeyDownEvent()`, `isRepeat()`, `isCtrlDown()`, `isShiftDown()`, `getEventValue()` | `MultiplayerHotkeyListener` | Handles campaign chat, following, shared time controls, and rider input guards. |
| `org.lwjgl.input.Keyboard` | `KEY_SPACE`, `KEY_LSHIFT`, `KEY_RSHIFT` | `MultiplayerHotkeyListener` | Key codes (`lwjgl.jar`). Used for shared time controls. |
| `com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin` (in `data/scripts/plugins`) | `advance(float, List<InputEventAPI>)` | `CombatLockdownPlugin` | Classes in `data/scripts/plugins` also run on the title screen. Each frame it calls `MultiplayerMenuUI.tick()`, which shows the **Multiplayer** button only while `Global.getCurrentState() == GameState.TITLE`. |
| `com.fs.starfarer.api.Global` | `getCurrentState()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Tells the title screen, campaign and combat apart. |
| `com.fs.starfarer.api.SettingsAPI` | `getScreenPanel()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | The screen's top-level panel, where the Multiplayer button, its window and the chat bar are added. |
| `SettingsAPI` | `createCustom(float, float, CustomUIPanelPlugin)` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Creates the button panel, the Multiplayer window and the chat bar. |
| `SettingsAPI` | `createTextField(String, String)` | `MultiplayerMenuShared`, `MultiplayerChatUI` | Text fields for Host Address, Port, Room Password and chat. |
| `SettingsAPI` | `getScreenWidth()`, `getScreenHeight()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Centres the window and chat bar in UI units, so placement follows UI scaling. |
| `com.fs.starfarer.api.ui.UIPanelAPI` | `addComponent`, `removeComponent`, `bringComponentToTop`, `getChildrenCopy2`, `clearChildren` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Adds, removes and keeps on top; detects when the screen panel was replaced. |
| `com.fs.starfarer.api.ui.CustomPanelAPI` | `createUIElement`, `addUIElement`, `getPosition()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Builds the contents and positions panels (`inBL`, `inTL`). |
| `com.fs.starfarer.api.ui.TooltipMakerAPI` | `addSectionHeading`, `addPara`, `addButton`, `addCustom`, `setButtonFontDefault`, `getPrev()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Labels, buttons and embedded text fields. |
| `com.fs.starfarer.api.ui.ButtonAPI` | `setText`, `setShortcut` | `MultiplayerMenuUI` | Updates the Role button text; no keyboard shortcut on the menu button. |
| `com.fs.starfarer.api.ui.TextFieldAPI` | `getText`, `setMaxChars`, `grabFocus`, `getPosition()` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Reads typed values, limits length, focuses the chat field. |
| `com.fs.starfarer.api.ui.LabelAPI` | `setText`, `setColor` | `MultiplayerHudPanel`, `MpUiPrimitives` | Updates player labels and colors in the Players panel and shared UI controls. |
| `com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin` | `buttonPressed(Object)`, `processInput(List)`, `advance(float)` | `MultiplayerMenuUI`, `MultiplayerChatUI` | Button clicks, Escape / Enter handling. |
| `com.fs.starfarer.api.input.InputEventAPI` | `isKeyboardEvent`, `isKeyDownEvent`, `getEventValue`, `isCtrlDown`, `isShiftDown`, `isRepeat`, `isConsumed`, `consume` | `MultiplayerChatUI`, `MultiplayerMenuUI`, `CombatLockdownPlugin` | Plain Enter (in open campaign flight) opens chat; Escape and Enter in the windows. |
| `com.fs.starfarer.api.campaign.listeners.CampaignInputListener` | `processCampaignInputPreCore` | `MultiplayerHotkeyListener` | Plain Enter on the campaign map. |
| `BaseEveryFrameCombatPlugin` | `processInputPreCoreControls(float, List<InputEventAPI>)` | `CombatLockdownPlugin` | Forwards combat input to an already open chat bar (plain Enter does not open chat in combat). |
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `addMessage(String, Color)` | `MultiplayerCampaignScript` | Shows chat lines in the campaign message area. |
| `com.fs.starfarer.api.combat.CombatUIAPI` | `addMessage(int, Object...)` | `CombatLockdownPlugin` | Shows chat lines in the battle messages. |
| `com.fs.starfarer.api.combat.ViewportAPI` | `convertWorldXtoScreenX`, `convertWorldYtoScreenY` | `FollowLinesRenderer` | Draws the subtle translucent light-gray dashed tether line in campaign flight without creating save-polluting entities. |
| `lunalib.lunaSettings.LunaSettings` *(strictly optional)* | `getBoolean(String, String)` | `LunaSettingsBridge` (guarded by `isModEnabled("lunalib")`) | Optional LunaLib Mod Settings via `data/config/LunaSettings.csv`; never loaded on pure vanilla Starsector and not listed in `mod_info.json` dependencies. |
| `org.lwjgl.input.Keyboard` | `key events` | `MultiplayerChatUI`, `MultiplayerHotkeyListener` | Rebindable chat hotkey and keyboard capture while chat is open. |
| `CampaignInputListener / InputEventAPI` | `processCampaignInputPreCore(List<InputEventAPI>), isRMBDownEvent(), getX(), getY(), consume()` | `MultiplayerHotkeyListener` | Open-space right-click follow: in open campaign flight, a right-click over a partner stand-in fleet is consumed and starts the mod's own follow steering (no vanilla "Laying in an intercept course" message). Right-clicks anywhere else are left untouched, so vanilla right-click free-look keeps working. |
| `org.lwjgl.input.Keyboard` | `Enter key events` | `MultiplayerChatUI` | Starsector's text field consumes the first Enter key-down, so chat handles Enter on release; one Enter press sends the message and closes the chat bar, guarded against being handled twice. |

### Partner interaction and following

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.campaign.InteractionDialogPlugin` | `init`, `optionSelected`, `optionMousedOver`, `advance`, `backFromEngagement`, `getContext`, `getMemoryMap` | `NpcMirrorDialogPlugin` | Shows the short note and a single **Leave** option instead of a fleet encounter. |
| `com.fs.starfarer.api.campaign.InteractionDialogAPI` | `getTextPanel()`, `getOptionPanel()`, `setOptionOnEscape`, `dismiss()` | `NpcMirrorDialogPlugin` | Text, the Leave option, Escape = Leave, closing. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `layInCourseFor`, `getViewport`, `getPlayerStats` | `FollowPartnerController`, `MultiplayerHudPanel` | Routes cross-system Follow Partner, converts world coordinates to screen coordinates for the dashed tether line, and awards post-battle XP. |
| `com.fs.starfarer.api.campaign.CampaignUIAPI` | `getCurrentCourseTarget()`, `getUltimateCourseTarget()`, `getCurrentInteractionDialog()` | `FollowPartnerController` | Detects a vanilla right-click Lay in Course on a partner fleet and notices the partner menu that vanilla opens on arrival. |
| `com.fs.starfarer.api.campaign.SectorAPI` | `layInCourseFor(SectorEntityToken)` | `FollowPartnerController`, `PartnerInteractionDialogPlugin` | Lays in the standard vanilla course (gray dashed line) for cross-system follow, re-lays it after an arrival menu is closed, and routes toward a Real PvP target that is out of range. |
| `com.fs.starfarer.api.campaign.InteractionDialogAPI` | `dismiss()`, `getPlugin()`, `getInteractionTarget()` | `FollowPartnerController` | Closes the partner menu vanilla opens when a course follower catches up, unless the player clicked it open. |
| `org.lwjgl.input.Mouse` | `isButtonDown(0)` | `FollowPartnerController` | Tells a player's own left-click on the partner apart from the automatic arrival menu. |

## 6. Networking & Sandbox

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `com.fs.starfarer.api.SettingsAPI` | `loadJSON(String filename, String modId)` | `MultiplayerConfig` | Reads `data/config/multiplayer_defaults.json` from the mod folder. |
| `SettingsAPI` | `fileExistsInCommon(String)` | `MultiplayerConfig` | Checks for the player's settings file in `saves/common`. |
| `SettingsAPI` | `readJSONFromCommon(String, boolean putInWriteCache)` | `MultiplayerConfig` | Reads `saves/common/multiplayer_config.json` (and optional `multiplayer_config_<user>.json`) without `java.io.File`. Called with `false`. |
| `SettingsAPI` | `writeTextFileToCommon(String, String)` | `MultiplayerConfig` | Creates a starter `multiplayer_config.json` on first launch. |
| `SettingsAPI` | `getModManager()` | `MultiplayerSession` | Gets the mod manager for the mod-list check. |
| `SettingsAPI` | `getGameVersion()` | `MultiplayerSession` | Sends and compares the Starsector version in the greeting. |
| `com.fs.starfarer.api.ModManagerAPI` | `getEnabledModsCopy()` | `MultiplayerSession` | Lists enabled mods (with versions) to exchange in the greeting. |
| `com.fs.starfarer.api.ModSpecAPI` | `getId()`, `getVersion()` | `MultiplayerSession` | Builds `id@version` entries for the mod list. |
| `org.json.JSONObject` / `JSONArray` | `optString`, `optInt`, `optBoolean`, `optJSONArray`, `optString(int, String)` | `MultiplayerConfig` | Reads settings values with defaults (bundled `json.jar`, comments allowed by the game's parser). |
| `com.fs.starfarer.api.campaign.SectorAPI` | `getSeedString()` | `MultiplayerSession` | Sent as `"seed"` in `HELLO` and `HELLO_ACK` (empty if unavailable). If both seeds are known and differ, both players see a warning; the link stays open. |
| `SettingsAPI` | `writeTextFileToCommon(String, String)`, `readJSONFromCommon`, `fileExistsInCommon` | `MultiplayerConfig.saveMenuSettings` | Saves the Multiplayer window values to `multiplayer_config.json` (or the per-user file if it exists), keeping other saved settings. |


Networking itself uses plain Java (`java.net.ServerSocket`, `java.net.Socket`, `java.io` streams, `java.util.concurrent` queues) on daemon background threads, plus the local connection to the Multiplayer Helper. Starsector's script sandbox (`ScriptClassLoader`) blocks `java.io.File`, `java.nio.file` and reflection, but not `java.net`. The build checks both the sources and the compiled bytecode for blocked references, and the bytecode check also rejects `java.io.ByteArrayOutputStream` (the outgoing buffer is built from a plain `byte[]` instead), `javax.script` and `java.util.prefs`. Ordinary Class parameters such as `Global.getLogger(Class)` and `removeTransientScriptsOfClass(Class)` appear in the bytecode as `Ljava/lang/Class;` and are allowed. Access to vanilla internals also covers native dialogs, the Ride-Along Comm Directory, shared screens, Spectator controls and shared battle endings; see Section 8.

Config notes:
- The common folder (`saves/common`) is shared by every copy of the game in the same install, so copies started by the same Windows user read the same `multiplayer_config.json`. Each window therefore keeps its own Host/Join choice in memory; the default role `auto` lets the first game host and later games join.
- `multiplayer_config_<user>.json` only helps if the copies run under different OS user names.
- The mod ships `data/config/settings.json` with `"idleWhileWindowNotVisible": false`, so an unfocused window keeps running at full speed.

Save hygiene summary: the campaign loop, hotkey listener, campaign plugin and sync listeners are transient; the session lives in a static object (never saved); partner stand-in fleets, NPC mirrors, hidden local NPCs, partner map markers, shared mission intel and temporary trade markets are removed or restored in `beforeGameSave()`, and leftovers are swept in `onGameLoad()`.

## 7. Ride-Along, Spectators and 2.0 Battle Controls

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| `InteractionDialogAPI` | `showFleetMemberPickerDialog(...)`, `getTextPanel()`, `getOptionPanel()`, `dismiss()` | `RiderHostApprovalDialogPlugin` | Host approves a rider and assigns or accepts ships through the native fleet picker. |
| `SectorAPI / CampaignFleetAPI / FleetDataAPI` | `getPlayerFleet()`, `getFleetData()`, `getCargo()`, `addFleetMember(...)`, `removeFleetMember(...)` | `SharedFleetMirrorController` | Mirrors the Host's shared fleet and cargo to riders and applies edits from the player holding the edit lock. |
| `FactoryAPI / PersonAPI / FleetMemberAPI` | `createPerson()`, `setCaptain(...)`, `getCaptain()`, `setSkillLevel(...)` | `RiderOfficerController` | Creates and assigns rider captains and shares their combat skills. |
| `CampaignInputListener / InputEventAPI` | `consume()` | `RiderInputGuards` | Consumes rider input for campaign actions reserved for the Host. |
| `InteractionDialogAPI / ButtonAPI` | `getTextPanel()`, `getOptionPanel()`, `getOptionButtonMap()`, `setOptionText(...)` | `HostDialogMirrorBridge` | Reads the Host's native dialog and writes rider vote tags onto its options. |
| `InteractionDialogAPI / TextPanelAPI / VisualPanelAPI` | `addPara(...)`, `setOptionText(...)`, `showPersonInfo(...)`, `showCore(...)` | `RiderMirroredDialogPlugin` | Displays the Host's dialogs to riders and Spectators and exposes native option choices for rider votes. |
| `InteractionDialogAPI / CommDirectoryAPI` | `showCommDirectoryDialog(...)`, `getCommDirectory()`, `getEntriesCopy()` | `RiderNativeCommDirectory` | Opens the native Comm Directory for riders and reads the shared contact list. |
| `SettingsAPI / UIPanelAPI` | `getScreenScaleMult()`, `addComponent(...)`, `removeComponent(...)` | `RiderNativeCommDirectory` | Scales mouse coordinates for contact-card hit testing and attaches or removes vote badges. |
| `CustomUIPanelPlugin` | `CommDirectoryPortraitBadgePlugin` | `CommDirectoryPortraitBadgePlugin` | Renders vote badges on native Comm Directory contact cards. |
| `ButtonAPI / UIComponentAPI` | `setEnabled(boolean)`, `getChildrenCopy2()`, `getText()` | `SpectatorReadOnlyGuard` | Walks native UI and disables controls that would let a Spectator change the game. |
| `SectorAPI / CampaignUIAPI` | `isPaused()`, `setPaused(...)`, `cmdSaveAndExit(...)` | `RiderHostDisconnectController` | Pauses once when the Host disconnects and saves before returning to the main menu only if releasing the rider fleet fails. |
| `ShipAPI / ArmorGridAPI` | `getArmorGrid()`, `setArmorValue(...)` | `MirrorShipConditionSync` | Synchronizes damage in individual armor cells. |
| `WeaponAPI` | `getAmmo()`, `setAmmo(...)` | `MirrorShipWeaponsSync` | Synchronizes weapon ammunition on mirrored ships. |
| `org.json.JSONObject` | `optJSONArray("cosmeticMods")` | `MultiplayerConfig` | Reads the Host's list of look-only mods that may differ between players. |
| `ModManagerAPI` | `isModEnabled(String)` | `MultiplayerSyncAPI` | Checks that a modder sync channel's namespace belongs to an enabled mod. |

## 8. Vanilla Internal Access

These components reach vanilla internals beyond the public mod API. Re-check them whenever the Starsector version changes.

| Class | Method / signature | Used in | Why |
|---|---|---|---|
| Vanilla internals | `playerFPHullDamageToEnemies` | `BattleContributionHelper` | Restore teammate fleets' contribution to vanilla battle loot. |
| Vanilla internals | `advance` | `CampaignSpeedAndPauseController` | Coordinate campaign speed-up and shared pause. |
| Vanilla internals | `setShowDeploymentDialog` | `ClaimVictorySync` | End a synchronized co-op battle when the battle authority claims victory, and suppress/dismiss the vanilla fleet deployment dialog for read-only Spectators. |
| Vanilla internals | `getScript`, `getCommandClass`, `getCommandParams` | `DialogueRuleDiscovery` | Discover and adapt the live vanilla dialogue rule engine. |
| Vanilla internals | `goToState` | `DirectSaveLoader` | Load saves and locate native main-menu actions using sandbox-safe MethodHandles. |
| Vanilla internals | `updateAllButtonStatus` | `FleetScreenButtonGuard` | Disable Mothball and Scuttle on rider Fleet-screen rows for human-piloted ships. |
| Vanilla internals | `getCampaignHelp` | `FleetWarningPopupController` | Track native fleet warning and accident popups for Ride-Along pause votes. |
| Vanilla internals | `MethodHandles` | `GameClassMetadata` | Read game class metadata and bind sandbox-safe accessors for other hooks. |
| Vanilla internals | `isCommDirectory` | `GameDiscovery` | Discover game classes and members whose names differ between Windows and Linux. |
| Vanilla internals | `getSavedOptions`, `getSavedOptionList`, `getOptionButtonMap` | `HostDialogMirrorBridge` | Mirror Host dialogue text and options, including confirmation and story-point option data. |
| Vanilla internals | `setWidth` | `HumanPortraitBadgeController` | Register runtime portrait textures to display human captain badges in native screens. |
| Vanilla internals | `getFlavorText` | `NativeTradeSession` | Synchronize two-way player trading inside native Cargo and Market screens. |
| Vanilla internals | `pingType` | `RiderFleetController` | Read native campaign ping data while synchronizing Ride-Along fleets. |
| Vanilla internals | `getSaveDirName` | `RollingExitBackupController` | Write and restore rolling local backup saves when a guest session ends. |
| Vanilla internals | `getChildrenCopy` | `SpectatorReadOnlyGuard` | Walk native UI trees and disable mutating controls for spectators. |
| Vanilla internals | `getButtonPanel` | `VanillaScreenRefreshBridge` | Refresh and inspect native screens, dialogue options, and Comm Directory popups. |
| Vanilla internals | `isInFullRetreat` | `LiveCombatPlugin` | Synchronize the native full-retreat state during live combat. |
| Vanilla internals | `dismiss(int)` | `RiderNativeCommDirectory` | Close the Rider's native Comm Directory when the Host closes its popup. |
| Vanilla internals | `GameDiscovery.isCommDirectory`, `GameDiscovery.isCommGrid` via `VanillaScreenRefreshBridge` | `RiderNativeCommDirectory` | Discover the Rider's native Comm Directory and contact cards through GameDiscovery.isCommDirectory and isCommGrid. |
| Vanilla internals | `VanillaScreenRefreshBridge.getButtonPanel` | `RiderNativeCommDirectory` | Attach existing vote badge overlays to the Rider's native contact cards. |
| Vanilla internals | `getPosition()`, `getScreenScaleMult()`, `Mouse.isButtonDown(...)` | `RiderNativeCommDirectory` | Observe Rider contact clicks by hit-testing native cards and send DIALOG_SUGGEST. |
| Vanilla internals | Dialogue rules discovered by `DialogueRuleDiscovery` | `StoryMissionCommands` | Install checks into the vanilla dialogue rule engine, which has no public API for listing rules. |
| Vanilla internals | `getChildrenCopy2` | `MultiplayerMenuUI` | Walk the native main-menu component tree to attach the Multiplayer button and menu. |
