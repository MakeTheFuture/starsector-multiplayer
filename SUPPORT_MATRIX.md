# Multiplayer: Support Matrix (2.0.0)

Here's what you can and can't do in Multiplayer 2.0.0 for Starsector 0.98.5a-RC10. The **Host** runs the game, and everyone else joins as a **Guest**.

## Supported & working

### Joining and playing together
- **Getting together:** play online without port forwarding using the Multiplayer Helper on Windows or Linux (64-bit), or connect directly on your local network. Play with up to 4 players by default, or up to 8 if the Host allows it.
- **Finding a game:** browse public lobbies or join with a room code. A padlock shows which games need a password, and you can see your ping before joining.
- **Choosing how to play:** fly your own fleet, ride along with the Host, or watch as a Spectator, all in the same game. Start fresh with a starter fleet, bring a fleet from your own save, or copy the Host's fleet.
- **Ride-Along:** ask to join the Host's fleet as a co-pilot. Once the Host approves, share the fleet, cargo and credits, refit ships, and fight together. Vote together on dialog choices, Comm Directory included.
- **Spectator Mode (early preview):** join a running game and watch the Host's campaign, conversations and battles live.
- **Disconnects and returning:** guests can rejoin, and their fleets are kept for that room. If the Host's connection drops, the game waits 30 seconds for the Host to come back. The Host can also remove a player and block them from rejoining.

### A shared Sector
- **Exploring together:** see your friends' fleets, follow them across the Sector, share radar contacts, and send map pings or distress calls.
- **One living world:** share NPC fleets, hyperspace, stations, salvage sites, surveys and other discoveries, all on the same campaign date.
- **Trade and colonies:** everyone sees the same market stock, while your storage at other factions' markets stays private. Colonies, factions and faction standings stay in step, and you can trade goods or ships directly with other players.
- **Stories and missions:** the Host leads the story. Players with their own fleets can follow its progress and take their own contracts.
- **Chat and player list:** chat with your crew and see where everyone is and what they're doing.

### Battles
- **Co-op battles:** jump into a friend's battle and fight side by side, with ships and damage shown the same way for everyone.
- **Battle controls:** pause, speed up and claim victory together in co-op battles. When the enemy is in full retreat, any player in the battle can use **Claim Victory** to end it for everyone.
- **PvP:** challenge a nearby player to a real battle or a simulation that restores everything afterwards. The other player has to accept, and either of you can concede.

### Extras
- **Helper launch scripts:** start the helper and game together, with support for several game windows on one PC.
- **Mod support:** other mods can choose to share their own state between players. This is off by default.
- **Optional settings and bug reports:** use LunaLib for mod settings if you have it, and save a debug bundle to help report problems.

## Not supported

- **Other mods:** only Starsector with Multiplayer is officially supported. Other mods may work, but we can't guarantee it.
- **Different versions or mods:** everyone needs the same Starsector version, Multiplayer version and enabled mods. The only exception is look-only mods that the Host explicitly allows to differ.
- **Online play on other systems:** the Multiplayer Helper isn't included for macOS or other platforms.
- **Dedicated servers:** every game is hosted by a player.
- **More than 8 players:** 8 is the maximum.
- **PvP while someone is riding along:** PvP is unavailable if either fleet has a co-pilot aboard.
- **Another player becoming Host:** if the Host leaves for good, hosting doesn't move to someone else.

## Known limitations

- **Switching roles:** you choose how to play when you join. To leave the Host's fleet and fly your own, save before leaving, then rejoin as Own Fleet and import a fleet.
- **Ride-Along roles:** only the Host steers the fleet, uses fleet abilities, visits places on the map, and handles recovery and salvage after battles. One player at a time can edit the shared fleet.
- **Spectators:** Spectator Mode is an early preview. Spectators can only watch and can't trade, vote or change the game.
- **Campaign time:** the Host and players with their own fleets pause or speed up the campaign together. Co-pilots and Spectators follow along.
- **Battle time:** in co-op battles, any participant can pause or resume, and everyone in the battle needs to hold Shift to speed up. In PvP, both players must agree to pause or resume, and speed-up is off.
- **Distances and one-at-a-time actions:** a real PvP challenge needs both fleets close together. Fleets, stations and other objects are shared in the areas players are currently in, and only one player at a time can salvage the same target.
- **Rewards:** shared co-op loot is divided between separate fleets; co-pilots already share the Host's loot. The Host receives storyline credit rewards, and unique story items and ships stay with one player.
- **Host leaves:** if the Host doesn't return to the same session within 30 seconds, guests go back to single-player and can keep playing or save.
- **Helper and lobbies:** online play needs the Multiplayer Helper. Every hosted game appears in the public lobby list, so set a password if you want to limit who joins. New games can take up to a minute to appear.
- **Tutorial:** finish the Galatia tutorial, or choose a start that skips it, before meeting up.
- **Upgrading:** we recommend that Hosts start a new game with each new version of Multiplayer. Back up important saves if you want to keep an existing campaign.

## Uncertain / needs testing

- **Large content and overhaul mods**, such as Nexerelin, Industrial.Evolution and Ashes of the Domain.
- **Ride-Along and Spectator Mode** across a wider range of multiplayer sessions.
- **Shared missions**, especially unusual cases across many mission chains, and playing through the Galatia tutorial together.
- **Loading 1.0 saves in 2.0**, which is expected to work but hasn't been separately tested for this release.
- **Long online sessions and players far apart.** A previous four-player test also saw a teammate's fleet drift out of position, which still needs rechecking.
