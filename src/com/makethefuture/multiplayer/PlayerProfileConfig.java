package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.log4j.Logger;
import org.json.JSONObject;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CharacterDataAPI;
import com.fs.starfarer.api.campaign.FactionSpecAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/** Local multiplayer identity. Only the display name and a verified vanilla or installed-pack portrait are stored or sent. */
public final class PlayerProfileConfig {
    public static final String FILE = "multiplayer_profile.json";
    public static final String MESSAGE = "PLAYER_PROFILE";
    public static final int MAX_NAME_CHARS = 24;
    public static final String DEFAULT_PORTRAIT = "graphics/portraits/portrait12.png";

    private static final Logger log = Global.getLogger(PlayerProfileConfig.class);

    /** Captain portraits offered by the vanilla new-game character creator. */
    private static final List<String> VANILLA = Collections.unmodifiableList(Arrays.asList(
        "graphics/portraits/portrait12.png", "graphics/portraits/characters/old_spacer01.png", "graphics/portraits/characters/old_spacer02.png",
        "graphics/portraits/portrait13.png", "graphics/portraits/portrait14.png", "graphics/portraits/portrait15.png",
        "graphics/portraits/portrait16.png", "graphics/portraits/portrait17.png", "graphics/portraits/portrait18.png",
        "graphics/portraits/portrait20.png", "graphics/portraits/portrait21.png", "graphics/portraits/portrait22.png",
        "graphics/portraits/portrait23.png", "graphics/portraits/portrait24.png", "graphics/portraits/portrait25.png",
        "graphics/portraits/portrait26.png", "graphics/portraits/portrait27.png", "graphics/portraits/portrait28.png",
        "graphics/portraits/portrait29.png", "graphics/portraits/portrait30.png", "graphics/portraits/portrait31.png",
        "graphics/portraits/portrait32.png", "graphics/portraits/portrait33.png", "graphics/portraits/portrait34.png",
        "graphics/portraits/portrait35.png", "graphics/portraits/portrait36.png", "graphics/portraits/portrait37.png",
        "graphics/portraits/portrait38.png", "graphics/portraits/portrait39.png", "graphics/portraits/portrait40.png",
        "graphics/portraits/portrait41.png", "graphics/portraits/portrait42.png", "graphics/portraits/portrait43.png",
        "graphics/portraits/portrait44.png", "graphics/portraits/portrait45.png", "graphics/portraits/portrait46.png",
        "graphics/portraits/portrait47.png", "graphics/portraits/portrait48.png", "graphics/portraits/portrait49.png",
        "graphics/portraits/portrait_corporate01.png", "graphics/portraits/portrait_corporate02.png", "graphics/portraits/portrait_corporate03.png",
        "graphics/portraits/portrait_corporate04.png", "graphics/portraits/portrait_corporate05.png", "graphics/portraits/portrait_corporate06.png",
        "graphics/portraits/portrait_corporate07.png", "graphics/portraits/portrait_corporate08.png", "graphics/portraits/portrait_corporate09.png",
        "graphics/portraits/portrait_corporate10.png", "graphics/portraits/portrait_corporate11.png", "graphics/portraits/portrait_corporate12.png",
        "graphics/portraits/portrait_corporate13.png", "graphics/portraits/portrait_corporate14.png", "graphics/portraits/portrait_defactioned00.png",
        "graphics/portraits/portrait_defactioned01.png", "graphics/portraits/portrait_defactioned02.png", "graphics/portraits/portrait_defactioned03.png",
        "graphics/portraits/portrait_defactioned04.png", "graphics/portraits/portrait_defactioned05.png", "graphics/portraits/portrait_defactioned06.png",
        "graphics/portraits/portrait_defactioned07.png", "graphics/portraits/portrait_diktat01.png", "graphics/portraits/portrait_diktat02.png",
        "graphics/portraits/portrait_diktat03.png", "graphics/portraits/portrait_diktat04.png", "graphics/portraits/portrait_diktat05.png",
        "graphics/portraits/portrait_diktat06.png", "graphics/portraits/portrait_diktat07.png", "graphics/portraits/portrait_diktat08.png",
        "graphics/portraits/portrait_diktat09.png", "graphics/portraits/portrait_diktat10.png", "graphics/portraits/portrait_diktat11.png",
        "graphics/portraits/portrait_diktat12.png", "graphics/portraits/portrait_diktat13.png", "graphics/portraits/portrait_diktat14.png",
        "graphics/portraits/portrait_diktat15.png", "graphics/portraits/portrait_diktat16.png", "graphics/portraits/portrait_hegemony01.png",
        "graphics/portraits/portrait_hegemony02.png", "graphics/portraits/portrait_hegemony03.png", "graphics/portraits/portrait_hegemony04.png",
        "graphics/portraits/portrait_hegemony05.png", "graphics/portraits/portrait_hegemony06.png", "graphics/portraits/portrait_hegemony07.png",
        "graphics/portraits/portrait_hegemony08.png", "graphics/portraits/portrait_hegemony09.png", "graphics/portraits/portrait_hegemony10.png",
        "graphics/portraits/portrait_hegemony11.png", "graphics/portraits/portrait_hegemony12.png", "graphics/portraits/portrait_hegemony13.png",
        "graphics/portraits/portrait_hegemony14.png", "graphics/portraits/portrait_hegemony15.png", "graphics/portraits/portrait_hegemony16.png",
        "graphics/portraits/portrait_hegemony17.png", "graphics/portraits/portrait_league00.png", "graphics/portraits/portrait_league01.png",
        "graphics/portraits/portrait_league02.png", "graphics/portraits/portrait_league03.png", "graphics/portraits/portrait_league04.png",
        "graphics/portraits/portrait_league05.png", "graphics/portraits/portrait_league06.png", "graphics/portraits/portrait_league07.png",
        "graphics/portraits/portrait_league08.png", "graphics/portraits/portrait_league09.png", "graphics/portraits/portrait_league10.png",
        "graphics/portraits/portrait_league11.png", "graphics/portraits/portrait_league12.png", "graphics/portraits/portrait_league13.png",
        "graphics/portraits/portrait_league14.png", "graphics/portraits/portrait_luddic00.png", "graphics/portraits/portrait_luddic01.png",
        "graphics/portraits/portrait_luddic02.png", "graphics/portraits/portrait_luddic03.png", "graphics/portraits/portrait_luddic04.png",
        "graphics/portraits/portrait_luddic05.png", "graphics/portraits/portrait_luddic06.png", "graphics/portraits/portrait_luddic07.png",
        "graphics/portraits/portrait_luddic08.png", "graphics/portraits/portrait_luddic09.png", "graphics/portraits/portrait_luddic10.png",
        "graphics/portraits/portrait_luddic11.png", "graphics/portraits/portrait_luddic12.png", "graphics/portraits/portrait_luddic13.png",
        "graphics/portraits/portrait_luddic14.png", "graphics/portraits/portrait_luddic15.png", "graphics/portraits/portrait_luddic16.png",
        "graphics/portraits/portrait_mercenary01.png", "graphics/portraits/portrait_mercenary02.png", "graphics/portraits/portrait_mercenary03.png",
        "graphics/portraits/portrait_mercenary04.png", "graphics/portraits/portrait_mercenary05.png", "graphics/portraits/portrait_mercenary06.png",
        "graphics/portraits/portrait_mercenary07.png", "graphics/portraits/portrait_mercenary08.png", "graphics/portraits/portrait_pirate01.png",
        "graphics/portraits/portrait_pirate02.png", "graphics/portraits/portrait_pirate03.png", "graphics/portraits/portrait_pirate04.png",
        "graphics/portraits/portrait_pirate05.png", "graphics/portraits/portrait_pirate06.png", "graphics/portraits/portrait_pirate07.png",
        "graphics/portraits/portrait_pirate08.png", "graphics/portraits/portrait_pirate09.png", "graphics/portraits/portrait_pirate10.png",
        "graphics/portraits/portrait_pirate11.png", "graphics/portraits/portrait_pirate12.png", "graphics/portraits/portrait_pirate13.png",
        "graphics/portraits/portrait_pirate14.png", "graphics/portraits/portrait_pirate15.png", "graphics/portraits/portrait_pirate16.png",
        "graphics/portraits/portrait_pirate17.png", "graphics/portraits/portrait_pirate18.png", "graphics/portraits/portrait_pirate19.png",
        "graphics/portraits/portrait_pirate20.png", "graphics/portraits/portrait_pirate21.png", "graphics/portraits/portrait_pirate22.png"
    ));
    private static final Set<String> VANILLA_SET = Collections.unmodifiableSet(new HashSet<String>(VANILLA));
    public static final int MAX_PORTRAIT_PATH_CHARS = 192;

    private static boolean loaded;
    private static int loadedPort = -1;
    private static Profile current;
    private static volatile List<String> cachedCatalog;
    private static volatile Set<String> cachedAllowed;

    private PlayerProfileConfig() {}

    public static final class Profile {
        public final String displayName;
        public final String portraitPath;

        public Profile(String displayName, String portraitPath) {
            this.displayName = displayName;
            this.portraitPath = portraitPath;
        }
    }

    /**
     * Pure syntax check for portrait sprite paths from vanilla or installed portrait packs.
     * Rejects traversal, URL/drive prefixes, percent-encoding, control chars, non-PNG files,
     * and portrait background directories.
     */
    public static boolean isSafePortraitSyntax(String path) {
        if (path == null || path.isEmpty() || path.length() > MAX_PORTRAIT_PATH_CHARS) return false;
        if (!path.startsWith("graphics/") || !path.endsWith(".png")) return false;
        if (path.startsWith("graphics/portraits/bgs/")) return false;
        if (path.contains("..") || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.indexOf('%') >= 0 || path.indexOf("//") >= 0) return false;
        if (Character.isWhitespace(path.charAt(0)) || Character.isWhitespace(path.charAt(path.length() - 1))) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isISOControl(c) || c == '\r' || c == '\n' || c == '\t') return false;
        }
        return true;
    }

    /**
     * Strict wire &amp; local portrait allowlist: must pass syntax validation AND be present in
     * either vanilla portraits or an installed faction/portrait pack's registered portrait list.
     * Peers missing a portrait pack automatically reject its path here and fall back to DEFAULT_PORTRAIT.
     */
    public static boolean isAllowedPortrait(String path) {
        if (!isSafePortraitSyntax(path)) return false;
        return allowedPortraits().contains(path);
    }

    /** Returns the cached allowlist (vanilla portraits union all installed faction/portrait-pack portraits). */
    private static Set<String> allowedPortraits() {
        Set<String> set = cachedAllowed;
        if (set == null) {
            portraits();
            set = cachedAllowed;
        }
        return set != null ? set : VANILLA_SET;
    }

    public static String safePortrait(String path) {
        return isAllowedPortrait(path) ? path : DEFAULT_PORTRAIT;
    }

    private static boolean unwanted(int cp) {
        int type = Character.getType(cp);
        return Character.isISOControl(cp) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE
                || type == Character.PRIVATE_USE || type == Character.UNASSIGNED;
    }

    /** Removes control and formatting characters, normalizes whitespace and caps the name. */
    public static String cleanDisplayName(String name) {
        if (name == null) return "";
        StringBuilder out = new StringBuilder();
        boolean space = false;
        int limit = Math.min(name.length(), 4096);
        for (int i = 0; i < limit;) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                space = out.length() > 0;
                continue;
            }
            if (unwanted(cp)) continue;
            if (cp == '[') cp = '(';
            if (cp == ']') cp = ')';
            int need = Character.charCount(cp) + (space ? 1 : 0);
            if (out.length() + need > MAX_NAME_CHARS) break;
            if (space) out.append(' ');
            out.appendCodePoint(cp);
            space = false;
        }
        return out.toString().trim();
    }

    public static boolean isValidDisplayName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_CHARS) return false;
        return name.equals(cleanDisplayName(name));
    }

    public static String sanitizeDisplayName(String name, String captainName, String peerId) {
        String s = cleanDisplayName(name);
        if (s.isEmpty()) s = cleanDisplayName(captainName);
        if (s.isEmpty()) s = cleanDisplayName(peerId);
        return s.isEmpty() ? "Player" : s;
    }

    /** Keeps the Host's uniqueness suffix while enforcing the overall name limit. */
    public static String uniqueDisplayName(String base, Set<String> taken) {
        String b = sanitizeDisplayName(base, null, null);
        if (!taken.contains(b.toLowerCase(java.util.Locale.ROOT))) return b;
        for (int n = 2; n < 1000; n++) {
            String suffix = " (" + n + ")";
            int end = Math.min(b.length(), MAX_NAME_CHARS - suffix.length());
            if (end > 0 && Character.isHighSurrogate(b.charAt(end - 1))) end--;
            String candidate = b.substring(0, end).trim() + suffix;
            if (!taken.contains(candidate.toLowerCase(java.util.Locale.ROOT))) return candidate;
        }
        return b;
    }

    public static String localCaptainName() {
        try {
            SectorAPI s = Global.getSector();
            if (s != null && s.getPlayerPerson() != null) {
                String n = s.getPlayerPerson().getNameString();
                if (n != null) return n;
            }
        } catch (RuntimeException ignored) {}
        return "";
    }

    /**
     * Dynamic captain portrait catalog: enumerates vanilla portraits and all installed portrait packs
     * registered through Starsector's player and faction portrait specs (no hardcoded pack paths).
     */
    public static List<String> portraits() {
        List<String> cached = cachedCatalog;
        if (cached != null) return cached;
        LinkedHashSet<String> found = new LinkedHashSet<String>();
        try {
            SettingsAPI s = Global.getSettings();
            if (s != null) {
                addFaction(found, s.getFactionSpec("player"));
                List<FactionSpecAPI> all = s.getAllFactionSpecs();
                if (all != null) {
                    for (FactionSpecAPI f : all) addFaction(found, f);
                }
            }
        } catch (RuntimeException ignored) {}
        for (String v : VANILLA) found.add(v);
        List<String> catalog = Collections.unmodifiableList(new ArrayList<String>(found));
        Set<String> allowed = Collections.unmodifiableSet(new HashSet<String>(found));
        cachedCatalog = catalog;
        cachedAllowed = allowed;
        return catalog;
    }

    private static void addFaction(Set<String> out, FactionSpecAPI f) {
        if (f == null) return;
        try { addSafe(out, f.getMalePortraitForNewGame()); } catch (RuntimeException ignored) {}
        try { addSafe(out, f.getFemalePortraitForNewGame()); } catch (RuntimeException ignored) {}
        try { addSafe(out, f.getAllPortraits(FullName.Gender.MALE)); } catch (RuntimeException ignored) {}
        try { addSafe(out, f.getAllPortraits(FullName.Gender.FEMALE)); } catch (RuntimeException ignored) {}
        try { addSafe(out, f.getAllPortraits(FullName.Gender.ANY)); } catch (RuntimeException ignored) {}
    }

    private static void addSafe(Set<String> out, Collection<String> paths) {
        if (paths == null) return;
        for (String p : paths) {
            if (isSafePortraitSyntax(p)) out.add(p);
        }
    }

    public static String cycle(List<String> list, String selected, int delta) {
        if (list == null || list.isEmpty()) return DEFAULT_PORTRAIT;
        int i = list.indexOf(selected);
        if (i < 0) return list.get(0);
        int n = list.size();
        return list.get(((i + delta) % n + n) % n);
    }

    /** Pure: returns the saves/common/ profile filename for the given helper port. */
    public static String profileFileForPort(int port) {
        if (port <= 0 || port == MultiplayerHelperClient.DEFAULT_PORT) return FILE;
        return "multiplayer_profile_" + port + ".json";
    }

    private static int activeHelperPort() {
        try {
            int port = MultiplayerHelperClient.activePort();
            return port > 0 ? port : MultiplayerHelperClient.DEFAULT_PORT;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read active helper port for profile; using default port", e);
            return MultiplayerHelperClient.DEFAULT_PORT;
        }
    }

    private static Profile readProfileFile(SettingsAPI s, String fileName) {
        if (s == null || fileName == null || !s.fileExistsInCommon(fileName)) return null;
        try {
            JSONObject o = s.readJSONFromCommon(fileName, false);
            if (o == null || o.length() == 0) return null;
            Object n = o.opt("displayName");
            Object p = o.opt("portraitPath");
            return new Profile(
                    sanitizeDisplayName(n instanceof String ? (String) n : "", localCaptainName(), null),
                    safePortrait(p instanceof String ? (String) p : null));
        } catch (Exception e) {
            log.warn("Multiplayer: could not read player profile " + fileName + "; using default profile");
            return null;
        }
    }

    /** Returns the saved profile for the active helper port, reloading automatically if the claimed port changed. */
    public static synchronized Profile get() {
        int port = activeHelperPort();
        if (!loaded || loadedPort != port) return loadForPort(port);
        return current;
    }

    public static synchronized Profile load() {
        return loadForPort(activeHelperPort());
    }

    /** Loads the profile for a specific helper port, falling back to multiplayer_profile.json when port-specific storage does not exist yet. */
    public static synchronized Profile loadForPort(int port) {
        loaded = true;
        loadedPort = port;
        current = null;
        try {
            SettingsAPI s = Global.getSettings();
            if (s == null) return null;
            String portFile = profileFileForPort(port);
            Profile loadedProfile = readProfileFile(s, portFile);
            if (loadedProfile == null && !FILE.equals(portFile)) {
                loadedProfile = readProfileFile(s, FILE);
            }
            current = loadedProfile;
        } catch (Exception e) {
            log.warn("Multiplayer: could not read player profile; using default profile");
        }
        return current;
    }

    /** Saves only the two public profile fields for the active helper port. Returns the saved profile, or the previous one if writing fails. */
    public static synchronized Profile save(String displayName, String portraitPath) {
        return saveForPort(activeHelperPort(), displayName, portraitPath);
    }

    /** Saves only the two public profile fields to the given helper port's profile file. */
    public static synchronized Profile saveForPort(int port, String displayName, String portraitPath) {
        Profile previous = loadForPort(port);
        Profile next = new Profile(sanitizeDisplayName(displayName, localCaptainName(), null), safePortrait(HumanPortraitBadgeController.unwrapOriginalPath(portraitPath)));
        try {
            JSONObject o = new JSONObject();
            o.put("displayName", next.displayName);
            o.put("portraitPath", HumanPortraitBadgeController.unwrapOriginalPath(next.portraitPath));
            Global.getSettings().writeTextFileToCommon(profileFileForPort(port), o.toString(2));
            current = next;
            loaded = true;
            loadedPort = port;
            return next;
        } catch (Exception e) {
            log.warn("Multiplayer: could not save player profile");
            return previous;
        }
    }

    /** Drops the in-memory copy and portrait cache so the next read reloads from settings/mods. */
    public static synchronized void reset() {
        loaded = false;
        loadedPort = -1;
        current = null;
        cachedCatalog = null;
        cachedAllowed = null;
    }

    public static MultiplayerMessage encode(String type, Profile p) {
        MultiplayerMessage m = new MultiplayerMessage(type);
        m.put("displayName", p.displayName);
        m.put("portraitPath", HumanPortraitBadgeController.unwrapOriginalPath(p.portraitPath));
        return m;
    }

    public static Profile decode(MultiplayerMessage m, String captainName, String peerId) {
        return new Profile(
                sanitizeDisplayName(m.get("displayName", ""), captainName, peerId),
                safePortrait(m.get("portraitPath", "")));
    }

    public static void applyToPerson(PersonAPI person, String name, String portrait) {
        if (person == null) return;
        String clean = cleanDisplayName(name);
        if (!clean.isEmpty() && !clean.equals(person.getNameString())) {
            FullName old = person.getName();
            FullName.Gender gender = old != null && old.getGender() != null ? old.getGender() : FullName.Gender.ANY;
            int sp = clean.indexOf(' ');
            String first = sp > 0 ? clean.substring(0, sp) : clean;
            String last = sp > 0 ? clean.substring(sp + 1) : "";
            person.setName(new FullName(first, last, gender));
        }
        if (isAllowedPortrait(portrait) && !portrait.equals(HumanPortraitBadgeController.originalPath(person))) {
            person.setPortraitSprite(portrait);
        }
    }

    /** Applies the saved profile to the local character and fleet commander. */
    public static void applyLocal(SectorAPI sector, String canonicalName) {
        Profile p = get();
        if (sector == null || p == null) return;
        PersonAPI person = sector.getPlayerPerson();
        if (person == null) return;
        String name = cleanDisplayName(canonicalName);
        if (name.isEmpty()) name = p.displayName;
        CharacterDataAPI data = sector.getCharacterData();
        if (data != null && !p.portraitPath.equals(HumanPortraitBadgeController.originalPath(person))) {
            data.setPortraitName(p.portraitPath);
        }
        applyToPerson(person, name, p.portraitPath);
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet != null) {
            PersonAPI commander = fleet.getCommander();
            if (commander != null && commander != person && !RiderFleetController.get().isLocalRider()) {
                // Preserve a different commander chosen for the fleet; only the local player's own commander changes.
                if (commander.isPlayer()) applyToPerson(commander, name, p.portraitPath);
            }
        }
    }

    /** Applies synchronized profiles to the local character, partner fleets and Ride-Along captains. */
    public static void applyCampaign(SectorAPI sector, MultiplayerSession session, PartnerFleetRegistry registry) {
        if (sector == null || session == null || !(session.isLinked() || session.isHosting())) return;
        try {
            applyLocal(sector, session.myDisplayName());
        } catch (RuntimeException e) {
            warnOnce(e);
        }
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || rp.id == null) continue;
            String portrait = session.portraitForPeer(rp.id);
            if (portrait == null || portrait.isEmpty()) continue;
            try {
                if (rp.riderOf != null && !rp.riderOf.isEmpty()) {
                    CampaignFleetAPI shared = null;
                    if (rp.riderOf.equals(session.localPeerId()) || RiderFleetController.get().isLocalRider()) {
                        shared = sector.getPlayerFleet();
                    } else if (registry != null) {
                        shared = registry.getFleetForPeer(rp.riderOf);
                    }
                    if (shared != null && rp.riderShipId != null && !rp.riderShipId.isEmpty()) {
                        FleetMemberAPI member = RiderFleetController.findRiderMember(shared, rp.riderShipId, "");
                        PersonAPI captain = member == null ? null : member.getCaptain();
                        if (captain != null && RiderOfficerController.isRiderOfficer(captain)) {
                            applyToPerson(captain, rp.name, portrait);
                        }
                    }
                    continue;
                }
                CampaignFleetAPI fleet = registry == null ? null : registry.getFleetForPeer(rp.id);
                if (fleet == null || fleet == sector.getPlayerFleet()) continue;
                PersonAPI commander = fleet.getCommander();
                String commanderId = "mtf_mp_profile_" + rp.id;
                // Only edit a commander created for this profile; vanilla default commanders are shared.
                if (commander == null || commander.isDefault() || commander.isPlayer()
                        || commander == sector.getPlayerPerson() || !commanderId.equals(commander.getId())) {
                    PersonAPI created = Global.getFactory().createPerson();
                    if (created == null) continue;
                    created.setId(commanderId);
                    applyToPerson(created, rp.name, portrait);
                    fleet.setCommander(created);
                } else {
                    applyToPerson(commander, rp.name, portrait);
                }
            } catch (RuntimeException e) {
                warnOnce(e);
            }
        }
    }

    private static boolean warned;
    private static void warnOnce(RuntimeException e) {
        if (!warned) {
            warned = true;
            log.warn("Multiplayer: could not apply player profile to campaign character", e);
        }
    }
}
