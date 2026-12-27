# Starsector Multiplayer — Opt-In Modder Sync API (v1)

`com.makethefuture.multiplayer.api.MultiplayerSyncAPI` lets third-party Starsector mods synchronize custom state over an active Multiplayer session without touching internal combat or campaign protocols.

## 1. Opt-In Behavior (Disabled by Default)
- The API is **disabled by default** (`MultiplayerSyncAPI.isEnabled() == false`).
- A mod (or player configuration) must explicitly opt in via `MultiplayerSyncAPI.setEnabled(true)`.
- After a peer completes session authentication (`HELLO` / `HELLO_ACK`), opted-in clients exchange a bounded `MOD_SYNC_HELLO` listing their registered channel names and integer versions.
- Messages are only delivered between peers that have **both** opted in and negotiated the **same channel name and version**.

## 2. Optional Dependency Setup (`mod_info.json`)
Avoid making Multiplayer a hard dependency unless your mod requires co-op:
1. Check at runtime whether the Multiplayer mod is enabled via `Global.getSettings().getModManager().isModEnabled("makethefuture_multiplayer")`.
2. Isolate all imports of `com.makethefuture.multiplayer.api.MultiplayerSyncAPI` inside a dedicated adapter class that is only loaded when the Multiplayer mod is enabled.

## 3. API Versioning
- `MultiplayerSyncAPI.API_VERSION` is `1`.
- Each registered channel carries its own integer `version >= 1`. Peers with mismatched channel versions never receive each other's packets, allowing safe rolling upgrades.

## 4. Channel Naming & Registration Limits
- Channel IDs must match: `^[a-z][a-z0-9_-]{0,31}:[a-z][a-z0-9_.-]{0,31}$` (format `<mod_id>:<channel_name>`).
- **Namespace ownership:** The prefix before `:` must match an enabled mod ID in Starsector's `ModManager`.
- **Reserved namespaces** (always rejected, case-insensitive): `mp`, `multiplayer`, `makethefuture`, `cb`, `vanilla`.
- Duplicate registrations for the same channel ID are rejected.
- Hard caps: **16 channels per mod**, **64 channels total**.

## 5. Routes
`ModSyncProtocol.Route`:
- `HOST_ONLY`: Guest sends to the Host only (never broadcast to other guests).
- `ALL_PEERS`: Broadcast to all connected, opted-in peers with matching channel + version (and local Host).
- `TARGET_PEER`: Unicast to one specific connected, opted-in `targetPeerId`. Empty or unknown targets are **dropped** and **never** broadcast.
- `BATTLE_AUTHORITY`: Requires an active `battleId` and matching `epoch`. Only the current battle authority can broadcast on this route; non-authority senders and stale epochs are dropped.

## 6. Payload, Rate Limits & Queue Isolation
- Wire message type is `MOD_SYNC` (never `CB_*`), with strict canonical Base64 encoding (`WireCodec`) and a strict decoder that rejects duplicate keys, malformed segments, unknown fields, and invalid Base64.
- **Payload cap:** Hard maximum of **8 KiB (8,192 bytes)** decoded per message (channels may specify a smaller per-channel cap).
- **Rate limits:**
  - Per peer: **20 msg/s** (burst 40) and **32 KiB/s** (burst 64 KiB).
  - Global inbound: **128 KiB/s** across all peers.
- **Queue isolation:** Inbound `MOD_SYNC` messages use a dedicated bounded queue (256 entries), completely separate from `liveCombatQueue`. Mod traffic can never starve or evict live combat synchronization.

## 7. Threading & Lifecycle
- Callbacks (`MessageListener.onMessage`) are always invoked on the **game thread** via `MultiplayerSyncAPI.drainAndDispatch()` outside `MultiplayerSession`'s monitor.
- Each listener invocation catches and logs `RuntimeException` (never `Throwable`), so a failing mod listener cannot break other mods or Multiplayer.
- **Automatic cleanup:**
  - Peer disconnect / kick: clears that peer's negotiated channels and rate-limit buckets.
  - Session disconnect / Host loss: clears all negotiated peers, rate limiters, and pending queues (via `ControllerLifecycle.onSessionDisconnect`).
  - Game load: clears all channel registrations and resets opt-in state (via `ControllerLifecycle.onLoadAll`). Re-register channels in your `onGameLoad`.

## 8. Security Responsibilities
- Multiplayer stamps `fromPeerId` from the authenticated connection on the Host and validates inbound `MOD_SYNC` packets from **both guests and the Host**.
- Third-party mods are still responsible for validating their own decoded `byte[]` payload contents (bounds checks, schema checks, and game-state authorization) before mutating campaign or combat state. Never deserialize untrusted Java objects (`ObjectInputStream` / XStream) from a `MOD_SYNC` payload.

## 9. Complete Adapter Example
```java
package com.example.mymod.mp;

import java.nio.charset.StandardCharsets;
import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.api.MultiplayerSyncAPI;
import com.makethefuture.multiplayer.net.ModSyncProtocol.Route;

public final class MyModMultiplayerAdapter {
    private static final String CHANNEL = "my_example_mod:intel_ping";
    private static final int CHANNEL_VERSION = 1;

    public static void initOnGameLoad() {
        if (!Global.getSettings().getModManager().isModEnabled("makethefuture_multiplayer")) return;
        MultiplayerSyncAPI.setEnabled(true);
        MultiplayerSyncAPI.registerChannel(CHANNEL, CHANNEL_VERSION, 1024, msg -> {
            String text = new String(msg.getPayload(), StandardCharsets.UTF_8);
            // Validate payload before applying to local game state
            if (text.length() <= 128) {
                Global.getLogger(MyModMultiplayerAdapter.class)
                        .info("Received mod ping from " + msg.fromPeerId + ": " + text);
            }
        });
    }

    public static void broadcastPing(String tag) {
        if (!MultiplayerSyncAPI.isEnabled()) return;
        byte[] bytes = tag.getBytes(StandardCharsets.UTF_8);
        MultiplayerSyncAPI.send(CHANNEL, Route.ALL_PEERS, null, null, -1L, bytes);
    }
}
```

## 10. Compatibility
- Compatible with Starsector 0.98.5a-RC10+ and Multiplayer v1.1.0+.
- No reflection or filesystem access is used; 100% Starsector sandbox-compliant.
