package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.input.Mouse;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CommDirectoryAPI;
import com.fs.starfarer.api.campaign.CommDirectoryEntryAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.ScrollPanelAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.CommDirEntrySnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;

/**
 * Ride-Along view of Starsector's native Comm Directory.
 * The rider plugin is not a RuleBasedDialog, so vanilla ignores its contact clicks.
 * Observed clicks on native cards become DIALOG_SUGGEST votes.
 */
final class RiderNativeCommDirectory {
    private static final Logger log = Logger.getLogger(RiderNativeCommDirectory.class);
    static final long RESYNC_TIMEOUT_MS = 5000L;

    interface ClickHandler {
        void onContactClicked(String personId);
    }

    /** Game access, separated so the lifecycle can be tested without launching the game. */
    interface Env {
        CommDirectoryAPI directory(DialogSnapshot snap);
        long requestResync(String marketId);
        long revision(String marketId);
        long now();
        Object findPopup(InteractionDialogAPI dialog);
        List<VanillaScreenRefreshBridge.ScrapedCommDirButton> cards(Object popup);
        MethodHandle dismissHandle(Object popup) throws ReflectiveOperationException;
        UIPanelAPI cardPanel(Object button);
        CustomPanelAPI createBadge(CommDirectoryPortraitBadgePlugin badge);
        boolean mouseDown();
        float[] mouse();
        void info(String message);
        void warn(String message);
    }

    static final class GameEnv implements Env {
        @Override public CommDirectoryAPI directory(DialogSnapshot snap) {
            if (snap.marketId == null || snap.marketId.isEmpty()) return null;
            if (Global.getSector() == null || Global.getSector().getEconomy() == null) return null;
            MarketAPI market = ContactsAndWorldManagersController.findCommDirMarket(Global.getSector(), snap.marketId);
            return market == null ? null : market.getCommDirectory();
        }
        @Override public long requestResync(String marketId) {
            return ContactsAndWorldManagersController.get().requestCommDirResync(marketId);
        }
        @Override public long revision(String marketId) {
            return ContactsAndWorldManagersController.get().commDirRevision(marketId);
        }
        @Override public long now() { return System.nanoTime() / 1000000L; }
        @Override public Object findPopup(InteractionDialogAPI dialog) {
            return VanillaScreenRefreshBridge.findActiveCommDirectoryPopup(dialog);
        }
        @Override public List<VanillaScreenRefreshBridge.ScrapedCommDirButton> cards(Object popup) {
            return VanillaScreenRefreshBridge.scrapeCommDirectoryButtons(popup);
        }
        /** Vanilla API cannot dismiss the native Comm Directory popup itself; this closes it so the rider and host stay in sync. */
        @Override public MethodHandle dismissHandle(Object popup) throws ReflectiveOperationException {
            // Vanilla does not expose dismissal of the native Comm Directory popup; public MethodHandles call its dismiss method.
            return MethodHandles.publicLookup().findVirtual(
                    popup.getClass(), "dismiss", MethodType.methodType(void.class, int.class));
        }
        @Override public UIPanelAPI cardPanel(Object button) {
            return VanillaScreenRefreshBridge.getButtonPanel(button);
        }
        @Override public CustomPanelAPI createBadge(CommDirectoryPortraitBadgePlugin badge) {
            return CommDirectoryPortraitBadgePlugin.createHostPortraitOverlay(badge);
        }
        @Override public boolean mouseDown() {
            return Mouse.isCreated() && Mouse.isButtonDown(0);
        }
        @Override public float[] mouse() {
            float scale = Global.getSettings().getScreenScaleMult();
            if (!(scale > 0f) || Float.isInfinite(scale)) {
                throw new IllegalStateException("invalid UI scale");
            }
            return new float[] {Mouse.getX() / scale, Mouse.getY() / scale};
        }
        @Override public void info(String message) { log.info(message); }
        @Override public void warn(String message) { log.warn(message); }
    }

    private static final class Badge {
        final Object button;
        final UIPanelAPI card;
        final CustomPanelAPI overlay;
        final CommDirectoryPortraitBadgePlugin plugin;
        Badge(Object button, UIPanelAPI card, CustomPanelAPI overlay, CommDirectoryPortraitBadgePlugin plugin) {
            this.button = button;
            this.card = card;
            this.overlay = overlay;
            this.plugin = plugin;
        }
    }

    private final ClickHandler clicks;
    private final Env env;
    private final Map<String, Badge> badges = new LinkedHashMap<String, Badge>();
    private InteractionDialogAPI dialog;
    private DialogSnapshot snapshot;
    private Map<String, List<VoterEntry>> voters;
    private Object popup;
    private MethodHandle dismiss;
    private boolean waiting;
    private boolean opened;
    private boolean closed;
    private boolean voting;
    private boolean warned;
    private boolean mouseWasDown;
    private String pressedPerson;
    private long waitStarted;
    private long requestedRevision;

    RiderNativeCommDirectory(ClickHandler clicks) {
        this(clicks, new GameEnv());
    }

    RiderNativeCommDirectory(ClickHandler clicks, Env env) {
        this.clicks = clicks;
        this.env = env;
    }

    void begin(InteractionDialogAPI dialog, DialogSnapshot snap, Map<String, List<VoterEntry>> initialVoters) {
        this.dialog = dialog;
        this.snapshot = snap;
        this.voters = initialVoters;
        if (dialog == null || snap == null) return;
        try {
            CommDirectoryAPI dir = env.directory(snap);
            if (dir != null && sameVisibleContacts(dir, snap)) {
                openNative(dir);
                return;
            }
            // An unavailable local market cannot be repaired by a directory-only resync.
            if (dir == null && (snap.marketId == null || snap.marketId.isEmpty())) {
                warn("market Comm Directory unavailable; cannot open native dialog");
                return;
            }
            waiting = true;
            waitStarted = env.now();
            env.info("Multiplayer: Rider Comm Directory differs from Host; requesting resync | market=" + snap.marketId);
            requestedRevision = env.requestResync(snap.marketId);
        } catch (Throwable t) { // THROWABLE-EXEMPT: vanilla UI hooks must not crash the game
            if (!waiting) recoverOpen();
        }
    }

    void update(DialogSnapshot snap, Map<String, List<VoterEntry>> newVoters) {
        if (closed) return;
        snapshot = snap;
        voters = newVoters;
        pollWait();
        if (voting) updateVotes(newVoters);
    }

    void advance(DialogSnapshot snap, Map<String, List<VoterEntry>> newVoters) {
        if (closed) return;
        if (snap != null) snapshot = snap;
        voters = newVoters;
        pollWait();
        pollClicks();
    }

    private void pollWait() {
        if (!waiting || closed) return;
        try {
            boolean arrived = env.revision(snapshot.marketId) != requestedRevision;
            boolean timedOut = env.now() - waitStarted >= RESYNC_TIMEOUT_MS;
            if (!arrived && !timedOut) return;
            waiting = false;
            CommDirectoryAPI dir = env.directory(snapshot);
            if (!arrived) {
                warn(dir == null
                        ? "Comm Directory resync timed out; market Comm Directory unavailable; cannot open native dialog | market=" + snapshot.marketId
                        : "Comm Directory resync timed out; opening native dialog with local contacts");
            }
            openNative(dir);
        } catch (Throwable t) { // THROWABLE-EXEMPT: vanilla UI hooks must not crash the game
            waiting = false;
            recoverOpen();
        }
    }

    private void recoverOpen() {
        CommDirectoryAPI dir = null;
        try {
            dir = env.directory(snapshot);
        } catch (RuntimeException ignored) {}
        if (!opened) openNative(dir);
        else disableVoting("card discovery", null);
    }

    private void openNative(CommDirectoryAPI dir) {
        if (opened || closed) return;
        if (dir == null) {
            warn("market Comm Directory unavailable; cannot open native dialog");
            return;
        }
        opened = true;
        try {
            dialog.showCommDirectoryDialog(dir);
        } catch (RuntimeException | LinkageError ex) {
            warn("showCommDirectoryDialog failed: " + ex.getMessage());
            return;
        }
        try {
            popup = env.findPopup(dialog);
        } catch (RuntimeException | LinkageError ex) {
            disableVoting("contact card discovery", ex);
            return;
        }
        if (popup == null) {
            disableVoting("contact card discovery", null);
            return;
        }
        voting = true;
        String hook = "dismiss handle";
        try {
            dismiss = env.dismissHandle(popup);
            if (dismiss == null) throw new IllegalStateException("dismiss handle missing");

            hook = "contact card discovery";
            List<VanillaScreenRefreshBridge.ScrapedCommDirButton> cards = env.cards(popup);
            if (cards == null || (cards.isEmpty() && !visibleIds(dir).isEmpty())) {
                throw new IllegalStateException("native contact cards not found");
            }
            hook = "click hit-test";
            mouseWasDown = env.mouseDown();
            for (VanillaScreenRefreshBridge.ScrapedCommDirButton card : cards) {
                hook = "click hit-test";
                if (positionOf(card.button) == null) throw new IllegalStateException("contact card has no position");
                if (!(popup instanceof UIComponentAPI) || positionOf(popup) == null) {
                    throw new IllegalStateException("native popup has no position");
                }
            }
            updateVotes(voters);
        } catch (Throwable t) { // THROWABLE-EXEMPT: vanilla UI hooks must not crash the game
            disableVoting(hook, t);
        }
        if (voting) {
            env.info("Multiplayer: Rider opened native Comm Directory | contacts=" + hostIds(snapshot).size());
        }
    }

    void updateVotes(Map<String, List<VoterEntry>> newVoters) {
        voters = newVoters;
        if (!opened || closed || !voting || popup == null) return;
        String hook = "contact card discovery";
        try {
            Object found = env.findPopup(dialog);
            if (found == null) return;
            if (found != popup) {
                popup = found;
                badges.clear();
                hook = "dismiss handle";
                dismiss = env.dismissHandle(popup);
                if (dismiss == null) throw new IllegalStateException("dismiss handle missing");
            }
            hook = "contact card discovery";
            List<VanillaScreenRefreshBridge.ScrapedCommDirButton> cards = env.cards(popup);
            if (cards == null) throw new IllegalStateException("native contact cards not found");
            for (VanillaScreenRefreshBridge.ScrapedCommDirButton sb : cards) {
                hook = "badge overlay";
                String pid = sb.entry.personId;
                List<VoterEntry> list = newVoters == null ? null : newVoters.get(sb.entry.voteOptionId());
                Badge badge = badges.get(pid);
                if (badge != null && badge.button != sb.button) {
                    badge.card.removeComponent(badge.overlay);
                    badges.remove(pid);
                    badge = null;
                }
                if (badge == null) {
                    UIPanelAPI card = env.cardPanel(sb.button);
                    if (card == null) throw new IllegalStateException("contact card panel not found");
                    CommDirectoryPortraitBadgePlugin plugin = new CommDirectoryPortraitBadgePlugin(list);
                    CustomPanelAPI overlay = env.createBadge(plugin);
                    if (overlay == null) throw new IllegalStateException("badge overlay not created");
                    card.addComponent(overlay).inTL(2f, 2f);
                    badges.put(pid, new Badge(sb.button, card, overlay, plugin));
                } else {
                    badge.plugin.setVoters(list);
                }
            }
        } catch (Throwable t) { // THROWABLE-EXEMPT: vanilla UI hooks must not crash the game
            disableVoting(hook, t);
        }
    }

    private void pollClicks() {
        if (!opened || closed || !voting || popup == null) return;
        String hook = "click hit-test";
        try {
            Object found;
            try {
                found = env.findPopup(dialog);
            } catch (RuntimeException | LinkageError ex) {
                disableVoting("contact card discovery", ex);
                return;
            }
            if (found != popup) {
                mouseWasDown = false;
                pressedPerson = null;
                return;
            }
            boolean down = env.mouseDown();
            boolean pressed = !mouseWasDown && down;
            boolean released = mouseWasDown && !down;
            mouseWasDown = down;
            if ((!pressed && !released) || clicks == null) return;

            float[] mouse = env.mouse();
            if (mouse == null || mouse.length < 2 || !finite(mouse[0]) || !finite(mouse[1])) {
                throw new IllegalStateException("invalid mouse position");
            }
            hook = "contact card discovery";
            List<VanillaScreenRefreshBridge.ScrapedCommDirButton> cards = env.cards(popup);
            if (cards == null) throw new IllegalStateException("native contact cards not found");
            hook = "click hit-test";
            String hit = null;
            if (contains(positionOf(popup), mouse[0], mouse[1])) {
                for (VanillaScreenRefreshBridge.ScrapedCommDirButton sb : cards) {
                    PositionAPI pos = positionOf(sb.button);
                    if (pos == null) throw new IllegalStateException("contact card has no position");
                    if (contains(pos, mouse[0], mouse[1]) && visibleAt((UIComponentAPI) sb.button, mouse[0], mouse[1])) {
                        hit = sb.entry.personId;
                        break;
                    }
                }
            }
            if (pressed) {
                pressedPerson = hit;
            } else {
                String original = pressedPerson;
                pressedPerson = null;
                if (hit != null && hit.equals(original) && hostIds(snapshot).contains(hit)) {
                    clicks.onContactClicked(hit);
                }
            }
        } catch (Throwable t) { // THROWABLE-EXEMPT: vanilla UI hooks must not crash the game
            disableVoting(hook, t);
        }
    }

    private boolean visibleAt(UIComponentAPI button, float x, float y) {
        UIPanelAPI parent = button.getParent();
        for (int depth = 0; parent != null && parent != popup && depth < 8; depth++) {
            if (parent instanceof ScrollPanelAPI && !contains(parent.getPosition(), x, y)) return false;
            parent = parent.getParent();
        }
        return true;
    }

    private static PositionAPI positionOf(Object component) {
        if (!(component instanceof UIComponentAPI)) return null;
        PositionAPI p = ((UIComponentAPI) component).getPosition();
        if (p == null || !finite(p.getX()) || !finite(p.getY())
                || !finite(p.getWidth()) || !finite(p.getHeight())
                || p.getWidth() <= 0f || p.getHeight() <= 0f) return null;
        return p;
    }

    private static boolean finite(float v) {
        return !Float.isNaN(v) && !Float.isInfinite(v);
    }

    private static boolean contains(PositionAPI p, float x, float y) {
        return p != null && x >= p.getX() && x <= p.getX() + p.getWidth()
                && y >= p.getY() && y <= p.getY() + p.getHeight();
    }

    void dismissFromHost() {
        if (closed) return;
        closed = true;
        waiting = false;
        voting = false;
        if (!opened || dialog == null) return;
        try {
            Object found = env.findPopup(dialog);
            if (found == null) return;
            if (popup != null && found != popup) return;
            MethodHandle handle = popup == found && dismiss != null ? dismiss : env.dismissHandle(found);
            if (handle == null) throw new IllegalStateException("dismiss handle missing");
            handle.invoke(found, 0);
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            warn("could not dismiss native Comm Directory: " + t.getMessage());
        } finally {
            popup = null;
            badges.clear();
        }
    }

    boolean stillShowing() {
        if (!opened || closed || dialog == null) return false;
        try {
            Object found = env.findPopup(dialog);
            return found != null && (popup == null || found == popup);
        } catch (RuntimeException | LinkageError ex) {
            disableVoting("contact card discovery", ex);
            return false;
        }
    }

    boolean matchesMarket(DialogSnapshot snap) {
        if (snapshot == null || snap == null) return true;
        return snapshot.marketId == null ? snap.marketId == null : snapshot.marketId.equals(snap.marketId);
    }

    boolean isVotingEnabled() {
        return voting && opened && !closed;
    }

    private void disableVoting(String hook, Throwable error) {
        voting = false;
        pressedPerson = null;
        for (Badge b : new ArrayList<Badge>(badges.values())) {
            try {
                b.card.removeComponent(b.overlay);
            } catch (RuntimeException | LinkageError ignored) {}
        }
        badges.clear();
        warn(hook + " failed" + (error == null || error.getMessage() == null ? "" : " (" + error.getMessage() + ")")
                + "; native Comm Directory remains open without voting");
    }

    private void warn(String reason) {
        if (warned) return;
        warned = true;
        env.warn("Multiplayer: Rider Comm Directory | " + reason);
    }

    private static Set<String> hostIds(DialogSnapshot snap) {
        Set<String> host = new LinkedHashSet<String>();
        if (snap != null && snap.commDirEntries != null) {
            for (CommDirEntrySnapshot e : snap.commDirEntries) {
                if (e != null && e.personId != null && !e.personId.isEmpty()) host.add(e.personId);
            }
        }
        return host;
    }

    private static Set<String> visibleIds(CommDirectoryAPI dir) {
        Set<String> local = new LinkedHashSet<String>();
        for (CommDirectoryEntryAPI entry : dir.getEntriesCopy()) {
            if (entry == null || entry.isHidden()) continue;
            if (entry.getType() != CommDirectoryEntryAPI.EntryType.PERSON) continue;
            if (!(entry.getEntryData() instanceof PersonAPI)) continue;
            String id = ((PersonAPI) entry.getEntryData()).getId();
            if (id != null && !id.trim().isEmpty()) local.add(id.trim());
        }
        return local;
    }

    static boolean sameVisibleContacts(CommDirectoryAPI dir, DialogSnapshot snap) {
        return hostIds(snap).equals(visibleIds(dir));
    }

}
