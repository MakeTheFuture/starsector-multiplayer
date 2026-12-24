package com.makethefuture.multiplayer;

import java.awt.Color;

/**
 * Milestone H: one distinct, readable colour per player, the same on every window.
 *
 * The colour is picked from the player's stable peer id (Host = "host", guests = "peer_1", "peer_2", ...),
 * so it never depends on join order in a given window, row order, or who is looking.
 */
public final class PlayerColors {
    private PlayerColors() {}

    /** Bright, distinct colours that read well on Starsector's dark panels. Index 0 is the Host. */
    public static final Color[] PALETTE = {
        new Color(120, 220, 255), // sky blue (Host)
        new Color(255, 200, 90),  // amber
        new Color(200, 150, 255), // lavender
        new Color(130, 235, 170), // mint
        new Color(255, 150, 190), // pink
        new Color(255, 170, 110), // peach
        new Color(170, 230, 240), // pale teal
        new Color(220, 225, 120), // olive
    };

    /** Pure: stable slot index for a peer id, or -1 when the id is empty. */
    public static int slotForPeer(String peerId) {
        if (peerId == null) return -1;
        String id = peerId.trim();
        if (id.isEmpty()) return -1;
        if (MultiplayerSession.HOST_PEER_ID.equals(id) || "host".equals(id)) return 0;
        if (id.startsWith("peer_")) {
            int i = 5, j = 5;
            while (j < id.length() && Character.isDigit(id.charAt(j))) j++;
            if (j > i) {
                try {
                    int n = Integer.parseInt(id.substring(i, j));
                    if (n > 0) return n;
                } catch (NumberFormatException ignored) {}
            }
        }
        // Unknown id shape: stable hash so the colour still never changes between windows.
        int h = 0;
        for (int k = 0; k < id.length(); k++) h = h * 31 + id.charAt(k);
        return 1 + Math.floorMod(h, PALETTE.length - 1);
    }

    /** Pure: colour for a peer id, or null when the id is empty. */
    public static Color colorForPeer(String peerId) {
        int slot = slotForPeer(peerId);
        if (slot < 0) return null;
        return PALETTE[slot % PALETTE.length];
    }
}
