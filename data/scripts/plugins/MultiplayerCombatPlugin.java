package data.scripts.plugins;

/**
 * Starsector loads every class in data/scripts/plugins that extends
 * BaseEveryFrameCombatPlugin at the start of each battle. This small wrapper
 * hands control to the compiled co-op combat rules in the mod jar.
 */
public class MultiplayerCombatPlugin extends com.makethefuture.multiplayer.CombatLockdownPlugin {
}
