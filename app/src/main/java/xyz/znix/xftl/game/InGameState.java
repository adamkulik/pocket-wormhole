package xyz.znix.xftl.game;

import kotlin.random.Random;
import org.jdom2.Document;
import org.jdom2.Element;
import org.jdom2.JDOMException;
import org.jdom2.input.SAXBuilder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.newdawn.slick.SlickException;
import org.newdawn.slick.util.InputAdapter;
import xyz.znix.xftl.*;
import xyz.znix.xftl.ai.ShipAI;
import xyz.znix.xftl.augments.AugmentBlueprint;
import xyz.znix.xftl.crew.*;
import xyz.znix.xftl.devutil.DebugConsole;
import xyz.znix.xftl.devutil.DebugFlagManager;
import xyz.znix.xftl.drones.AbstractExternalDrone;
import xyz.znix.xftl.hangar.EditableShip;
import xyz.znix.xftl.layout.Room;
import xyz.znix.xftl.math.IPoint;
import xyz.znix.xftl.math.Point;
import xyz.znix.xftl.math.RoomPoint;
import xyz.znix.xftl.rendering.*;
import xyz.znix.xftl.savegame.ObjectRefs;
import xyz.znix.xftl.savegame.RefLoader;
import xyz.znix.xftl.savegame.SaveUtil;
import xyz.znix.xftl.sector.*;
import xyz.znix.xftl.shipgen.EnemyShipSpec;
import xyz.znix.xftl.shipgen.ShipGenerator;
import xyz.znix.xftl.sys.GameContainer;
import xyz.znix.xftl.sys.Input;
import xyz.znix.xftl.sys.PlatformSpecific;
import xyz.znix.xftl.sys.ResourceContext;
import xyz.znix.xftl.systems.*;
import xyz.znix.xftl.ui.SpecDeserialiser;
import xyz.znix.xftl.ui.UIProvider;
import xyz.znix.xftl.ui.Widget;
import xyz.znix.xftl.weapons.Damage;
import xyz.znix.xftl.vanillasave.VanillaSaveData;
import xyz.znix.xftl.vanillasave.VanillaSaveApplier;
import xyz.znix.xftl.vanillasave.VanillaSaveFormat;
import xyz.znix.xftl.vanillasave.VanillaDrones;
import xyz.znix.xftl.vanillasave.VanillaProjectiles;
import xyz.znix.xftl.vanillasave.VanillaWeaponQueues;
import kotlin.Triple;

import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;

public class InGameState extends MainGame.GameState {
    @Nullable // Null only when running tests
    private final MainGame mainGame;

    private final GameContent content;

    private Difficulty difficulty = Difficulty.NORMAL;

    // These are copied from the GameContent object for convenience
    private final Datafile df;
    private final boolean enableAdvancedEdition;
    private final BlueprintManager blueprintManager;
    private final EventManager eventManager;

    private final SpecDeserialiser uiLoader = new SpecDeserialiser(new GameUIProvider());

    private GameMap gameMap;
    private Ship player;
    private Ship enemy;
    private ShipAI enemyAI;

    private LootPool lootPool;

    private SILFontLoader pauseFont;

    private Image missingImage;

    private final Point tempPoint = new Point(0, 0);

    private Room hoveredRoom;
    private RoomClickListener clickEvent;
    private final boolean[] mouseDownPrev = new boolean[3];

    // Touch disarm-on-empty-tap: state of the current left press, so a
    // release that never hit a targetable room (or any UI) cancels the
    // armed weapon/system picker, iPad-style. pressClickEvent is the
    // listener armed when the press went down - the release only disarms
    // if it's still the SAME listener, so re-arming a different weapon
    // mid-press is never undone.
    private RoomClickListener pressClickEvent;
    private boolean pressClickedRoom;
    private boolean pressConsumedUi;

    /**
     * The input device from the most recent update() call. Lets UI code read
     * the keyboard modifier state while handling clicks (eg ctrl + clicking
     * a weapon slot for autofire).
     */
    public Input input;

    private ITooltipProvider lastFameTooltip;

    private PlayerShipUI shipUI;

    // The Anti-Ship Battery hazard for the current beacon (issue #77).
    private final ASBController asb = new ASBController(this);
    private HostileShipUI hostileShipUI;

    private boolean enemyIsHostile;
    private boolean enemyInteriorVisible;

    private Beacon currentBeacon;
    private boolean paused;

    // True once a game-over screen has been shown - the run is finished
    // and can no longer be continued.
    private boolean runEnded;

    // The list of all the sectors the ship has visited, including
    // the current one.
    private final ArrayList<GameMap.SectorInfo> visitedSectors = new ArrayList<>();

    private DebugConsole debugConsole;
    private boolean debugConsoleVisible;

    private DebugFlagManager debugFlags = new DebugFlagManager();

    private boolean isCurrentlyLoadingSave;

    /**
     * The session counters behind the final score (GitHub issue #168).
     *
     * Vanilla keeps these as fields of its game state and writes them into
     * save games: ships defeated (offset 0x08), beacons visited (0x30) and
     * scrap collected (0x58). Pinned from FTLGame.exe 1.6.14: FUN_004461d0
     * computes the score, FUN_00445ca0/00445d60/00445d90 increment these
     * counters, and FUN_00442460 writes them into the save file.
     *
     * Note the scrap counter is the BASE scrap reward - the extra from a
     * Scrap Recovery Arm and the Repair Arm's penalty do not affect it (the
     * exe increments it before applying the augment modifiers).
     */
    private int scoreScrapCollected;
    private int scoreBeaconsVisited;
    private int scoreShipsDefeated;
    // Crew who joined the player this run, starting crew included, for
    // the profile's stats (vanilla's 'crew hired' records count them too).
    private int scoreCrewHired;

    /**
     * The choices taken in the current beacon's event, each an index into
     * its event's choices, which vanilla saves (see DialogueWindow).
     */
    private List<Integer> eventChoices = List.of();

    /**
     * The encounter tail bytes from a vanilla save this run was imported
     * from, preserved verbatim by the vanilla-format writer (vanilla hangs
     * on tails we invent). Null for runs that started in this engine.
     */
    @Nullable
    public byte[] vanillaTail;

    /**
     * Vanilla's state variables (achievement counters and such) from an
     * imported vanilla save, kept so exporting the run gives them back.
     */
    public final Map<String, Integer> vanillaStateVars = new HashMap<>();

    // Used for animation rendering only
    private float renderingDeltaTime;

    private final Point playerShipOffset = new Point(0, 0);

    /**
     * The quest events that couldn't be fit in the current sector,
     * and were delayed to the next one.
     */
    private final ArrayList<Event> delayedQuests = new ArrayList<>();

    /**
     * This is the list of all the player-owned crew, as used by the main UI
     * and the ship upgrade window.
     */
    private final ArrayList<LivingCrew> playerCrew = new ArrayList<>();

    /**
     * The buttons each hotkey is bound to.
     * <p>
     * This is calculated from the profile and hotkey manager, so it shouldn't
     * be modified externally.
     */
    private final HashMap<Hotkey, HotkeyButton> reverseHotkeyBindings = new HashMap<>();
    private final HashMap<HotkeyButton, Hotkey> forwardHotkeyBindings = new HashMap<>();

    /**
     * The hotkeys that have been pressed and queued up to be used by the game.
     * <p>
     * This is done in case a key is somehow dispatched while update() is running.
     */
    private final List<Hotkey> queuedHotkeys = Collections.synchronizedList(new ArrayList<>());

    public InGameState(MainGame mainGame, GameContent content, String playerShipName, Difficulty difficulty, EditableShip customised) {
        this(mainGame, content);
        this.difficulty = difficulty;

        // The sector tree comes from a seed, written to vanilla-format saves,
        // so importing one rebuilds the same tree (in vanilla too).
        int mapSeed = Random.Default.nextInt();
        gameMap = new GameMap(df, eventManager, enableAdvancedEdition, mapSeed);

        // Start at the first beacon of the first sector
        // Be sure we do this after creating the player ship, it's used by the enemy AI
        // Note that we don't store the current sector anywhere - it's determined via
        // the current beacon.
        Sector firstSector = gameMap.generateSector(gameMap.getSectors().get(0).get(0), this);
        setCurrentBeacon(firstSector.getStartBeacon());

        // Do this after setting the initial beacon, since the ship reads the current
        // beacon when calculating its power values.
        createNewPlayerShip(playerShipName, customised);

        // Don't create PlayerShipUI in automated tests
        if (mainGame != null) {
            shipUI = new PlayerShipUI(player, this);
        }

        // Show the starting beacon dialogue, since it wasn't displayed earlier
        // due to shipUI not existing yet.
        //
        // The first run of a profile gets the vanilla tip appended to the
        // intro dialogue's text (issue #58) - it teaches how to open the
        // in-game menu, and vanilla renders it inside that dialogue.
        String firstRunTip = null;
        if (mainGame != null && !mainGame.getProfile().getFirstRunTipShown()) {
            firstRunTip = getTranslator().get(PlatformSpecific.INSTANCE.isTouchUi()
                    ? "first_run_tip_ipad" : "first_run_tip_pc");
            mainGame.getProfile().markFirstRunTipShown();
        }
        showEventDialogue(currentBeacon.getEvent(), Random.Default.nextInt(), firstRunTip);
    }

    /**
     * Load a previously-saved game.
     */
    public InGameState(MainGame mainGame, GameContent content, Document saveGame) {
        this(mainGame, content);

        Element root = saveGame.getRootElement();
        if (!root.getName().equals("xftlSaveGame")) {
            throw new IllegalArgumentException("Bad save-game root element name: " + root.getName());
        }

        // If AE was enabled on the save, make sure our content also has it.
        boolean saveEnabledAE = Boolean.parseBoolean(saveGame.getRootElement().getAttributeValue("enableAE"));
        if (saveEnabledAE != content.enableAdvancedEdition) {
            throw new IllegalArgumentException("Cannot load a game with content that doesn't match it's AE state!");
        }

        difficulty = Difficulty.valueOf(root.getAttributeValue("difficulty"));

        isCurrentlyLoadingSave = true;
        loadGameState(root);
        isCurrentlyLoadingSave = false;

        // This just loads stuff from XML, we don't need to serialise it
        lootPool = new LootPool(blueprintManager, currentBeacon.getSector().getType());

        // Give all the ships an update, for stuff like the
        // doors automatically opening. This must only be done once all
        // the ships are loaded, otherwise it'd break hacking since the
        // hacked system would think it wasn't being hacked any more.
        for (Beacon beacon : currentBeacon.getSector().getBeacons()) {
            if (beacon.getShip() != null)
                beacon.getShip().update(0f);
        }
        player.update(0f);

        // Start the music up again - unless this sector's music is already
        // playing, in which case let it carry on.
        //
        // The continuous-save-load mode reloads the game every frame, and
        // restarting the music each time would use a lot of CPU for no
        // benefit. The sound manager is part of the game content, so it's
        // not cleared across a reload and the sector's music keeps playing.
        //
        // Only carrying on when it's THIS sector's tracks (rather than any
        // music at all) matters since the main menu exists (issue #28):
        // continuing a run from it leaves the title theme playing, which
        // then never got replaced as the tracklist still only had the
        // title track in it.
        if (getSounds() instanceof RealSoundManager real) {
            List<MusicSpec> sectorTracks = getSectorTracks(currentBeacon.getSector().getType());
            if (!sectorTracks.contains(real.getCurrentMusic())) {
                getSounds().switchMusicList(sectorTracks);
            }
        }

        // Re-arm the ASB after loading a mid-fight save (issue #77): the
        // loadEventShip arming hook doesn't run for deserialised enemies.
        // Fleet-elite beacons are overtaken; their ASB applies unless it's
        // a nebula beacon or the exit beacon on easy (the same exceptions
        // the FLEET_EASY* event picks encode).
        ASBTarget loadedAsb = currentBeacon.getEvent().getAsbTarget();
        if (loadedAsb == null && currentBeacon.getState() == Beacon.State.OVERTAKEN
                && currentBeacon.getEnvironmentType() != Beacon.EnvironmentType.NEBULA
                && !(currentBeacon.isExit() && difficulty == Difficulty.EASY)) {
            loadedAsb = ASBTarget.PLAYER;
        }
        if (loadedAsb != null)
            asb.arm(loadedAsb, false);

        updatePlayerCrew();
    }

    /**
     * Load a run from a parsed vanilla save (continue.sav). The sector map is
     * rebuilt from the save's seeds, the same way vanilla does it, and every
     * bit of per-beacon state plus the full player ship is restored on top of it.
     */
    public InGameState(MainGame mainGame, GameContent content, VanillaSaveData data) {
        this(mainGame, content);
        difficulty = data.getDifficulty();

        // The vanilla save's header stores the score counters (ships
        // defeated, beacons visited, scrap collected - in that order).
        scoreShipsDefeated = data.getScoreShipsDefeated();
        scoreBeaconsVisited = data.getScoreBeaconsVisited();
        scoreScrapCollected = data.getScoreScrapCollected();
        scoreCrewHired = data.getScoreCrewHired();

        vanillaTail = data.getTail();
        vanillaStateVars.putAll(data.getStateVars());
        isCurrentlyLoadingSave = true;

        // Rebuild the sector tree from the save's seed and follow the save's
        // route through it: one visited flag per sector, in tree order. A
        // column with no (or more than one) visited sector falls back to its
        // first sector.
        gameMap = new GameMap(df, eventManager, enableAdvancedEdition, data.getSectorTreeSeed());
        gameMap.setGenerationSeed(data.getSectorTreeSeed());

        List<GameMap.SectorInfo> flatTree = new ArrayList<>();
        for (List<GameMap.SectorInfo> column : gameMap.getSectors())
            flatTree.addAll(column);
        GameMap.SectorInfo info = null;
        int targetColumn = Math.min(data.getSectorNumber(), gameMap.getSectors().size() - 1);
        for (int column = 0; column <= targetColumn; column++) {
            GameMap.SectorInfo pick = null;
            int visited = 0;
            for (GameMap.SectorInfo candidate : gameMap.getSectors().get(column)) {
                int index = flatTree.indexOf(candidate);
                if (index < data.getSectorRoute().size() && data.getSectorRoute().get(index)) {
                    pick = candidate;
                    visited++;
                }
            }
            info = visited == 1 ? pick : gameMap.getSectors().get(column).get(0);
            visitedSectors.add(info);
        }

        // Vanilla's own map, from the save's layout seed
        Sector sector = gameMap.generateSector(info, this, data.getSectorLayoutSeed());
        VanillaSaveApplier.INSTANCE.applyBeacons(data, sector, this);
        // The last stand: where the save left the flagship
        for (BossManager boss : sector.getBosses()) {
            if (boss instanceof FlagshipBoss flagship) {
                flagship.restoreVanilla(data.getFlagshipHop(), data.getFlagshipStage(),
                        data.getFlagshipMoving(), data.getFlagshipRetreating(), data.getFlagshipBaseTurns());
            }
        }

        // Build the player ship from its blueprint, then patch the freshly
        // serialised ship XML with the vanilla save's values and reload it
        // through the regular deserialiser. This guarantees the element
        // structure matches exactly what the engine knows how to load.
        // The sector is laid out like vanilla (but the last stand), so the
        // save's current-beacon index is the player's own beacon.
        //
        // This block MUST stay before createNewPlayerShip: its update pass
        // reaches Sensors.getBlocked -> getCurrentBeacon(), which NPE'd
        // while currentBeacon was still null.
        //
        // A save we wrote ourselves rebuilds the same layout from its seed
        // (see GameMap.generateSector); there the beacon count matches, and
        // the player is put back where they were.
        java.util.List<Beacon> beaconOrder = VanillaSaveApplier.INSTANCE.beaconOrder(data, sector);
        int savedBeacon = data.getCurrentBeaconId();
        if (data.getBeacons().size() == sector.getBeacons().size() && savedBeacon >= 0 && savedBeacon < beaconOrder.size()) {
            currentBeacon = beaconOrder.get(savedBeacon);
        } else {
            currentBeacon = sector.getStartBeacon();
        }
        currentBeacon.setVisited(true);
        int beaconId = beaconOrder.indexOf(currentBeacon);

        createNewPlayerShip(data.getBlueprintName(), null);
        player = applyVanillaShip(data, data.getShip());
        // Building the ship counts its starting crew as hired: the save's own
        // count already does.
        scoreCrewHired = data.getScoreCrewHired();

        if (mainGame != null) {
            shipUI = new PlayerShipUI(player, this);
        }

        isCurrentlyLoadingSave = false;
        lootPool = new LootPool(blueprintManager, sector.getType());

        // The ship the player was fighting (or the one parked at the beacon)
        // is rebuilt from its spawn spec and seed, like vanilla does. The
        // data list is indexed by VANILLA's beacon order, which can differ
        // in length from ours - clamp before looking up.
        int dataBeaconId = Math.min(savedBeacon, data.getBeacons().size() - 1);
        // A ship can be here without the beacon holding it: one that stayed
        // after its event, like a neutral one. It's known by its blueprint then.
        boolean beaconHoldsShip = data.getBeacons().get(dataBeaconId).getEnemyPresent();
        String shipEventId = beaconHoldsShip ? data.getBeacons().get(dataBeaconId).getShipEventId()
                : data.getNearbyShip() == null ? null
                : data.getNearbyShipIsFlagship() ? "LONG_FLEET"
                : shipNameOf(data.getNearbyShip().getBlueprint(), currentBeacon.getEvent().getLoadShipName());
        if (shipEventId != null) {
            spawnVanillaEnemy(shipEventId, beaconHoldsShip ? data.getBeacons().get(dataBeaconId).getShipEventSeed()
                    : data.getEventShipSeed());
            // Our map can differ from the save's (the last stand), which puts
            // the player on another beacon than the one holding this event:
            // an export has to name it there too, or the next import has no enemy.
            currentBeacon.setVanillaShipEvent(shipEventId);
            // The fight in progress: the ship as vanilla saved it - its own
            // blueprint (our generator may pick another one from the same
            // list and seed), hull, systems, weapons, drones, crew and doors
            VanillaSaveData.ShipData nearby = data.getNearbyShip();
            ShipBlueprint nearbyBlueprint = nearby != null && blueprintManager.getOrNull(nearby.getBlueprint()) instanceof LazyShipBlueprint
                    ? blueprintManager.getShip(nearby.getBlueprint()) : null;
            if (enemy != null && nearbyBlueprint != null) {
                // The flagship belongs to its boss, which isn't anywhere in the ship event
                BossManager nearbyBoss = !data.getNearbyShipIsFlagship() ? null
                        : sector.getBosses().stream().findFirst().orElse(null);
                Ship fresh = nearbyBoss != null ? new Ship(nearbyBlueprint, this, null, null, nearbyBoss)
                        : enemy.getType() == nearbyBlueprint ? enemy
                        : new Ship(nearbyBlueprint, this, null, enemy.getSpec(), null);
                // (a new ship has no systems yet: the save's are matched to them)
                if (fresh != enemy) {
                    fresh.loadDefaultContents();
                }
                if (nearbyBoss == null) {
                    fresh.setGenerationSeed(enemy.getGenerationSeed());
                    // Vanilla's sector hull bonus, as our generator gave it
                    fresh.setHullBonus(enemy.getHullBonus());
                }
                Ship restored = applyVanillaShip(fresh, data, nearby, false);
                // Its AI: when it gives up or runs, and whether it's running
                VanillaSaveData.NearbyShipAI ai = data.getNearbyAI();
                // (only with the ship's surrender and escape events, which
                // our AI shows when the threshold is reached)
                EnemyShipSpec nearbySpec = restored.getSpec();
                if (ai != null && nearbySpec != null) {
                    if (nearbySpec.getSurrender() != null)
                        restored.setSurrenderHealth(ai.getSurrendered() ? 0 : Math.max(ai.getSurrenderThreshold(), 0));
                    if (nearbySpec.getEscape() != null) {
                        restored.setEscapeHealth(ai.getEscaping() ? 0 : Math.max(ai.getEscapeThreshold(), 0));
                        restored.setEscapeTimer(ai.getEscaping() ? ai.getEscapeTicks() / VanillaSaveFormat.TICKS_PER_SECOND : null);
                    }
                }
                setEnemy(restored);
                // (a beacon can't hold the flagship: its boss does)
                currentBeacon.setShip(nearbyBoss != null ? null : restored);
                // (a civilian at a distress beacon, one that's given up...)
                setEnemyIsHostile(nearby.getHostile());
            }
        } else {
            setEnemy(currentBeacon.getShip());
        }

        // The beacon's hazard, which a ship's event doesn't say
        Beacon.EnvironmentType savedHazard = data.getRedGiant() ? Beacon.EnvironmentType.SUN
                : data.getPulsar() ? Beacon.EnvironmentType.PULSAR
                : data.getAsteroids() ? Beacon.EnvironmentType.ASTEROID : null;
        if (savedHazard != null && savedHazard != currentBeacon.getEnvironmentType()) {
            currentBeacon.setVanillaEnvironment(savedHazard);
            currentBeacon.clearEnvironment();
        }

        // Last, as drones that attack need the enemy
        restoreVanillaBoarders(player, data.getShip(), enemy, false);
        if (enemy != null && data.getNearbyShip() != null) {
            restoreVanillaBoarders(enemy, data.getNearbyShip(), player, true);
        }
        restoreVanillaDrones(player, data.getShip());
        if (enemy != null && data.getNearbyShip() != null) {
            restoreVanillaDrones(enemy, data.getNearbyShip());
            restoreVanillaProbe(player, data.getShip(), enemy);
            restoreVanillaProbe(enemy, data.getNearbyShip(), player);
            restoreVanillaMindControl(player, data.getShip(), enemy, data.getNearbyShip(), player);
            restoreVanillaMindControl(enemy, data.getNearbyShip(), player, data.getShip(), player);
            // Drones that were flying carry on (an active beam's drone is placed by the beam).
            List<Ship> ships = List.of(player, enemy);
            VanillaDrones.restoreFlights(player, data.getShip(), ships);
            VanillaDrones.restoreFlights(enemy, data.getNearbyShip(), ships);
        }
        VanillaProjectiles.restore(data, player, data.getNearbyShip() != null ? enemy : null);

        // The event window vanilla was showing, as it was: nothing chosen
        // before it is applied again.
        eventChoices = List.copyOf(data.getEventChoices());
        if (!data.getEventText().isEmpty() && shipUI != null && currentBeacon.getEvent() != null) {
            shipUI.resumeVanillaEvent(currentBeacon.getEvent(), data.getEventChoices(), data.getEventText());
        }
        VanillaWeaponQueues.restore(data, player, data.getNearbyShip() != null ? enemy : null);

        for (Beacon beacon : sector.getBeacons()) {
            if (beacon.getShip() != null)
                beacon.getShip().update(0f);
        }
        player.update(0f);

        // Start the sector's music (mirrors the XML save-load constructor).
        if (getSounds() instanceof RealSoundManager real) {
            List<MusicSpec> sectorTracks = getSectorTracks(sector.getType());
            if (!sectorTracks.contains(real.getCurrentMusic())) {
                getSounds().switchMusicList(sectorTracks);
            }
        }

        updatePlayerCrew();
    }

    /** The name of a ship spec that can be this blueprint, for a ship with no event of its own. */
    private String shipNameOf(String blueprint, String preferred) {
        // The beacon's event's own ship first (a slaver that is still neutral):
        // other ships can have the same blueprint.
        if (preferred != null && eventManager.hasShip(preferred)) {
            for (Blueprint candidate : eventManager.getShip(preferred).getAutoBlueprint().list()) {
                if (candidate.getName().equals(blueprint)) {
                    return preferred;
                }
            }
        }
        for (EnemyShipSpec spec : eventManager.getShips()) {
            for (Blueprint candidate : spec.getAutoBlueprint().list()) {
                if (candidate.getName().equals(blueprint)) {
                    return spec.getName();
                }
            }
        }
        return null;
    }

    /** A vanilla crewmember, as the XML that a ship's crew load from. */
    private static Element vanillaCrewElement(Ship ship, VanillaSaveData.VanillaCrew vc, Room room, int square, String oid) {
        int sqX = square % room.getWidth();
        int sqY = square / room.getWidth();
        // The crew's position is their square's top-left corner: exactly
        // on the square, so they stand there rather than walk off it.
        float x = Constants.ROOM_SIZE * (room.getX() + ship.getOffset().getX() + sqX);
        float y = Constants.ROOM_SIZE * (room.getY() + ship.getOffset().getY() + sqY);

        Element crewElem = new Element("crewMember");
        // The deserialiser registers every crew element by oid
        // (SaveUtil.registerObjectId) - freshly built elements need one
        // too, else Ship.loadFromXml dies with "Missing object ID!".
        // Nothing else in the fresh ship's XML references crew oids,
        // so any unique id works.
        crewElem.setAttribute("oid", oid);
        crewElem.setAttribute("type", vc.getRace());
        crewElem.setAttribute("x", Float.toString(x));
        crewElem.setAttribute("y", Float.toString(y));
        crewElem.setAttribute("health", Integer.toString(vc.getHealth()));
        crewElem.setAttribute("action", "IDLE");
        if (vc.getStunTicks() > 0) {
            crewElem.setAttribute("stun", Float.toString(vc.getStunTicks() / VanillaSaveFormat.TICKS_PER_SECOND));
        }
        crewElem.setAttribute("selectedName", vc.getName());
        crewElem.setAttribute("colour", Integer.toString(vc.getColour()));
        for (Map.Entry<String, Integer> skill : vc.getSkills().entrySet()) {
            xyz.znix.xftl.crew.Skill skillEnum = xftlSkillEnum(skill.getKey());
            float progress = skill.getValue() * skillEnum.getAmountPerAction();
            if (progress <= 0) continue;
            Element skillElem = new Element("skill");
            skillElem.setAttribute("id", skillEnum.name());
            skillElem.setAttribute("value", Float.toString(Math.min(progress, 2f)));
            crewElem.addContent(skillElem);
        }
        return crewElem;
    }

    /**
     * Crew standing on the other side's ship: vanilla lists them with the ship
     * they're on, so they're brought in once both ships exist. [owner] is null
     * for intruders whose ship is gone.
     */
    private void restoreVanillaBoarders(Ship on, VanillaSaveData.ShipData vs, Ship owner, boolean ownedByPlayer) {
        int index = 0;
        for (VanillaSaveData.VanillaCrew vc : vs.getCrew()) {
            if (isWaitingToClone(vc) || vc.isPlayer() != ownedByPlayer) continue;
            if (vc.getRoomId() < 0 || vc.getRoomId() >= on.getRooms().size()) continue;
            CrewBlueprint race = (CrewBlueprint) blueprintManager.get(vc.getRace());
            LivingCrew boarder = on.addCrewMember(LivingCrewInfo.Companion.generateRandom(race, this), false, true);
            Room room = on.getRooms().get(vc.getRoomId());
            Element boarderElem = vanillaCrewElement(on, vc, room, vc.getRoomSquare(), "vanillaboarder:" + index++);
            boarderElem.setAttribute("ownerShip", new ObjectRefs().get(null));
            boarder.loadFromXML(boarderElem, new RefLoader());
            boarder.setOwnerShip(owner);
        }
    }

    /** Restore the probe en route or on the system it was hacking. */
    private static void restoreVanillaProbe(Ship owner, VanillaSaveData.ShipData vs, Ship target) {
        VanillaSaveData.HackingState state = vs.getHacking();
        if (state == null || owner.getHacking() == null || (!state.getProbeLanded() && !state.isFlying())) {
            return;
        }
        List<kotlin.Pair<String, String>> slots = VanillaSaveFormat.INSTANCE.getSYSTEM_SLOTS();
        if (state.getTargetSystem() < 0 || state.getTargetSystem() >= slots.size()) {
            return;
        }
        String name = slots.get(state.getTargetSystem()).getFirst();
        for (AbstractSystem system : target.getSystems()) {
            if (system.getBlueprint().getName().equals(name) && system.getRoom() != null) {
                if (state.isFlying()) {
                    int targetSpace = target == target.getSys().getPlayer() ? 0 : 1;
                    owner.getHacking().restoreFlyingProbe(system.getRoom(), state.getFlightSpace() == targetSpace,
                            state.getFlightPosition(), state.getAttachPosition());
                    return;
                }
                // (0: no pulse yet on this probe, vanilla doesn't start one from it)
                boolean running = state.getPulseTicks() > 0 && state.getPulseTicks() < state.getPulseGoalTicks();
                float left = (state.getPulseGoalTicks() - state.getPulseTicks()) / VanillaSaveFormat.TICKS_PER_SECOND;
                owner.getHacking().restoreLandedProbe(system.getRoom(), running ? left : null);
                return;
            }
        }
    }

    /**
     * Mind-controlled crew: vanilla lists them on the ship they stand on, owned
     * by whoever owned them before, with the other side's system holding the
     * time. [othersData] is the save's data of [other].
     */
    private static void restoreVanillaMindControl(Ship on, VanillaSaveData.ShipData vs, Ship other,
                                                  VanillaSaveData.ShipData othersData, Ship player) {
        for (VanillaSaveData.VanillaCrew vc : vs.getCrew()) {
            if (!vc.getMindControlled() || isWaitingToClone(vc)) continue;
            // Controlled by the side that doesn't own them
            boolean playerOwned = vc.isPlayer();
            Ship controller = playerOwned ? (on == player ? other : on) : player;
            VanillaSaveData.ShipData controllerData = controller == on ? vs : othersData;
            MindControl mind = controller.getMindControl();
            if (mind == null || mind.getControlledCrew() != null) continue;

            LivingCrew found = null;
            for (AbstractCrew crew : on.getCrew()) {
                if (!(crew instanceof LivingCrew living) || living.getMindControlledBy() != null) continue;
                if (!living.getInfo().getName().equals(vc.getName())) continue;
                if ((living.getOwnerShip() == player) != playerOwned) continue;
                if (found == null || living.getRoom().getId() == vc.getRoomId()) found = living;
            }
            if (found == null) continue;

            int ticks = controllerData.getMindTicks();
            int goal = controllerData.getMindGoal();
            float left = goal > 0 && ticks < goal ? (goal - ticks) / VanillaSaveFormat.TICKS_PER_SECOND : mind.getDuration();
            mind.restoreControl(found, left);
        }
    }

    /** The drones that were armed when the save was made are launched again. */
    private static void restoreVanillaDrones(Ship ship, VanillaSaveData.ShipData vs) {
        Drones drones = ship.getDrones();
        if (drones == null) {
            return;
        }
        for (int i = 0; i < vs.getDrones().size() && i < drones.getDrones().size(); i++) {
            if (vs.getDrones().get(i).getArmed()) {
                drones.restoreDeployedDrone(i);
            }
        }
    }

    /**
     * Spawns a hostile ship at the current beacon from an event and the
     * recorded generation seed - vanilla stores enemies as a spawn spec
     * rather than a serialised ship, so imports rebuild them this way.
     */
    public void spawnVanillaEnemy(String eventId, int seed) {
        // Vanilla saves the ship's name, which is often an event's name too,
        // but not always (the last stand's REBEL_AND_AUTO). Saves we wrote
        // before this may hold an event instead: an event list picks one at
        // random, and some of them have no ship.
        EnemyShipSpec spec = eventManager.hasShip(eventId) ? eventManager.getShip(eventId) : null;
        if (spec == null) {
            Event event = eventManager.getVanillaEvent(eventId);
            for (int i = 0; i < 64 && event != null && event.getLoadShipName() == null; i++) {
                event = eventManager.getVanillaEvent(eventId);
            }
            if (event == null || event.getLoadShipName() == null) {
                setEnemy(null);
                return;
            }
            spec = eventManager.getShip(event.getLoadShipName());
        }
        int sectorNum = currentBeacon.getSector().getSectorNumber();
        setEnemy(content.generator.buildShip(this, spec, sectorNum, difficulty, seed));
        currentBeacon.setShip(enemy);
        setEnemyIsHostile(true);
    }

    /**
     * Patches the freshly-serialised player ship XML with the vanilla save's
     * values and reloads it through the regular deserialiser.
     */
    private Ship applyVanillaShip(VanillaSaveData data, VanillaSaveData.ShipData vs) {
        return applyVanillaShip(player, data, vs, true);
    }

    /**
     * Patches [ship]'s freshly-serialised XML with a vanilla save's values
     * for it and reloads it through the regular deserialiser: the player's
     * ship, or ([isPlayer] false) the ship at the current beacon, which has
     * no cargo.
     */
    /**
     * Vanilla sets clone_ready on living crew too, once they've been through
     * a loaded game with a clonebay: only the dead ones are in its queue.
     */
    private static boolean isWaitingToClone(VanillaSaveData.VanillaCrew crew) {
        return crew.getCloneReady() > 0 && crew.getHealth() < 1;
    }

    private Ship applyVanillaShip(Ship ship, VanillaSaveData data, VanillaSaveData.ShipData vs, boolean isPlayer) {
        // Install the systems bought since the start (e.g. a teleporter from
        // a store) into their slots on the fresh ship, so they're in the XML
        // patched below - otherwise only the starting systems survive.
        for (Map.Entry<String, String> entry : VanillaSaveFormat.INSTANCE.systemSlotEntries()) {
            VanillaSaveData.VanillaSystem vsSys = vs.getSystems().get(entry.getKey());
            if (vsSys == null || vsSys.getCapacity() <= 0) continue;
            String xftlName = entry.getValue();
            if (ship.getSystems().stream().anyMatch(sys -> sys.getBlueprint().getName().equals(xftlName))) continue;
            installSystemSlot:
            for (Room room : ship.getRooms()) {
                for (SystemInstallConfiguration slot : room.getSystemSlots()) {
                    if (slot.getSystem().getName().equals(xftlName)) {
                        room.setSystem(slot);
                        break installSystemSlot;
                    }
                }
            }
        }
        // The flagship's boss is set again on the ship this rebuilds: it's not
        // an object this ship's own XML can refer to.
        BossManager boss = ship.getBoss();
        ship.setBoss(null);

        Element xml = new Element("playerShip");
        ObjectRefs refs = new ObjectRefs();
        refs.register(ship, isPlayer ? "player" : "nearby");
        ship.saveToXML(xml, refs);

        xml.setAttribute("health", Integer.toString(vs.getHull()));
        xml.setAttribute("reactorPower", Integer.toString(vs.getReactor()));
        xml.setAttribute("ftlProgress", Float.toString(vs.getFtlProgressTicks() / 85000f));

        // Resources: an enemy's count too (its missiles run out like vanilla's)
        Element resources = xml.getChild("resources");
        if (resources != null) {
            resources.setAttribute("FUEL", Integer.toString(vs.getFuel()));
            resources.setAttribute("MISSILES", Integer.toString(vs.getMissiles()));
            resources.setAttribute("DRONES", Integer.toString(vs.getDroneParts()));
            resources.setAttribute("SCRAP", Integer.toString(vs.getScrap()));
        }

        // Patch systems by name; systems the blueprint has no slot for are
        // skipped (they can only be lost if vanilla bought a system our
        // layout has no slot for, which the dat doesn't allow for player
        // ships).
        int nextArtillery = 0;
        for (Element sysElem : xml.getChild("systems").getChildren("system")) {
            String xftlName = sysElem.getAttributeValue("name");
            String slot = vanillaSlotForXftlName(xftlName);
            if (slot == null) continue;
            VanillaSaveData.VanillaSystem vsSys = "artillery".equals(slot) && nextArtillery < vs.getArtillery().size()
                    ? vs.getArtillery().get(nextArtillery++) : vs.getSystems().get(slot);
            if (vsSys == null) continue;

            AbstractSystem system = null;
            for (AbstractSystem candidate : ship.getSystems()) {
                if (candidate.getBlueprint().getName().equals(xftlName)) {
                    system = candidate;
                    break;
                }
            }

            sysElem.setAttribute("level", Integer.toString(vsSys.getCapacity()));

            // The selected power allocation. The fresh ship is built while
            // isCurrentlyLoadingSave is set, which makes createNewPlayerShip's
            // default power-up pass a no-op - so without this every imported
            // system would start unpowered (GitHub issue #181). Subsystems
            // have no power attribute: vanilla stores their on/off state in
            // the save's 'power' field, which xftl doesn't model (subsystems
            // there are always running).
            if (!(system instanceof SubSystem)) {
                sysElem.setAttribute("power", Integer.toString(vsSys.getPower()));
            }

            sysElem.setAttribute("damage", Integer.toString(vsSys.getDamaged()));
            sysElem.setAttribute("ionTimer", Float.toString(vsSys.getDeionisationTicks() / VanillaSaveFormat.TICKS_PER_SECOND));
            if (vsSys.getIon() > 0) {
                sysElem.setAttribute("ionPowerLimit", Integer.toString(vsSys.getIon()));
            }
            sysElem.setAttribute("repairProgress", Float.toString(vsSys.getRepairProgress() / VanillaSaveFormat.TICKS_PER_SECOND));
            sysElem.setAttribute("damageProgress", Float.toString(vsSys.getDamageProgress() / VanillaSaveFormat.TICKS_PER_SECOND));
            if (xftlName.equals("shields")) {
                sysElem.setAttribute("active", Integer.toString(vs.getShieldsActive()));
                sysElem.setAttribute("rechargeTimer", Float.toString(vs.getShieldsRechargeTicks() / VanillaSaveFormat.TICKS_PER_SECOND));
            }
            if (xftlName.equals("cloaking")) {
                sysElem.setAttribute("cloakingTicks", Float.toString(vs.getCloakTicks() / VanillaSaveFormat.TICKS_PER_SECOND));
            }
            if ("artillery".equals(slot) && vsSys.getArtilleryCharge() != null) {
                sysElem.setAttribute("charge", Float.toString(vsSys.getArtilleryCharge()));
            }
        }

        // Crew: replace the default crew with the saved one.
        Element crewList = xml.getChild("crew");
        crewList.removeChildren("crewMember");
        int crewIndex = 0;

        // Crew waiting in the clonebay go in its queue, in the order they
        // died (which is the order they're cloned in), not on the ship.
        Clonebay clonebay = ship.getClonebay();
        Element cloningQueue = null;
        for (Element sysElem : xml.getChild("systems").getChildren("system")) {
            if (clonebay != null && sysElem.getAttributeValue("name").equals("clonebay")) {
                cloningQueue = sysElem.getChild("cloningQueue");
                if (vs.getCloneGoal() > 0) {
                    SaveUtil.INSTANCE.addTagFloat(sysElem, "cloneProgress", vs.getCloneProgress() / (float) vs.getCloneGoal());
                }
            }
        }
        List<VanillaSaveData.VanillaCrew> savedCrew = new ArrayList<>(vs.getCrew());
        savedCrew.sort(Comparator.comparingInt(vc -> isWaitingToClone(vc) ? vc.getDeathOrder() : Integer.MIN_VALUE));

        for (VanillaSaveData.VanillaCrew vc : savedCrew) {
            boolean cloning = isWaitingToClone(vc);
            if (cloning && (cloningQueue == null || vc.isPlayer() != isPlayer)) {
                continue; // no clonebay of theirs here: vanilla loses them too
            }
            if (!cloning && vc.isPlayer() != isPlayer) {
                continue; // boarders: vanilla lists crew on the ship they're on (restoreVanillaBoarders)
            }
            if (!cloning && (vc.getRoomId() < 0 || vc.getRoomId() >= ship.getRooms().size())) {
                continue;
            }
            Room room = cloning ? clonebay.getRoom() : ship.getRooms().get(vc.getRoomId());
            int square = cloning ? 0 : vc.getRoomSquare();
            Element crewElem = vanillaCrewElement(ship, vc, room, square, "vanillacrew:" + crewIndex);
            crewElem.setAttribute("ownerShip", refs.get(ship));
            (cloning ? cloningQueue : crewList).addContent(crewElem);
            crewIndex++;
        }

        // Doors: open or closed, and the damage boarders have done to them.
        Element doorsElem = xml.getChild("doors");
        doorsElem.removeChildren("door");
        StringBuilder doorState = new StringBuilder();
        for (int i = 0; i < ship.getDoors().size(); i++) {
            VanillaSaveData.VanillaDoor vd = i < vs.getDoors().size() ? vs.getDoors().get(i) : null;
            doorState.append(vd != null && vd.getOpen() ? 'Y' : 'n');
            int damage = vd == null ? 0 : Math.min(vd.getMaxHealth() - vd.getHealth(), vd.getMaxHealth() - 1);
            if (damage > 0) {
                Element doorElem = new Element("door");
                doorElem.setAttribute("doorIndex", Integer.toString(i));
                doorElem.setAttribute("damage", Integer.toString(damage));
                doorElem.setAttribute("brokenOpen", "null");
                doorsElem.addContent(doorElem);
            }
        }
        doorsElem.getChild("isOpen").setText(doorState.toString());

        // Rooms: drop the fresh state's rooms element and write breaches.
        xml.removeChildren("rooms");
        Element roomsElem = new Element("rooms");
        HashMap<Integer, Element> breachRooms = new HashMap<>();
        // A vanilla breach is (x, y, health): the square in the ship's grid,
        // layout offset included, and health out of 100 (the same as the
        // writer, see VanillaSaveWriter).
        for (Triple<Integer, Integer, Integer> breach : vs.getBreaches()) {
            int x = breach.getFirst() - ship.getOffset().getX();
            int y = breach.getSecond() - ship.getOffset().getY();
            Room room = null;
            for (Room r : ship.getRooms()) {
                if (x >= r.getX() && x < r.getX() + r.getWidth() && y >= r.getY() && y < r.getY() + r.getHeight()) {
                    room = r;
                    break;
                }
            }
            if (room == null)
                continue; // Outside the ship: vanilla drops these too
            int slot = (x - room.getX()) + (y - room.getY()) * room.getWidth();

            Element roomElem = breachRooms.computeIfAbsent(room.getId(), k -> {
                Element elem = new Element("room");
                elem.setAttribute("id", k.toString());
                roomsElem.addContent(elem);
                return elem;
            });
            Element breachElem = new Element("breach");
            breachElem.setAttribute("slot", Integer.toString(slot));
            breachElem.setAttribute("health", Float.toString(breach.getThird() / 100f));
            roomElem.addContent(breachElem);
        }
        for (Triple<Integer, Integer, Integer> fire : vs.getFires()) {
            if (fire.getFirst() >= ship.getRooms().size())
                continue;
            Element roomElem = breachRooms.computeIfAbsent(fire.getFirst(), k -> {
                Element elem = new Element("room");
                elem.setAttribute("id", k.toString());
                roomsElem.addContent(elem);
                return elem;
            });
            // Tiles are in columns in the file, the room's slots are in rows
            Room burning = ship.getRooms().get(fire.getFirst());
            int fireSlot = fire.getSecond() / burning.getHeight() + fire.getSecond() % burning.getHeight() * burning.getWidth();
            Element fireElem = new Element("fire");
            fireElem.setAttribute("slot", Integer.toString(fireSlot));
            fireElem.setAttribute("health", Float.toString(fire.getThird() / 100f));
            fireElem.setAttribute("burnoutTimer", "null");
            fireElem.setAttribute("animation", "0");
            roomElem.addContent(fireElem);
        }
        xml.addContent(roomsElem);

        // Replace the fresh state's levels: the loader reads the first.
        xml.removeChildren("oxygenLevels");
        Element oxygenElem = new Element("oxygenLevels");
        StringBuilder oxygen = new StringBuilder();
        for (int i = 0; i < ship.getRooms().size(); i++) {
            float o2 = i < vs.getRoomOxygen().size() ? vs.getRoomOxygen().get(i) : 1f;
            oxygen.append(o2);
            oxygen.append(' ');
        }
        oxygenElem.setText(oxygen.toString().trim());
        xml.addContent(oxygenElem);

        // Weapons: rebuild the hardpoint list from the save. The freshly
        // built ship only serialises the weapons it starts with (often none
        // at all), so patching the existing elements in place dropped every
        // weapon picked up during the run (GitHub issue #181). Vanilla
        // stores the weapons packed in slot order, and the save's bool is
        // the per-weapon 'armed' (powered) flag.
        Element weaponsElem = xml.getChild("weapons");
        weaponsElem.removeChildren("weapon");
        int weaponSlots = ship.getHardpoints().size();
        for (int i = 0; i < vs.getWeapons().size() && i < weaponSlots; i++) {
            Element weaponElem = new Element("weapon");
            weaponElem.setAttribute("hardpoint", Integer.toString(i));
            weaponElem.setAttribute("type", vs.getWeapons().get(i).getFirst());
            weaponElem.setAttribute("powered", Boolean.toString(vs.getWeapons().get(i).getSecond()));
            // The charge vanilla saved (seconds), when the save's extended
            // ship info could be read
            int chargeTicks = i < vs.getWeaponCharge().size() ? vs.getWeaponCharge().get(i) : 0;
            weaponElem.setAttribute("chargeTime", Float.toString(chargeTicks / VanillaSaveFormat.TICKS_PER_SECOND));
            weaponsElem.addContent(weaponElem);
        }

        // Drones: write them into the drone control system's element.
        for (Element sysElem : xml.getChild("systems").getChildren("system")) {
            if (sysElem.getAttributeValue("name").equals("drones")) {
                sysElem.removeChildren("drone");
                for (VanillaSaveData.VanillaDrone vd : vs.getDrones()) {
                    Element droneElem = new Element("drone");
                    droneElem.setAttribute("type", vd.getName());
                    sysElem.addContent(droneElem);
                }
            }
        }

        // Augments
        List<Element> augmentElems = new ArrayList<>(xml.getChildren("augment"));
        for (Element augElem : augmentElems) {
            xml.removeContent(augElem);
        }
        for (String aug : vs.getAugments()) {
            Element augElem = new Element("augment");
            augElem.setAttribute("name", aug);
            xml.addContent(augElem);
        }

        // Cargo
        xml.removeChildren("cargoBlueprint");
        for (int index = 0; isPlayer && index < data.getCargo().size() && index < 4; index++) {
            Element cargoElem = new Element("cargoBlueprint");
            cargoElem.setAttribute("name", data.getCargo().get(index));
            cargoElem.setAttribute("index", Integer.toString(index));
            xml.addContent(cargoElem);
        }

        Ship rebuilt = deserialiseSingleShip(xml, new RefLoader(), null);
        rebuilt.setBoss(boss);
        int superShieldMax = vs.getSuperShieldMax() > 0 ? vs.getSuperShieldMax() : 5;
        rebuilt.setMaxSuperShield(Math.max(superShieldMax, vs.getSuperShield()));
        rebuilt.setSuperShield(vs.getSuperShield());
        return rebuilt;
    }

    private static String vanillaSlotForXftlName(String xftlName) {
        for (Map.Entry<String, String> entry : VanillaSaveFormat.INSTANCE.systemSlotEntries()) {
            if (entry.getValue().equals(xftlName)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static xyz.znix.xftl.crew.Skill xftlSkillEnum(String vanillaSkill) {
        switch (vanillaSkill) {
            case "pilot": return xyz.znix.xftl.crew.Skill.PILOTING;
            case "engines": return xyz.znix.xftl.crew.Skill.ENGINES;
            case "shields": return xyz.znix.xftl.crew.Skill.SHIELDS;
            case "weapons": return xyz.znix.xftl.crew.Skill.WEAPONS;
            case "repair": return xyz.znix.xftl.crew.Skill.REPAIRS;
            case "combat": return xyz.znix.xftl.crew.Skill.COMBAT;
            default: return xyz.znix.xftl.crew.Skill.valueOf(vanillaSkill.toUpperCase());
        }
    }


    /**
     * Whether Advanced Edition content is enabled - used by the vanilla
     * save writer.
     */
    public boolean isAdvancedEdition() {
        return enableAdvancedEdition;
    }

    /**
     * Quest events delayed to the next sector - used by the vanilla save
     * writer for the distant-quest list, and by the loader to restore them.
     */
    public List<Event> getDelayedQuests() {
        return delayedQuests;
    }

    public void addDelayedQuest(Event quest) {
        delayedQuests.add(quest);
    }


    private InGameState(MainGame mainGame, GameContent content) {
        this.mainGame = mainGame;
        this.content = content;

        // Load up the convenience variables
        df = content.datafile;
        enableAdvancedEdition = content.enableAdvancedEdition;
        blueprintManager = content.blueprintManager;
        eventManager = content.eventManager;

        // Don't load any assets while running automated tests
        if (isRunningAutomatedTest())
            return;

        pauseFont = getFont("c&c");

        // Load a bunch of images that we'll need, to make them available for later.
        List<SystemBlueprint> systems = blueprintManager.getBlueprints().values().stream()
                .filter(bp -> bp instanceof SystemBlueprint)
                .map(bp -> (SystemBlueprint) bp)
                .collect(Collectors.toList());
        for (SystemBlueprint system : systems) {
            getImg(system.getRoomIconPath());
        }

        for (SystemBlueprint system : systems) {
            getImg("img/icons/s_" + system.getType() + "_red1.png");
            getImg("img/icons/s_" + system.getType() + "_orange1.png");
            getImg("img/icons/s_" + system.getType() + "_grey1.png");
            getImg("img/icons/s_" + system.getType() + "_green1.png");
        }

        updateHotkeyBindings();

        // Issue #4: the beacon-arrival flare (glowing star that sweeps along
        // the hull as the ship scales up).
        jumpFlare = getImg("img/effects/glowing_star.png");
    }

    @Override
    public void init(@NotNull GameContainer container) {
        super.init(container);

        // Feed inputs to the debug console.
        container.getInput().addListener(new InputAdapter() {
            @Override
            public void keyPressed(int key, char c) {
                // The debug console blocks all hotkeys
                if (debugConsoleVisible) {
                    getDebugConsole().keyPressed(key, c);
                    return;
                }

                // If the window uses the key for typing, then prevent it
                // from being used as a hotkey too.
                if (shipUI.onTextInput(key, c)) {
                    container.getInput().clearInputPressedRecord();
                    return;
                }

                // Check if there's a hotkey associated with this button
                HotkeyButton button = HotkeyButton.BY_KEY_ID.get(key);
                if (button == null) {
                    return;
                }
                Hotkey matching = forwardHotkeyBindings.get(button);
                if (matching == null) {
                    return;
                }

                // And if so, queue it for the next update
                queuedHotkeys.add(matching);
            }

            @Override
            public void mouseWheelMoved(int change) {
                if (debugConsoleVisible) {
                    getDebugConsole().mouseWheelMoved(change);
                    return;
                }

                shipUI.mouseScroll(change);
            }

            @Override
            public void mousePressed(int button, int x, int y) {
                if (debugConsoleVisible)
                    debugConsole.mousePressed(button, x, y);
            }

            @Override
            public void mouseReleased(int button, int x, int y) {
                if (debugConsoleVisible)
                    debugConsole.mouseReleased(button, x, y);
            }

            @Override
            public void mouseDragged(int oldX, int oldY, int newX, int newY) {
                if (debugConsoleVisible)
                    debugConsole.mouseDragged(oldX, oldY, newX, newY);
            }
        });
    }

    @Override
    public void shutdown() {
        // Our resource context is owned by the game data, so we don't need to free it here.
    }

    private void createNewPlayerShip(String shipName, EditableShip customised) {
        ShipBlueprint blueprint = blueprintManager.getShip(shipName);
        player = new Ship(blueprint, this, customised, null, null);
        player.loadDefaultContents();

        for (ShipBlueprint.InitialCrewSpec spec : blueprint.getInitialCrew()) {
            CrewBlueprint race = (CrewBlueprint) blueprintManager.get(spec.getRace());
            for (int i = 0; i < spec.getAmount(); i++) {
                LivingCrewInfo info = LivingCrewInfo.generateRandom(race, this);
                player.addCrewMember(info, true, false);
                scoreCrewHired++;
            }
        }

        // Save the default crew positions, so the player can immediately
        // load them again without first having to save them.
        player.saveCrewPositions();

        // Set the default power levels. Don't turn on weapons or drones, both
        // to avoid running out of power for other stuff, and to avoid wasting
        // drone parts. Like vanilla, the engines start with a single bar
        // whatever their level (checked against vanilla 1.6.14's saves for
        // every player ship: Kestrel 1/2, Stealth 1/4, Lanius 1/1...).
        player.updateAvailablePower();
        for (MainSystem system : player.getMainSystems()) {
            if (system instanceof Weapons || system instanceof Drones)
                continue;

            // Artillery is powered below, so what's below doesn't charge it.
            if (system instanceof Artillery)
                continue;

            int bars = system instanceof Engines ? 1 : system.getBlueprint().getMaxPower();
            for (int i = 0; i < bars; i++) {
                system.increasePower();
            }
        }

        // Properly calculate the evasion chance, so it shows properly while
        // paused in the start-of-game event, and to charge up the shield in
        // that same time.
        // Call it repeatedly to charge up the level-2 starting shields
        // on Mantis B. This is a bit hacky, but it's fine for now.
        for (int i = 0; i < 5; i++) {
            player.update(10f);
        }

        // Vanilla starts the Federation cruiser's artillery powered (but not
        // charged): turn it on now that the shields have charged.
        for (MainSystem system : player.getMainSystems()) {
            if (!(system instanceof Artillery))
                continue;
            for (int i = 0; i < system.getBlueprint().getMaxPower(); i++) {
                system.increasePower();
            }
        }
    }

    @Override
    public void update(@NotNull GameContainer container, float delta) throws SlickException {
        input = container.getInput();
        renderingDeltaTime = delta;

        // Decay the screen shake (GitHub issue #31) in real time, even
        // while the game itself is paused.
        if (shakeTimer > 0f) {
            shakeTimer = Math.max(0f, shakeTimer - delta);
            if (shakeTimer == 0f)
                shakeStrength = 0f;
        }

        // Show the text queued by a stranded-boarding-party rescue
        // (rescueStuckBoarders) once the dialogue that was open when the
        // rescue fired has closed. Done here rather than at dialogue-close
        // time so events which close inside their constructor (the
        // TRADER_LIST pattern) can't swallow the queued window.
        if (pendingCrewStuck != null && shipUI != null && !shipUI.isWindowOpen()) {
            Event crewStuck = pendingCrewStuck;
            pendingCrewStuck = null;
            showEventDialogue(crewStuck, Random.Default.nextInt());
        }

        // The game stays frozen while an arrival or jump-out animation
        // plays (issue #4).
        // Speeding the game up runs extra normal-length steps rather than
        // one long one, so everything (combat, fires, oxygen, crew) plays
        // out exactly as at normal speed, just sooner. Stop early if a step
        // pauses the game, eg by opening an event window. If a slow device
        // can't fit all the steps into a frame, skip the rest rather than
        // dropping the frame rate: the game then runs as fast as it can.
        int steps = mainGame.getGameSpeed();
        long stepsStart = System.nanoTime();
        int stepsDone = 0;
        boolean outOfTime = false;
        for (int i = 0; i < steps && !isPaused() && !isJumpAnimationPlaying(); i++) {
            if (i > 0 && System.nanoTime() - stepsStart > SPEED_STEP_BUDGET_NS) {
                outOfTime = true;
                break;
            }
            updateGameState(delta);
            stepsDone++;
        }

        // Track the speed the device actually manages, for the speed button.
        // Frames cut short by a pause don't say anything about that.
        if (steps == 1) {
            effectiveGameSpeed = 1f;
        } else if (stepsDone == steps || outOfTime) {
            effectiveGameSpeed += (stepsDone - effectiveGameSpeed) * 0.05f;
        }

        // Tick the jump-out animations (issue #4). When the player's
        // jump-out finishes, the beacon actually changes and the arrival
        // animation plays at the new beacon. When the enemy's finishes, the
        // ship is finally removed.
        if (playerJumpOut > 0) {
            playerJumpOut = Math.max(0f, playerJumpOut - delta / JUMP_OUT_TIME);
            if (playerJumpOut == 0 && jumpOutTarget != null) {
                Beacon target = jumpOutTarget;
                jumpOutTarget = null;
                setCurrentBeacon(target);
                leaveCrewLostInJump();

                // Auto-save on arrival (after the beacon change has fully
                // resolved), so a force-close can only cost the player the
                // current beacon, like vanilla FTL.
                mainGame.writeRunSave();
            }
        }

        if (enemyJumpOut > 0) {
            enemyJumpOut = Math.max(0f, enemyJumpOut - delta / JUMP_OUT_TIME);
            if (enemyJumpOut == 0) {
                IEvent jumpEvent = enemyJumpEvent;
                enemyJumpEvent = null;
                setEnemy(null);
                currentBeacon.setShip(null);

                if (jumpEvent != null) {
                    showEventDialogue(jumpEvent.resolve(), Random.Default.nextInt());
                }
            }
        }

        // Tick the beacon-arrival animation; the deferred arrival dialogues
        // only show once it's done (issue #4).
        if (playerFlyIn > 0) {
            playerFlyIn = Math.max(0f, playerFlyIn - delta / ARRIVAL_TIME);
        }

        if (arrivalEventsPending && playerFlyIn <= 0 && !isPaused()) {
            arrivalEventsPending = false;
            if (arrivalShowBeaconEvent) {
                arrivalShowBeaconEvent = false;
                showEventDialogue(currentBeacon.getEvent(), currentBeacon.getEnvironmentSeed());
            }
            if (arrivalEliteEvent != null) {
                Event eliteEvent = arrivalEliteEvent;
                arrivalEliteEvent = null;
                showEventDialogue(eliteEvent, Random.Default.nextInt());
            }
        }

        Input in = container.getInput();

        // For debugging, this lets you either step or fast-forward through time.
        // Don't do this in response to typing on the debug console, though.
        if (!debugConsoleVisible) {
            HotkeyButton fastForwardButton = reverseHotkeyBindings.get(getHotkeyManager().getKeyFastForward());
            HotkeyButton stepButton = reverseHotkeyBindings.get(getHotkeyManager().getKeyFrameStep());

            if (fastForwardButton != null && in.isKeyDown(fastForwardButton.getKeyID())) {
                updateGameState(delta * 4);
            }
            if (fastForwardButton != null && in.isKeyPressed(stepButton.getKeyID())) {
                updateGameState(0.01f);
            }
        }

        shipUI.updateAlways(delta);

        hoveredRoom = null;

        // Don't touch sounds in automated tests
        if (content.sounds instanceof RealSoundManager sounds) {
            sounds.updateLoopedSounds(isPaused());
            sounds.setCombatMusic(isInDanger());
            sounds.updateMusic(delta);
            sounds.setSoundEffectVolume(mainGame.getProfile().getSoundVolume());
            sounds.setMusicVolume(mainGame.getProfile().getMusicVolume());
        }

        HotkeyButton consoleButton = reverseHotkeyBindings.get(getHotkeyManager().getKeyDevConsole());
        if (consoleButton != null && in.isKeyPressed(consoleButton.getKeyID())) {
            debugConsoleVisible = !debugConsoleVisible;

            // Clear out any pending key presses, so keys pressed while
            // the console is open don't have an effect once it's closed.
            in.clearInputPressedRecord();
        }

        if (debugConsoleVisible) {
            getDebugConsole().update(container, delta);
        }

        while (!queuedHotkeys.isEmpty()) {
            dispatchHotkey(queuedHotkeys.remove(0), in);
        }

        // Escape is special, it's not a hotkey and can't be rebound.
        if (in.isKeyPressed(Input.KEY_ESCAPE)) {
            shipUI.escapePressed();
        }

        boolean rightClicked = false;

        for (int i = 0; i < 3; i++) {
            boolean prev = mouseDownPrev[i];
            boolean now = in.isMouseButtonDown(i);

            // Block mouse input while the debug console is open, to avoid
            // accidentally clicking on something under the console.
            if (debugConsoleVisible) {
                now = false;
            }

            if (now && !prev) {
                if (i == Input.MOUSE_RIGHT_BUTTON) {
                    clickEvent = null;
                    rightClicked = true;
                }

                if (i == Input.MOUSE_LEFT_BUTTON) {
                    pressClickEvent = clickEvent;
                    pressClickedRoom = false;
                    pressConsumedUi = false;
                }

                shipUI.mouseClick(i, in.getMouseX(), in.getMouseY(), playerShipOffset);

                if (i == Input.MOUSE_LEFT_BUTTON) {
                    pressConsumedUi = shipUI.getLastClickConsumedUi();
                }
            } else if (prev && !now) {
                shipUI.mouseUp(i, in.getMouseX(), in.getMouseY(), playerShipOffset);

                // Tap on empty space while a weapon/system picker is armed:
                // cancel it, like the iPad port (and like the right-click
                // path above on desktop). A tap that hit a targetable room
                // already fired roomClicked (pressClickedRoom); a tap that
                // hit UI was consumed (pressConsumedUi); and a tap that
                // armed a DIFFERENT picker left a new listener in
                // clickEvent - none of those cancel here.
                if (i == Input.MOUSE_LEFT_BUTTON && PlatformSpecific.INSTANCE.isTouchUi()
                        && clickEvent != null && clickEvent == pressClickEvent
                        && !pressClickedRoom && !pressConsumedUi) {
                    clickEvent = null;
                }
            }
            mouseDownPrev[i] = now;
        }

        shipUI.updateUI(in.getMouseX(), in.getMouseY(), playerShipOffset);

        // Figure out when the player right-clicks
        // an enemy room - this is used for controlling boarders.
        if (rightClicked && enemy != null) {
            tempPoint.setX(container.getInput().getMouseX());
            tempPoint.setY(container.getInput().getMouseY());
            convertScreenToEnemyShip(tempPoint);
            enemy.screenPosToShipPos(tempPoint);

            RoomPoint rp = enemy.shipToRoomPos(tempPoint);
            if (rp != null) {
                shipUI.enemyRoomRightClicked(rp.getRoom(), enemy);
            }
        }

        updateClickEvent(container);

        // Hammer away at the serialisation logic, if that flag is set.
        // Only do it while un-paused, since we can't properly use
        // the console if we're constantly reloading.
        if (debugFlags.getContinuousSaveLoad().getSet() && !isPaused()) {
            mainGame.doSaveLoadGame();
        }
    }

    @Nullable
    @Override
    public Cursor getCurrentCursor() {
        return shipUI.getCurrentCursor();
    }

    private void updateClickEvent(GameContainer container) {
        // Handle stuff like weapon targeting where the player
        // highlights a room on the enemy (or their) ship.
        if (clickEvent == null)
            return;

        // Hovering over the enemy
        if (enemy != null && enemyInteriorVisible) {
            tempPoint.setX(container.getInput().getMouseX());
            tempPoint.setY(container.getInput().getMouseY());
            convertScreenToEnemyShip(tempPoint);
            enemy.screenPosToShipPos(tempPoint);

            RoomPoint rp = enemy.shipToRoomPos(tempPoint);
            if (rp != null)
                hoveredRoom = rp.getRoom();
        }

        // Hovering over the player
        tempPoint.setX(container.getInput().getMouseX());
        tempPoint.setY(container.getInput().getMouseY());
        convertScreenToPlayerShip(tempPoint);
        player.screenPosToShipPos(tempPoint);

        RoomPoint rp = player.shipToRoomPos(tempPoint);
        if (rp != null)
            hoveredRoom = rp.getRoom();

        if (hoveredRoom != null && !clickEvent.canTargetRoom(hoveredRoom)) {
            hoveredRoom = null;
        }

        if (hoveredRoom != null && clickEvent != null && mouseDownPrev[Input.MOUSE_LEFT_BUTTON]) {
            var prev = clickEvent;
            clickEvent = null;
            pressClickedRoom = true;
            prev.roomClicked(hoveredRoom, container);
        }
    }

    private void dispatchHotkey(Hotkey key, Input in) {
        if (key.getId().equals(VanillaHotkeys.PAUSE))
            paused = !paused;

        boolean shiftPressed = in.isKeyDown(Input.KEY_LSHIFT);
        boolean ctrlPressed = in.isKeyDown(Input.KEY_LCTRL) || in.isKeyDown(Input.KEY_RCTRL);
        for (int i = 0; i < VanillaHotkeys.WEAPON_SLOTS.size(); i++) {
            if (key.getId().equals(VanillaHotkeys.WEAPON_SLOTS.get(i))) {
                shipUI.weaponHotkeyPressed(i, shiftPressed, ctrlPressed);
            }
        }
        if (key.getId().equals(VanillaHotkeys.WEAPON_AUTOFIRE_TOGGLE)) {
            shipUI.toggleAutofireArm();
        }
        // TODO drone hotkeys

        shipUI.hotkeyPressed(key, in);
    }

    @Override
    public void render(@NotNull GameContainer container, @NotNull Graphics g) throws SlickException {
        g.clear(Colour.black);

        // Screen shake (GitHub issue #31): jitter the whole view - ships
        // and HUD alike - while the shake decays to stillness.
        g.pushTransform();
        g.translate(pickShakeOffset(), pickShakeOffset());

        currentBeacon.getEnvironment(this).renderBackground(container, g);

        // Set the position of the player's ship, based on whether or not
        // there's also an enemy ship.
        if (enemy == null) {
            playerShipOffset.setX(350);
        } else if (enemy.isUsingBossUI()) {
            playerShipOffset.setX(150);
        } else {
            playerShipOffset.setX(200);
        }
        playerShipOffset.setY(170);

        // Get the player's ship away from the top UI
        g.pushTransform();
        g.translate(playerShipOffset.getX(), playerShipOffset.getY());

        // Touch weapon-targeting mode: shrink the player's ship about its
        // render origin (playerShipOffset) so the full-size enemy ship is
        // easier to aim at. Screen->ship conversions must divide by the
        // same scale - see convertScreenToPlayerShip().
        float playerShipScale = getPlayerShipRenderScale();
        if (playerShipScale != 1f) {
            g.scale(playerShipScale, playerShipScale);
        }

        // Issue #4: beacon arrival, like vanilla. Phase 1 - the ship is
        // small and mostly transparent while a glowing star sweeps the hull
        // from bow to stern and the ship fades in. Phase 2 - the star is
        // done, and the ship smoothly scales up to full size.
        float arrivalSweep = 0f;
        if (playerFlyIn > 0) {
            float p = 1f - playerFlyIn;                       // 0 -> 1
            float sweepFrac = Math.min(1f, p / ARRIVAL_SWEEP_END);
            arrivalSweep = sweepFrac * sweepFrac * (3f - 2f * sweepFrac);

            float scaleFrac = Math.max(0f, (p - ARRIVAL_SWEEP_END) / (1f - ARRIVAL_SWEEP_END));
            float scale = 0.12f + 0.88f * (scaleFrac * scaleFrac * (3f - 2f * scaleFrac));
            player.setRenderAlpha(0.15f + 0.85f * arrivalSweep);

            float centreX = player.getHullCentreX();
            float centreY = player.getHullCentreY();

            g.translate(centreX, centreY);
            g.scale(scale, scale);
            g.translate(-centreX, -centreY);
        }

        // Leaving ships play the same animation reversed (issue #4): they
        // scale down first, then the star sweeps back (stern -> bow) while
        // the ship fades out.
        float jumpOutSweep = 0f;
        if (playerJumpOut > 0) {
            float p = 1f - playerJumpOut;                     // 0 -> 1
            float centreX = player.getHullCentreX();
            float centreY = player.getHullCentreY();

            if (p < JUMP_OUT_SCALE_END) {
                float t = p / JUMP_OUT_SCALE_END;
                float smooth = t * t * (3f - 2f * t);
                float scale = 1f - 0.88f * smooth;

                g.translate(centreX, centreY);
                g.scale(scale, scale);
                g.translate(-centreX, -centreY);
            } else {
                float fade = (p - JUMP_OUT_SCALE_END) / (1f - JUMP_OUT_SCALE_END);
                float smooth = fade * fade * (3f - 2f * fade);
                jumpOutSweep = smooth;
                player.setRenderAlpha(1f - 0.85f * smooth);

                g.translate(centreX, centreY);
                g.scale(0.12f, 0.12f);
                g.translate(-centreX, -centreY);
            }
        }

        player.render(g, true, hoveredRoom);

        // The glowing star rides on top of the hull, unscaled.
        //
        // Arrival: small at the bow, largest amidships, gone before the
        // scale-up starts.
        if (playerFlyIn > 0 && arrivalSweep < 1f) {
            float starSize = player.getHullImage().getHeight()
                    * (0.2f + 1.6f * (float) Math.sin(Math.PI * arrivalSweep));
            float flareX = player.getHullRightX()
                    + (player.getHullLeftX() - player.getHullRightX()) * arrivalSweep;
            float centreY = player.getHullCentreY();
            float alpha = 0.55f + 0.45f * (float) Math.sin(Math.PI * arrivalSweep);

            jumpFlare.draw(flareX - starSize / 2f, centreY - starSize / 2f,
                    starSize, starSize, new Colour(1f, 1f, 1f, alpha));
        }

        // Jump-out: sweeps back the other way (stern -> bow) during the
        // fade-out phase.
        if (playerJumpOut > 0 && jumpOutSweep > 0f) {
            float starSize = player.getHullImage().getHeight()
                    * (0.2f + 1.6f * (float) Math.sin(Math.PI * jumpOutSweep));
            float flareX = player.getHullLeftX()
                    + (player.getHullRightX() - player.getHullLeftX()) * jumpOutSweep;
            float centreY = player.getHullCentreY();
            float alpha = 0.55f + 0.45f * (float) Math.sin(Math.PI * jumpOutSweep);

            jumpFlare.draw(flareX - starSize / 2f, centreY - starSize / 2f,
                    starSize, starSize, new Colour(1f, 1f, 1f, alpha));
        }

        player.setRenderAlpha(1f);

        if (player.getWeapons() != null) {
            // Some modded ships don't have a weapons system
            player.renderTargeting(g, player.getWeapons().getSelectedTargets());
        }
        g.popTransform();

        shipUI.render(container, g);

        if (enemy != null) {
            // If the enemy ship is neutral but we still have crew inside,
            // allow the user to control and recover them.
            boolean anyLivingBoarders = enemy.hasCrewOwnedByShip(player);
            enemyInteriorVisible = enemyIsHostile || anyLivingBoarders;

            hostileShipUI.render(container, g, hoveredRoom, enemyInteriorVisible, enemyIsHostile);
        }

        // Draw the ASB HUD danger icon + warning banner (issue #77).
        asb.renderWarnings(g);

        // Boss HUD warnings (the flagship's "POWER SURGE DETECTED").
        if (enemy != null && enemy.getBoss() != null)
            enemy.getBoss().drawWarnings(g);

        // Draw the paused text before the UI, so the UI goes on top.
        if (paused) {
            Image pauseImg = getImg("img/Text_pause2.png");
            int imgY = container.getHeight() - 193;
            int imgX = container.getWidth() / 2 - pauseImg.getWidth() / 2;
            pauseImg.draw(imgX, imgY);

            String pauseKey = getButtonNameForHotkey(VanillaHotkeys.PAUSE, "<unbound>");
            String pauseText = getTranslator().get("paused_text").replace("\\1", pauseKey);
            pauseFont.drawStringCentred(
                    container.getWidth() / 2f, imgY + 11 + 53,
                    0,
                    pauseText, Constants.PAUSE_TEXT_COLOUR
            );
        }

        // Draw solar flares and pulsar pulses
        currentBeacon.getEnvironment(this).renderOverlay(container, g);

        shipUI.renderMenus(container, g);

        if (debugConsoleVisible) {
            g.setTooltip(null);
            getDebugConsole().render(container, g);
        }

        // Render the tooltip
        ITooltipProvider tooltip = g.getTooltip();

        if (tooltip != null) {
            Input in = container.getInput();

            if (shipUI != null && shipUI.getPowerPopupOpen()) {
                // While the touch power popup is open, the tooltip would
                // otherwise draw at the tap position and cover the +/-
                // buttons - put it at the right-middle of the screen.
                tooltip.drawTooltip(g,
                        container.getWidth() - 220, container.getHeight() / 2,
                        tooltip != lastFameTooltip,
                        container.getWidth(), container.getHeight()
                );
            } else if (PlatformSpecific.INSTANCE.isTouchUi() && isTouchTargeting()
                    && hostileShipUI != null && hostileShipUI.getBoxScreenLeft() > 0) {
                // On touch the cursor stays where the weapon (or teleporter
                // etc) button was tapped, so its description shows up while
                // aiming. Keep it left of the enemy box, over the shrunken
                // player ship, so it can still be read without covering the
                // rooms being aimed at. The tooltips keep themselves 40px
                // inside the screen width they're given.
                tooltip.drawTooltip(g,
                        in.getMouseX(), in.getMouseY(),
                        tooltip != lastFameTooltip,
                        hostileShipUI.getBoxScreenLeft() + 40 - 8, container.getHeight()
                );
            } else {
                tooltip.drawTooltip(g,
                        in.getMouseX(), in.getMouseY(),
                        tooltip != lastFameTooltip,
                        container.getWidth(), container.getHeight()
                );
            }
        }
        lastFameTooltip = tooltip;

        // The crew station save/load feedback message draws above the
        // tooltips: it appears just below the station buttons, exactly
        // where a button's tooltip sits while the cursor rests there -
        // which on touch is always the case after tapping the button.
        shipUI.drawCrewStationMessage(g);

        g.popTransform();
    }

    /**
     * Add a screen shake, like vanilla plays when the player's hull takes
     * a hit. The strength is in pixels; hits close together stack up to a
     * cap, and the shake decays linearly back to stillness.
     */
    public void addScreenShake(float strength) {
        if (strength <= 0f)
            return;

        shakeStrength = Math.min(shakeStrength + strength, SCREEN_SHAKE_MAX);
        shakeTimer = SCREEN_SHAKE_TIME;
    }

    /**
     * A random shake offset for this frame, decaying linearly to zero.
     */
    private float pickShakeOffset() {
        if (shakeTimer <= 0f || shakeStrength <= 0f)
            return 0f;

        return (Random.Default.nextFloat() * 2f - 1f) * shakeStrength * (shakeTimer / SCREEN_SHAKE_TIME);
    }

    /**
     * Update the in-game state.
     * <p>
     * This is only public so that automated tests can call it - it should
     * NOT be called elsewhere from the main code.
     */
    public void updateGameState(float dt) {
        currentBeacon.getEnvironment(this).update(dt);

        // Tick the Anti-Ship Battery hazard (issue #77).
        asb.update(dt);

        if (shipUI != null)
            shipUI.update();

        player.update(dt);

        updatePlayerCrew();

        checkForGameOver();

        if (enemy != null) {
            enemy.update(dt);

            // Boss hazards, such as the flagship's stage-2 Power Surge
            // (GitHub issue #176), tick on game time.
            if (enemy.getBoss() != null)
                enemy.getBoss().update(dt);

            // Since we try and limit direct communications between
            // the ships, pass information about the cloak status back
            // and forth here.
            player.setOpponentCloakActive(enemy.isCloakActive());
            enemy.setOpponentCloakActive(player.isCloakActive());

            if (enemyIsHostile) {
                enemyAI.update(dt);
            }

            if (enemy.isGone()) {
                // Be sure to check if the enemy is still hostile, if we've
                // already killed their crew we can't get a second lot of
                // rewards if they later blow up.
                if (enemy.getSpec() != null && enemyIsHostile) {
                    IEvent event = enemy.getSpec().getDestroyed();
                    if (event != null)
                        showEventDialogue(event.resolve(), Random.Default.nextInt());
                }

                // Vanilla counts ships defeated by reducing their hull (or
                // crew) to zero, but NOT the flagship's phases (wiki,
                // Score). enemyIsHostile also guards against counting a ship
                // that was already crew-killed (its derelict can later blow
                // up).
                if (enemyIsHostile && enemy.getBoss() == null) {
                    scoreShipsDefeated++;
                }

                if (enemy.getBoss() != null) {
                    enemy.getBoss().bossShipKilled(enemy);
                }

                setEnemy(null);
                currentBeacon.setShip(null);

                // At this point enemy may be null if they
                // were destroyed, so we can't use that any more.
                // Just returning here keeps things simple.
                return;
            }

            Float escapeTimer = enemy.getEscapeTimer();
            if (escapeTimer != null && escapeTimer <= 0f) {
                // Play the jump-away animation; the update() enemyJumpOut
                // machine removes the ship (and shows the got-away event)
                // once it finishes (issue #4).
                hostileShipUI.startFlyOut();
                enemyJumpEvent = enemy.getSpec() == null ? null : enemy.getSpec().getGotaway();
                enemyJumpOut = 1f;

                return;
            }

            // Check if the enemy crew is dead (including any aboard the player ship).
            // Note we check the crew owners, so that mind-controlling the last
            // crew doesn't break it.
            checkCrewKillDefeat();
        } else {
            player.setOpponentCloakActive(false);
        }

        if (!isInDanger() && !arrivalEventsPending) {
            // If the player isn't fighting a ship, there are no boarders, and they're not
            // in a dangerous environment (eg, an asteroid field) then let them jump instantly.
            // The pending-event check closes the arrival window (GitHub issue #145): the
            // beacon's event is about to spawn its ship or hazard, and vanilla - whose loop
            // is frozen while the event dialogue is up - never charges through that moment.
            player.setFtlChargeProgress(1);

            // Out of danger, vanilla makes the cloak, mind control, backup
            // battery and crew teleporter available again straight away
            // (wiki: Backup Battery - "If you are not IN DANGER and Backup
            // Battery runs out, it becomes instantly available again ...
            // just like Cloaking or Mind Control"; Crew Teleporter - "When
            // your ship is not in danger, the cooldown is reset instantly").
            for (AbstractSystem system : player.getSystems()) {
                if (system instanceof Cloaking || system instanceof MindControl
                        || system instanceof BackupBattery || system instanceof Teleporter) {
                    system.clearCooldown();
                }
            }
        }
    }

    // Issue #4: when arriving at a beacon the game pauses while the ship
    // materialises: a glowing star sweeps from bow to stern as the ship
    // fades in, then it smoothly scales up to full size. playerFlyIn goes
    // from 1 (just arrived) to 0 (done).
    private float playerFlyIn = 0f;
    private boolean arrivalEventsPending = false;

    // Screen shake state (GitHub issue #31) - cosmetic, never serialised.
    private float shakeTimer = 0f;
    private float shakeStrength = 0f;
    private boolean arrivalShowBeaconEvent = false;
    private Event arrivalEliteEvent;

    // The CREW_STUCK event, resolved when a stranded boarding party is
    // rescued (rescueStuckBoarders) while another dialogue is open - shown
    // once that dialogue closes (see the check in update()). Transient and
    // never saved: the crew themselves are already home, so losing this to
    // a save only skips the explanatory text.
    private Event pendingCrewStuck;
    public Image jumpFlare;   // issue #4: shared by the arrival and jump-away animations
    private static final float ARRIVAL_TIME = 1.4f;

    // The reverse animation when the player jumps away (issue #4): the ship
    // scales down while the star sweeps back (stern -> bow) and it fades
    // out. When it finishes, the beacon actually changes.
    private float playerJumpOut = 0f;
    private Beacon jumpOutTarget;

    // Player crew abandoned by a jump (GitHub issue #98, the "Are you sure?
    // Your crew is still aboard the enemy ship." confirm). Filled by
    // beginJumpOut (the player-jump choke point); removed once the beacon
    // actually changes, so any game-over check fires at the NEW beacon like
    // vanilla ("the clone bay will not revive them" - removeFromShip
    // bypasses the death pipeline entirely). Transient, never serialised.
    final ArrayList<LivingCrew> crewLostInJump = new ArrayList<>();

    /**
     * Removes the crew abandoned by the last jump. Called right after
     * setCurrentBeacon at both jump-completion sites.
     */
    private void leaveCrewLostInJump() {
        if (crewLostInJump.isEmpty())
            return;

        for (LivingCrew crew : crewLostInJump)
            crew.removeFromShip();
        crewLostInJump.clear();
    }
    private static final float JUMP_OUT_TIME = 1.2f;

    /** How long the sped-up game updates may take per frame (see update). */
    private static final long SPEED_STEP_BUDGET_NS = 25_000_000L;

    // The average number of game steps per frame recently achieved at the
    // selected game speed. Lower than the selected speed on a device too
    // slow for it.
    private float effectiveGameSpeed = 1f;

    public float getEffectiveGameSpeed() {
        return effectiveGameSpeed;
    }

    private static final float JUMP_OUT_SCALE_END = 0.35f;

    // Same animation for an enemy ship jumping away mid-combat.
    private float enemyJumpOut = 0f;
    private IEvent enemyJumpEvent;

    // Fraction of the animation spent on the star sweep + fade-in; the
    // remainder is the ship's scale-up.
    private static final float ARRIVAL_SWEEP_END = 0.65f;

    /**
     * How much the player's ship is drawn shrunken by while the touch
     * weapon-targeting mode is active (see getPlayerShipRenderScale).
     */
    private static final float TARGETING_SHIP_SCALE = 0.7f;

    // Screen shake (GitHub issue #31): vanilla jitters the view when the
    // player's hull takes a hit. The strength scales with the damage and
    // decays linearly to stillness. By-eye tuning values (amplified after
    // first-round feedback: 0.5px/damage was imperceptible).
    private static final float SCREEN_SHAKE_TIME = 0.35f;
    private static final float SCREEN_SHAKE_MAX = 12f;

    /**
     * How much shake a point of hull damage adds, in pixels.
     * (Public: Ship.damage triggers the shake and scales it by the hit.)
     */
    public static final float SCREEN_SHAKE_PER_DAMAGE = 1.5f;

    public void setCurrentBeacon(Beacon currentBeacon) {
        boolean beaconChanged = this.currentBeacon == null || this.currentBeacon != currentBeacon;

        // Leaving a boss fight mid-stage: keep the ship. Vanilla preserves the
        // flagship's damage and surviving crew between retreats - only a
        // destroyed stage rebuilds it (GitHub issue #86).
        if (enemy != null && enemy.getBoss() != null) {
            enemy.resetAfterJump();
            enemy.getBoss().stashShip(enemy);
        }

        if (this.currentBeacon == null || this.currentBeacon.getSector() != currentBeacon.getSector()) {
            SectorType sectorType = currentBeacon.getSector().getType();
            lootPool = new LootPool(blueprintManager, sectorType);

            // Add any quests we didn't have time for last time (the ones
            // the sector's layout hasn't placed already, like vanilla). Like
            // vanilla, the ones that still don't fit (eg a sector that's all
            // nebula) wait for the next sector, up to sector 7.
            Sector newSector = currentBeacon.getSector();
            ArrayList<Event> stillDelayed = new ArrayList<>();
            for (Event quest : delayedQuests) {
                if (newSector.getPlacedQuests().contains(quest))
                    continue;
                if (!newSector.addQuest(currentBeacon, quest, true) && newSector.getSectorNumber() < 6)
                    stillDelayed.add(quest);
            }
            delayedQuests.clear();
            delayedQuests.addAll(stillDelayed);

            // Switch to the new sector's music
            loadSectorMusic(sectorType);

            // Distraction Buoys: "Leaves a false signal at sector start to
            // delay Rebels 1 jump" - no pursuit on the sector's first jump.
            // Not in the last stand (wiki, Augmentations), whose fleet
            // works differently, nor when just reloading a save (the
            // modifier is saved).
            Sector sector = currentBeacon.getSector();
            if (player != null && !isCurrentlyLoadingSave && !sector.isLastStand()
                    && player.hasAugment(AugmentBlueprint.DISTRACTION_BUOYS)) {
                sector.setFleetAdvanceModifier(sector.getFleetAdvanceModifier() - 1);
            }
        }

        this.currentBeacon = currentBeacon;

        // The score counts every beacon arrival, including re-visits, but
        // not rebel-fleet-controlled beacons - and never while restoring a
        // save, which is just re-entering the beacon the run was saved at
        // (vanilla's loader raises game+0x1245 to suppress the same count).
        if (!isCurrentlyLoadingSave && !currentBeacon.isOvertaken()) {
            scoreBeaconsVisited++;
        }

        // Keep track of which sectors we visit, to show on the sector map UI.
        GameMap.SectorInfo sectorInfo = currentBeacon.getSector().getInfo();
        if (!visitedSectors.contains(sectorInfo)) {
            visitedSectors.add(sectorInfo);
        }

        setEnemyIsHostile(true);
        setEnemy(currentBeacon.getShip());

        // This is called for the first beacon before the player is created.
        if (player != null) {
            // Make the store button appear and disappear.
            // (No UI in automated tests - everything else here is already
            // null-guarded for the same reason.)
            if (shipUI != null)
                shipUI.updateButtons();

            // Cancel pending weapon targeting - the fight it belonged to
            // doesn't survive the jump (GitHub issue #55).
            if (shipUI != null) {
                shipUI.onJump();
            }

            player.resetAfterJump();
            if (currentBeacon.getState() == Beacon.State.UNVISITED) {
                // Deferred until the arrival animation finishes (issue #4).
                arrivalShowBeaconEvent = true;
            }
        }

        // Spawn in a new rebel elite every jump for overtaken beacons
        if (currentBeacon.getState() == Beacon.State.OVERTAKEN) {
            // See doc/sector-map for information on these events

            String eventName;

            if (currentBeacon.isExit()) {
                eventName = "FLEET_EASY_BEACON";
                if (difficulty != Difficulty.EASY) {
                    // This is correct - use _DLC for non-easy difficulties!
                    eventName += "_DLC";
                }
            } else {
                eventName = "FLEET_EASY";

                if (currentBeacon.getEnvironmentType() == Beacon.EnvironmentType.NEBULA) {
                    eventName += "_NEBULA";
                } else if (enableAdvancedEdition) {
                    eventName += "_DLC";
                }
            }

            Event event = eventManager.get(eventName).resolve();
            arrivalEliteEvent = event;
        }

        // If the flagship is here, spawn it in. Doing this last overwrites
        // the rebel elite that's already been spawned.
        trySpawnBoss();

        currentBeacon.setVisited(true);

        // Fly the ship in, like vanilla does when arriving at a beacon
        // (this includes the first beacon of a run and loading a game).
        // Fly the ship in, like vanilla does when arriving at a beacon
        // (this includes the first beacon of a run and loading a game).
        if (beaconChanged) {
            // The ASB state is beacon-level (issue #77) - a new beacon
            // means an unarmed battery until an event arms it again.
            asb.disarm();

            playerFlyIn = 1f;

            // Arrival chime (issue #16), timed with the arrival animation.
            FTLSound arrive = getSounds().getSampleOrWarn("jumpArrive");
            if (arrive != null) {
                arrive.play();
            }

            arrivalEventsPending = arrivalShowBeaconEvent || arrivalEliteEvent != null;
        }
    }

    /**
     * Play the jump-out animation (issue #4), then switch to the target
     * beacon - where the arrival animation plays. Used when the player
     * jumps to a beacon from the star map.
     */
    public void beginJumpOut(Beacon target) {
        // One jump at a time (GitHub issue #145): vanilla's jumps are
        // instant, so there is no window in which a second jump could be
        // requested - here the jump-out/arrival animations create one, and
        // honouring the request would skip a beacon (or a sector) entirely.
        // The jump map can't be opened while an animation plays
        // (PlayerShipUI.openJumpMap gates on this), so a request here means
        // a stale window or a debug path - ignore it.
        if (isJumpAnimationPlaying())
            return;

        // Crew still aboard the enemy ship are lost when we jump away
        // (issue #98). Recorded here - the single player-jump choke point,
        // covering both beacon jumps and sector exit (the sector map can
        // still be cancelled after the confirm, and cancelling loses
        // nothing) - then removed by leaveCrewLostInJump once the beacon
        // actually changes.
        if (enemy != null) {
            for (AbstractCrew c : enemy.getCrew()) {
                if (c instanceof LivingCrew living && living.getOwnerShip() == player
                        && !crewLostInJump.contains(living))
                    crewLostInJump.add(living);
            }
        }

        jumpOutTarget = target;
        playerJumpOut = 1f;

        // The jump-away whoosh (issue #16).
        FTLSound leave = getSounds().getSampleOrWarn("jumpLeave");
        if (leave != null) {
            leave.play();
        }
    }

    /**
     * True while the player's jump-out or arrival animation (or an enemy's
     * jump-out) is playing (issue #4's animations). Vanilla's jumps are
     * instant, so no UI may start another jump inside these windows
     * (GitHub issue #145).
     */
    public boolean isJumpAnimationPlaying() {
        return playerFlyIn > 0 || playerJumpOut > 0 || enemyJumpOut > 0;
    }

    /**
     * Pass a turn without jumping, with the last stand's WAIT button: the
     * fleet (and the flagship) moves on, and if the flagship comes to this
     * beacon the fight starts.
     */
    public void waitAtCurrentBeacon() {
        advanceFleet();
        trySpawnBoss();

        // Waiting at a repair station repairs and resupplies again, as in
        // vanilla (its event has <repair/>) - unless the flagship is here
        // or the fleet has taken the beacon.
        Event event = currentBeacon.getEvent();
        if (enemy == null && !currentBeacon.isOvertaken() && event.isLastStandRepair()) {
            showEventDialogue(event, Random.Default.nextInt());
        }
    }

    private void trySpawnBoss() {
        BossManager boss = currentBeacon.getSector().getBosses().stream()
                .filter(thisBoss -> thisBoss.getBeacon() == currentBeacon)
                .findFirst().orElse(null);

        // No boss at this beacon?
        if (boss == null) {
            return;
        }

        // If there's a ship at the current beacon, get rid of it. This avoids
        // it sticking around after the flagship leaves, and saves space
        // in the serialised game.
        // Note the flagship isn't marked as belonging to a beacon, since it's
        // generated whenever the player jumps there.
        currentBeacon.setShip(null);

        setEnemy(boss.createShip());
        setEnemyIsHostile(true);
    }

    /**
     * Switch to using a new sector's music.
     * <p>
     * This switches to the start of the first track in this sector, so it
     * shouldn't be called unless there's a new sector.
     */
    private void loadSectorMusic(SectorType type) {
        getSounds().switchMusicList(getSectorTracks(type));
    }

    /**
     * Resolve a sector's soundtrack names into their MusicSpecs.
     */
    private List<MusicSpec> getSectorTracks(SectorType type) {
        return type.getSoundtracks().stream()
                .map(name -> getSounds().getTrack(name))
                .collect(java.util.stream.Collectors.toList());
    }

    public void loadEventShip(Event event) {
        if (event.getLoadShipName() != null) {
            EnemyShipSpec spec = eventManager.getShip(event.getLoadShipName());
            int sector = currentBeacon.getSector().getSectorNumber();
            setEnemy(content.generator.buildShip(this, spec, sector, difficulty, null));

            // Ships aren't hostile by default
            setEnemyIsHostile(false);
        }
        Boolean hostileState = event.getLoadShipHostile();
        if (hostileState != null) {
            this.currentBeacon.setShip(hostileState ? enemy : null);
            setEnemyIsHostile(hostileState);

            // A battle just started at this beacon - save now so a process
            // kill mid-fight resumes with the enemy present (GitHub issue
            // #43). Vanilla saves at least this often.
            if (hostileState && mainGame != null) {
                mainGame.writeRunSave();
            }
        }

        // Arm the Anti-Ship Battery for events with a PDS environment
        // (issue #77): the fleet-elite fights, the out-of-fuel fleet
        // encounter, the Lanius assist, PDS_TEST and the like. A new
        // hostile battle restarts the vanilla 15-20s warning cycle.
        ASBTarget asbTarget = event.getAsbTarget();
        if (asbTarget != null)
            asb.arm(asbTarget, Boolean.TRUE.equals(hostileState));
    }

    // For use by the debug console
    public void debugSpawnShip(EnemyShipSpec spec, Difficulty difficulty, int sector, int seed) {
        setEnemy(content.generator.buildShip(this, spec, sector, difficulty, seed));
        currentBeacon.setShip(enemy);
        setEnemyIsHostile(true);
    }

    private void setEnemy(Ship enemy) {
        this.enemy = enemy;

        // player=null when we're starting a new game, in which case enemy=null too.
        if (player != null) {
            player.enemyShipUpdated();
        }

        if (enemy != null) {
            enemyAI = new ShipAI(enemy, Objects.requireNonNull(player));
            // Don't create HostileShipUI in automated tests - it loads fonts,
            // which need a GL context (rendering never runs in tests).
            if (!isRunningAutomatedTest()) {
                hostileShipUI = new HostileShipUI(this, enemy);
            }
            enemy.enemyShipUpdated();
        } else {
            enemyAI = null;
            hostileShipUI = null;
        }

        // Update the drones system, as drones may need to disappear
        // when the enemy ship is changed.
        // Note the player won't be set by now, in the case of the first beacon.
        if (player != null && player.getDrones() != null) {
            player.getDrones().enemyShipUpdated();
        }

        // Turn off any drones flying around the player's ship if they belong
        // to a now-gone ship.
        if (player != null) {
            for (AbstractExternalDrone drone : player.getExternalDrones()) {
                if (isShipPresent(drone.getOwnerShip()))
                    continue;

                drone.setPowered(false);
            }
        }
    }

    /**
     * Fire the crew-kill defeat (deadCrew event, or the flagship automation)
     * when the enemy ship has no living crew left. Runs every update - it's
     * public so that automated tests can call it directly.
     */
    public void checkCrewKillDefeat() {
        // A dead hull takes precedence: destroying a ship kills its crew
        // as a side effect, and without this guard the crew-kill defeat
        // (deadCrew event + derelict) would fire mid-gib-animation and
        // the destroyed-rewards path (which checks enemyIsHostile) would
        // never run. The derelict is only for when the hull survives.
        if (enemy == null || !enemyIsHostile || enemy.isDead())
            return;

        boolean anyCrewLeft = enemy.hasCrewOwnedByShip(enemy);
        boolean anyBoardersLeft = player.hasCrewOwnedByAnyOtherShip();

        // A functioning clonebay keeps the fight going - the crew-kill defeat
        // only fires once the clonebay is destroyed (or absent). GitHub issue
        // #76, per the wiki's Boarding/Clone Bay pages.
        Clonebay clones = enemy.getClonebay();
        boolean clonebayOperational = clones != null && !clones.getBroken();

        if (!anyCrewLeft && !anyBoardersLeft && !clonebayOperational && !enemy.isAutoScout() && !enemy.isAutomated() && enemyIsHostile) {
            if (enemy.getBoss() != null) {
                // Vanilla: killing the flagship's crew doesn't defeat it -
                // "the AI took control" (the BOSS_AUTOMATED event): the ship
                // stays hostile, its undamaged systems count as manned and
                // damaged systems auto-repair (GitHub issue #84).
                enemy.setAutomated(true);
                Event event = eventManager.get("BOSS_AUTOMATED").resolve();
                showEventDialogue(event, Random.Default.nextInt());
            } else {
                boolean deadCrewDialogueShown = false;
                if (enemy.getSpec() != null) {
                    IEvent event = enemy.getSpec().getDeadCrew();
                    if (event != null) {
                        showEventDialogue(event.resolve(), Random.Default.nextInt());
                        deadCrewDialogueShown = true;
                    }
                }

                // Vanilla: a boarding party stranded on the derelict by a
                // broken teleporter takes the enemy ship's shuttle home.
                rescueStuckBoarders(deadCrewDialogueShown);

                // A crew kill is a defeated ship (the flagship branch above
                // is not - its AI takes over instead).
                scoreShipsDefeated++;

                setEnemyIsHostile(false);

                // If we jump back, they shouldn't re-appear.
                // This also means there won't be a danger mark
                // on the map.
                currentBeacon.setShip(null);
            }
        }
    }

    /**
     * Vanilla behaviour (pinned from the exe's crew-kill defeat code plus
     * the wiki's Boarding/Crew Teleporter pages): when the enemy ship is
     * defeated while the player's teleporter is broken and there are no
     * crew left on the player ship to repair it, the boarding party takes
     * one of the enemy ship's shuttles home - they teleport into the
     * piloting room, and the CREW_STUCK event explains what happened.
     *
     * @param dialogueOpen true when the deadCrew rewards dialogue was just
     *                     opened, in which case the CREW_STUCK text queues
     *                     behind it instead of replacing it.
     */
    private void rescueStuckBoarders(boolean dialogueOpen) {
        // Vanilla reads the teleporter system's health and requires it to be
        // 0; a ship without the system at all reads as 0 there too.
        Teleporter teleporter = player.getTeleporter();
        if (teleporter != null && !teleporter.getBroken())
            return;

        // If anyone is home they could repair the teleporter and recall the
        // boarding party normally, so vanilla leaves them be.
        if (player.hasCrewOwnedByShip(player))
            return;

        // Land in the piloting room (vanilla GetSystemRoom(6)). Every
        // vanilla ship has piloting; the fallback is for modded layouts.
        Room dest = null;
        if (player.getPiloting() != null)
            dest = player.getPiloting().getRoom();
        if (dest == null)
            dest = player.getRooms().get(0);

        boolean anyStranded = false;
        for (AbstractCrew crew : enemy.getCrew()) {
            // Dying crew finish dying where they are - the clone bay still
            // catches them (the derelict's hull keeps updating).
            if (!(crew instanceof LivingCrew) || crew.getCurrentAction() == AbstractCrew.Action.DYING)
                continue;

            LivingCrew living = (LivingCrew) crew;
            if (living.getOwnerShip() != player)
                continue;

            anyStranded = true;
            living.teleportAnimatedTo(dest);
        }
        if (!anyStranded)
            return;

        Event crewStuck = eventManager.get("CREW_STUCK").resolve();
        if (dialogueOpen) {
            pendingCrewStuck = crewStuck;
        } else {
            showEventDialogue(crewStuck, Random.Default.nextInt());
        }
    }

    // This is, somewhat ironically, only used by the debug console itself.
    public void reloadDebugConsole() {
        debugConsole = null;
        debugConsoleVisible = false;
    }

    public void reloadDebugFlags() {
        debugFlags = new DebugFlagManager();
    }

    public boolean isInDanger() {
        if (enemy != null && enemyIsHostile)
            return true;

        if (!player.getIntruders().isEmpty())
            return true;

        return currentBeacon.getEnvironmentType().isDangerous();
    }

    /**
     * Add a quest event marker, as required by an event.
     */
    @NotNull
    public QuestAddResult addQuest(Event questEvent) {
        Sector sector = currentBeacon.getSector();
        boolean wasAdded = sector.addQuest(currentBeacon, questEvent, false);

        if (wasAdded) {
            return QuestAddResult.CURRENT_SECTOR;
        } else if (sector.getSectorNumber() >= 6) {
            // If we're on sector 7 (6 when zero-indexed) or later,
            // the quest is skipped as we shouldn't put quests into
            // the last stand.
            return QuestAddResult.TOO_LATE;
        } else {
            delayedQuests.add(questEvent);
            return QuestAddResult.NEXT_SECTOR;
        }
    }

    /**
     * Save the entire game state to a new XML document.
     * <p>
     * This can then be trivially serialised, and loaded back into
     * a new {@link InGameState} instance.
     */
    public Document saveGameState() {
        Element root = new Element("xftlSaveGame");
        root.setAttribute("enableAE", Boolean.toString(enableAdvancedEdition));
        root.setAttribute("difficulty", difficulty.name());

        // The session counters behind the final score (GitHub issue #168).
        root.setAttribute("scoreScrap", Integer.toString(scoreScrapCollected));
        root.setAttribute("scoreBeacons", Integer.toString(scoreBeaconsVisited));
        root.setAttribute("scoreShips", Integer.toString(scoreShipsDefeated));
        root.setAttribute("scoreCrewHired", Integer.toString(scoreCrewHired));
        root.setAttribute("eventChoices", eventChoices.stream().map(String::valueOf).collect(Collectors.joining(",")));

        ObjectRefs refs = new ObjectRefs();
        Sector sector = currentBeacon.getSector();

        // Generate IDs for all known ships
        refs.register(player, "player");
        for (Beacon beacon : sector.getBeacons()) {
            refs.register(beacon.getShip(), "ship");
        }
        if (enemy != null && enemy.getBoss() != null) {
            refs.register(enemy, "bossShip");
        }
        boolean saveDefeatedEnemy = enemy != null && !enemyIsHostile && enemy.hasCrewOwnedByShip(player);
        if (saveDefeatedEnemy) {
            refs.register(enemy, "defeatedEnemy");
        }

        // Add the ID for the boss managers. We have to do this now, so the IDs
        // are available when we're writing the boss ship if there is one.
        for (BossManager boss : sector.getBosses()) {
            refs.register(boss, "boss");
        }

        // Vanilla state variables an imported vanilla save brought along
        for (Map.Entry<String, Integer> var : vanillaStateVars.entrySet()) {
            Element varElem = new Element("vanillaStateVar");
            varElem.setAttribute("name", var.getKey());
            varElem.setAttribute("value", Integer.toString(var.getValue()));
            root.addContent(varElem);
        }

        // If the player ship has a custom layout, save that.
        if (player.getCustomised() != null) {
            Element customLayout = new Element("customLayout");
            player.getCustomised().saveToXML(customLayout);
            root.addContent(customLayout);
        }

        // Serialise the player ship
        Element playerShip = new Element("playerShip");
        player.saveToXML(playerShip, refs);
        root.addContent(playerShip);

        // Serialise the flagship, as it's not stored at a beacon like normal ships.
        if (enemy != null && enemy.getBoss() != null) {
            Element flagshipElem = new Element("bossShip");
            enemy.saveToXML(flagshipElem, refs);
            root.addContent(flagshipElem);
        }

        // If there's a neutral ship with some player-owned crew in it, serialise it.
        // Once you crew-kill a ship it's not saved by the beacon, so without this
        // the ship would disappear if you save-loaded, taking your crew with it.
        if (saveDefeatedEnemy) {
            Element flagshipElem = new Element("defeatedEnemy");
            enemy.saveToXML(flagshipElem, refs);
            root.addContent(flagshipElem);
        }

        // Serialise the sector map (the one you access via exit beacons)
        Element mapXML = new Element("gameMap");
        gameMap.saveToXML(mapXML, refs);
        root.addContent(mapXML);

        // Serialise the sector
        Element sectorXML = new Element("currentSector");
        ObjectRefs sectorRefs = sector.saveToXML(sectorXML, refs);
        root.addContent(sectorXML);

        // Save the beacon the player is currently at - this is how
        // we'll know what enemy ship to load, we'll just use whatever
        // is at the same beacon.
        SaveUtil.INSTANCE.addRef(root, "currentBeacon", sectorRefs, currentBeacon);

        // Save the list of visited sectors, which is used by the sector map.
        Element visitedSectorsXML = new Element("visitedSectors");
        for (GameMap.SectorInfo visited : visitedSectors) {
            String ref = refs.get(visited);
            Element visitedElem = new Element("sectorInfo");
            visitedElem.setAttribute("idr", ref);
            visitedSectorsXML.addContent(visitedElem);
        }
        root.addContent(visitedSectorsXML);

        // If the player saves while they're currently in the event UI, save that.
        // (Automated tests have no UI - see isRunningAutomatedTest.)
        if (shipUI != null) {
            Element shipUiXML = new Element("shipUI");
            shipUI.saveToXML(shipUiXML, refs);
            root.addContent(shipUiXML);
        }

        return new Document(root);
    }

    private void loadGameState(Element root) {
        RefLoader refs = new RefLoader();

        // Restore the score counters (GitHub issue #168). Saves written by
        // older builds do not have them, so default to zero.
        String scoreScrap = root.getAttributeValue("scoreScrap");
        if (scoreScrap != null)
            scoreScrapCollected = Integer.parseInt(scoreScrap);
        String scoreBeacons = root.getAttributeValue("scoreBeacons");
        if (scoreBeacons != null)
            scoreBeaconsVisited = Integer.parseInt(scoreBeacons);
        String scoreShips = root.getAttributeValue("scoreShips");
        if (scoreShips != null)
            scoreShipsDefeated = Integer.parseInt(scoreShips);
        String savedChoices = root.getAttributeValue("eventChoices");
        if (savedChoices != null && !savedChoices.isEmpty()) {
            eventChoices = Arrays.stream(savedChoices.split(",")).map(Integer::valueOf).toList();
        }
        String crewHired = root.getAttributeValue("scoreCrewHired");
        if (crewHired != null)
            scoreCrewHired = Integer.parseInt(crewHired);

        for (Element varElem : root.getChildren("vanillaStateVar")) {
            vanillaStateVars.put(varElem.getAttributeValue("name"), Integer.parseInt(varElem.getAttributeValue("value")));
        }

        // If the player ship has a custom layout, load that.
        Element customLayout = root.getChild("customLayout");
        EditableShip customised = null;
        if (customLayout != null) {
            customised = EditableShip.loadFromXML(customLayout);
        }

        // If there's another ship at this beacon, it's hostile.
        // Set this now so we can un-set it for crew-killed ships.
        enemyIsHostile = true;

        // Load the player ship
        Element playerShip = root.getChild("playerShip");
        player = deserialiseSingleShip(playerShip, refs, customised);

        // Load the flagship, if we're fighting it.
        Element flagshipElem = root.getChild("bossShip");
        Ship overrideCurrentBeacon = null;
        if (flagshipElem != null) {
            overrideCurrentBeacon = deserialiseSingleShip(flagshipElem, refs, null);
        }

        // Load a ship we crew-killed but still has our crew
        Element defeatedElem = root.getChild("defeatedEnemy");
        if (defeatedElem != null) {
            overrideCurrentBeacon = deserialiseSingleShip(defeatedElem, refs, null);
            enemyIsHostile = false;
        }

        // Load the game map. The sector needs to reference it's SectorInfo
        // objects, so we need a separate reference loader we can switch
        // to resolve mode before loading the sector.
        RefLoader mapRefLoader = new RefLoader();
        Element mapXML = root.getChild("gameMap");
        gameMap = new GameMap(content, mapXML, mapRefLoader);
        mapRefLoader.switchToResolveMode();

        // Load the current sector - it looks odd to have a floating constructor,
        // but we only need it to create the current beacon and register it with
        // the reference loader. We then use our normal trick of only referring
        // to the current beacon, and letting that imply the current sector.
        Element sectorXML = root.getChild("currentSector");
        new Sector(sectorXML, refs, this, mapRefLoader);

        // Automated tests have no UI (fonts/images need a GL context).
        if (!isRunningAutomatedTest()) {
            Element shipUiXML = root.getChild("shipUI");
            shipUI = new PlayerShipUI(player, this);
            shipUI.loadFromXML(shipUiXML, refs);
        }

        // This resolves any async-resolved object references.
        refs.switchToResolveMode();

        // Load the list of visited sectors, which is used by the sector map.
        for (Element visitedElem : root.getChild("visitedSectors").getChildren("sectorInfo")) {
            String ref = visitedElem.getAttributeValue("idr");
            GameMap.SectorInfo visited = mapRefLoader.resolve(GameMap.SectorInfo.class, ref);
            visitedSectors.add(visited);
        }

        // We can finally load out our current beacon.
        currentBeacon = SaveUtil.INSTANCE.getRefImmediate(root, "currentBeacon", refs, Beacon.class);
        Objects.requireNonNull(currentBeacon);
        if (shipUI != null) {
            shipUI.restoreVanillaRolls();
        }

        // Load in the previous enemy
        if (overrideCurrentBeacon != null) {
            setEnemy(overrideCurrentBeacon);
        } else {
            setEnemy(currentBeacon.getShip());
        }

        // We might have loaded a beacon with a store
        if (shipUI != null)
            shipUI.updateButtons();
    }

    /**
     * Deserialise a player or enemy ship.
     * <p>
     * This should only be used by deserialisation code, specifically
     * the player ship deserialisation in this class and the enemy ship
     * deserialisation in beacons.
     */
    public Ship deserialiseSingleShip(Element shipElement, RefLoader refs, EditableShip customised) {
        // Load the appropriate ship definition XML element from the blueprints
        String shipId = shipElement.getAttributeValue("shipId");

        String specId = shipElement.getAttributeValue("specId");
        EnemyShipSpec spec;
        if (specId.equals("null")) {
            spec = null;
        } else {
            spec = content.eventManager.getShip(specId);
        }

        ShipBlueprint blueprint = blueprintManager.getShip(shipId);

        // And use that to build and deserialise the ship
        // Note we pass in null as the boss - that'll be updated if this turns out to be a boss.
        Ship ship = new Ship(blueprint, this, customised, spec, null);
        ship.loadFromXml(shipElement, refs);

        String genSeed = shipElement.getAttributeValue("genSeed");
        if (genSeed != null) {
            ship.setGenerationSeed(Integer.parseInt(genSeed));
        }

        return ship;
    }

    @NotNull
    public Image getImg(String name) {
        Image img = content.images.get(name);
        if (img != null)
            return img;

        // This is just a way to access the image by a path, since we need
        // that for the missing animation.
        if (name.equals(Constants.MISSING_FILE_PATH))
            return getMissingImage();

        FTLFile file = df.getOrNull(name);
        if (file != null) {
            img = df.readImage(content.resourceContext, file);
        } else {
            System.out.printf("[WARN] Missing image: '%s'%n", name);
            img = getMissingImage();
        }
        content.images.put(name, img);
        return img;
    }

    /**
     * Loads an image if it's file exists, or returns null.
     * <p>
     * Try to avoid this if you can - normally image paths are specified in
     * some predictable way, so you shouldn't be guessing their names.
     */
    @Nullable
    public Image getImgIfExists(String name) {
        Image img = content.images.get(name);
        if (img != null)
            return img;

        FTLFile file = df.getOrNull(name);
        if (file == null)
            return null;

        img = df.readImage(content.resourceContext, file);
        content.images.put(name, img);
        return img;
    }

    /**
     * Creates a new {@link SILFontLoader} for a given font. This caches the bitmap and character
     * data, but the scale of each returned fontloader is completely independent.
     *
     * @param name The name of the font - the font at 'fonts/$name.font' is loaded
     * @return The new {@link SILFontLoader} instance
     */
    @NotNull
    public SILFontLoader getFont(String name) {
        SILFontLoader font = content.fonts.get(name);
        if (font != null) {
            // Make a new instance sharing the font data
            return new SILFontLoader(font);
        }

        font = new SILFontLoader(content.resourceContext, df, df.get("fonts/" + name + ".font"));
        content.fonts.put(name, font);
        return new SILFontLoader(font);
    }

    /**
     * Create a new {@link SILFontLoader} (see {@link #getFont(String)}), and also set the font's scale
     */
    @NotNull
    public SILFontLoader getFont(String name, float scale) {
        SILFontLoader font = getFont(name);
        font.setScale(scale);
        return font;
    }

    /**
     * Get or create a cursor for a given image path.
     */
    @NotNull
    public Cursor getCursor(String path) {
        Cursor cursor = content.cursors.get(path);
        if (cursor != null) {
            return cursor;
        }

        // For overlaying cursors
        String[] parts = path.split(",");
        FTLFile main = df.get(parts[0]);
        FTLFile overlay = parts.length == 2 ? df.get(parts[1]) : null;

        cursor = new Cursor(content.resourceContext, df, main, overlay);
        content.cursors.put(path, cursor);
        return cursor;
    }

    public Animations getAnimations() {
        return content.animations;
    }

    public SoundManager getSounds() {
        return content.sounds;
    }

    public SpecDeserialiser getUiLoader() {
        return uiLoader;
    }

    public RoomClickListener getClickEvent() {
        return clickEvent;
    }

    public void setClickEvent(RoomClickListener clickEvent) {
        this.clickEvent = clickEvent;
    }

    public Translator getTranslator() {
        return content.translator;
    }

    public GameMap getGameMap() {
        return gameMap;
    }

    public Beacon getCurrentBeacon() {
        return currentBeacon;
    }

    public BlueprintManager getBlueprintManager() {
        return blueprintManager;
    }

    public boolean isPaused() {
        // The touch UI's room-selection mode (iPad-style auto-pause while
        // crew are selected), the power popup (while power is being
        // manipulated) and the targeting modes (weapon aiming, or the
        // teleporter/hacking/mind-control room pickers) also freeze the
        // game - unless the player turned that off in the options.
        return paused || shipUI.isWindowOpen() || (isTouchAutoPauseOn() && (
                (shipUI != null && shipUI.getRoomSelectionMode()) ||
                (shipUI != null && shipUI.getPowerPopupOpen()) ||
                isTouchTargeting() || shipUI.isAutofireArmed()));
    }

    /**
     * The "Touch Command Auto-Pause" option (on by default, as on iOS).
     */
    public boolean isTouchAutoPauseOn() {
        return mainGame == null || mainGame.getProfile().getTouchAutoPause();
    }

    /**
     * True once a game-over screen (victory or defeat) has been shown: the
     * run is finished and must not be resumable. The Android port uses this
     * to avoid writing (or keeping) a run save for a finished run.
     */
    public boolean isRunEnded() {
        return runEnded;
    }

    /**
     * Mark this run as finished, called when a game-over screen is shown -
     * once it's up there's no way back into the game, so the run can't be
     * continued. Notifies the main game so it can clean up after itself
     * (on Android, deleting the run save).
     */
    public void markRunEnded(boolean victory) {
        if (runEnded)
            return;

        runEnded = true;

        // Count it in the profile's stats (vanilla's stats screen).
        if (mainGame != null && player != null) {
            GameText title = player.getType().getShipTitle();
            String shipName = title != null ? getTranslator().get(title) : player.getName();
            mainGame.getProfile().recordRun(new RunRecord(
                    shipName, player.getName(), getFinalScore(),
                    currentBeacon.getSector().getSectorNumber() + 1, victory, difficulty,
                    enableAdvancedEdition, scoreShipsDefeated, scoreBeaconsVisited, scoreScrapCollected, scoreCrewHired
            ));
        }

        if (mainGame != null) {
            mainGame.onRunEnded();
        }
    }
    /**
     * True if the player has explicitly paused the game - the PAUSE hotkey,
     * or the Android letterbox pause button - as opposed to one of the
     * derived auto-pause sources (a window, a touch targeting mode, the
     * autofire assignment mode).
     * <p>
     * The touch UI hides its AUTO-PAUSED banner while this is set: a manual
     * pause supersedes the auto-pause, and the banner would overlap the
     * vanilla PAUSED indicator drawn underneath it, leaving the player no
     * way to tell that their pause was registered (GitHub issue #173 -
     * pausing during auto-pause to hold a beam's target).
     */
    public boolean isManuallyPaused() {
        return paused;
    }

    /**
     * Called when the app loses focus (GitHub issue #96): open the pause
     * menu so returning to the app never resumes an unpaused battlefield.
     * One-way: it never closes or navigates anything - if any window is
     * already up (dialogue, game over, pause) the game is frozen and this
     * does nothing.
     */
    public void autoPause() {
        if (mainGame == null)
            return;  // automated tests have no main game

        if (!isPaused()) {
            shipUI.showPauseWindow();
        }
    }

    /**
     * The Android letterbox pause button: a quick pause, identical to
     * the space-bar PAUSE hotkey - freezes the game without opening the
     * pause menu (the vanilla PAUSED indicator shows while frozen).
     */
    public void toggleQuickPause() {
        paused = !paused;
    }

    // ------------------------------------------------------------------
    // The remaining Android letterbox buttons (open/close doors, save /
    // return crew stations). All are no-ops while a modal window (pause
    // menu, event dialogue...) is open - the letterbox buttons must not
    // act through windows - but they DO work while quick-paused, like
    // direct door taps do.

    public void letterboxOpenAllDoors() {
        if (shipUI != null && !shipUI.isWindowOpen())
            shipUI.openAllDoors();
    }

    public void letterboxCloseAllDoors() {
        if (shipUI != null && !shipUI.isWindowOpen())
            shipUI.closeAllDoors();
    }

    /**
     * The letterbox SAVE/RETURN buttons run EXACTLY the small UI buttons'
     * code path (PlayerShipUI.saveCrewPositions / loadCrewPositions): the
     * same saved state (LivingCrew.savedPosition, serialised with the
     * run) and the same "Stations Saved!" / "Return to Stations!"
     * feedback toast. The previous letterbox-private StationSave list
     * duplicated the logic without the feedback.
     */
    public void letterboxSaveStations() {
        if (shipUI != null && shipUI.isWindowOpen())
            return;

        if (shipUI != null)
            shipUI.saveCrewPositions();
    }

    /** See letterboxSaveStations. */
    public void letterboxReturnStations() {
        if (shipUI != null && shipUI.isWindowOpen())
            return;

        if (shipUI != null)
            shipUI.loadCrewPositions();
    }

    /** Whether the SAVE button's lit art should show (stations stored). */
    public boolean hasSavedStations() {
        for (LivingCrew crew : getPlayerCrew()) {
            if (crew.getSavedPosition() != null)
                return true;
        }
        return false;
    }

    /**
     * The screen position of the enemy ship, for UI code that needs to
     * hit-test rooms on it. Only valid while an enemy is present.
     */
    @Nullable
    public IPoint getEnemyShipPos() {
        if (hostileShipUI == null) {
            return null;
        }
        return hostileShipUI.getShipPos();
    }

    /**
     * Try to avoid using, this is generally indicative of little hacks.
     * <p>
     * It's generally better to go through SlickGame or something else to
     * keep the various moving parts separate.
     */
    public PlayerShipUI getShipUI() {
        return shipUI;
    }

    /**
     * Try to avoid using, this is generally indicative of little hacks.
     */
    public Ship getPlayer() {
        return player;
    }

    /**
     * Try to avoid using, this is generally indicative of little hacks.
     */
    public Ship getEnemy() {
        return enemy;
    }

    /**
     * Find the ship that's the enemy of the specified one.
     * <p>
     * This should be used for things like drones and teleporters
     * which need to access the enemy ship if installed on the player,
     * or the player ship if installed on the enemey.
     */
    @Nullable
    public Ship getEnemyOf(Ship source) {
        // If there isn't a fight going on, no-one should be shooting at anyone else.
        if (!enemyIsHostile) {
            return null;
        }

        if (source == player) {
            return enemy;
        } else if (source == enemy) {
            return player;
        } else {
            // Some ship that isn't present
            return null;
        }
    }

    /**
     * Check if the given ship is either the player or enemy.
     * <p>
     * This is intended for drones, which need to self-destruct
     * when the ship powering them is gone (regardless of which
     * ship had the system installed, or who jumped away).
     */
    public boolean isShipPresent(@NotNull Ship ship) {
        Objects.requireNonNull(ship);
        return ship == enemy || ship == player;
    }

    /**
     * Try to avoid using, this is generally indicative of little hacks.
     */
    public IPoint getEnemyPosition() {
        return hostileShipUI.getShipPos();
    }

    /**
     * Convert a screen-space position to the enemy ship's render space,
     * for hit-testing rooms/crew on it. Accounts for the touch layout's
     * scaled enemy box (a no-op otherwise). Only valid while an enemy is
     * present.
     */
    public void convertScreenToEnemyShip(Point point) {
        if (hostileShipUI == null) {
            return;
        }
        hostileShipUI.convertScreenToShipRender(point);
    }

    /**
     * Convert a position in the enemy ship's render space to screen
     * space - the inverse of {@link #convertScreenToEnemyShip}. Only
     * valid while an enemy is present.
     */
    public IPoint enemyShipRenderToScreen(int x, int y) {
        return hostileShipUI.shipRenderToScreen(x, y);
    }

    /**
     * True while the touch weapon-targeting mode is active: a weapon is
     * armed and waiting for its target room (or a beam is being drawn).
     */
    public boolean isWeaponTargeting() {
        return shipUI != null && shipUI.getWeaponTargetingMode();
    }

    /**
     * True while ANY touch targeting mode is active: weapon targeting, or
     * one of the teleporter/hacking/mind-control room pickers. All of
     * these aim at the enemy ship's rooms, so they get the same
     * auto-pause + enlarged-enemy-ship treatment (the iPad port's UX).
     */
    public boolean isTouchTargeting() {
        return isWeaponTargeting() || (shipUI != null && shipUI.getSystemTargetingMode());
    }

    /**
     * The scale the player's ship is rendered at: 1 normally; on touch
     * layouts it shrinks while a targeting mode (weapon or one of the
     * room pickers) is active, so the (full-size) enemy ship is easier
     * to aim at. playerShipOffset stays the ship render space's screen
     * anchor, so screen positions convert with (mouse - offset) / scale
     * - see {@link #convertScreenToPlayerShip(Point)}.
     */
    public float getPlayerShipRenderScale() {
        return isTouchTargeting() ? TARGETING_SHIP_SCALE : 1f;
    }

    /**
     * Convert a screen-space position to the player ship's render space
     * (scaling by {@link #getPlayerShipRenderScale()} about
     * playerShipOffset inverted), for hit-testing rooms/doors/crew on
     * the player ship.
     */
    public void convertScreenToPlayerShip(Point point) {
        float scale = getPlayerShipRenderScale();
        point.setX(Math.round((point.getX() - playerShipOffset.getX()) / scale));
        point.setY(Math.round((point.getY() - playerShipOffset.getY()) / scale));
    }

    public LootPool getLootPool() {
        return lootPool;
    }

    public EventManager getEventManager() {
        return eventManager;
    }

    public HotkeyManager getHotkeyManager() {
        return content.hotkeyManager;
    }

    public List<GameMap.SectorInfo> getVisitedSectors() {
        return Collections.unmodifiableList(visitedSectors);
    }

    public CrewNameManager getNameManager() {
        return content.nameManager;
    }

    public GameContent getContent() {
        return content;
    }

    public DebugFlagManager getDebugFlags() {
        return debugFlags;
    }

    public DebugConsole getDebugConsole() {
        // Create the debug console if it doesn't already exist
        if (debugConsole == null) {
            debugConsole = new DebugConsole(this);
        }

        return debugConsole;
    }

    /**
     * Stuff that happens in-game should be isolated to this specific game.
     * Think carefully about why you need to use this!
     */
    public MainGame getMainGame() {
        // This is only used for stuff like switching out of the main state,
        // which we don't currently support testing. Since very few things
        // do that, automated testing for that is overkill.
        if (mainGame == null) {
            throw new UnsupportedOperationException("Cannot get main state while running tests");
        }

        return mainGame;
    }

    /**
     * True if stuff is currently being deserialised.
     * <p>
     * It's generally a bit ugly to use this, but it's an easy
     * way to stop stuff from happening while the game is being loaded.
     */
    public boolean isCurrentlyLoadingSave() {
        return isCurrentlyLoadingSave;
    }

    @NotNull
    public Difficulty getDifficulty() {
        return difficulty;
    }

    /**
     * Get the delta-time (of wall-clock time) that has elapsed this frame.
     * <p>
     * This is for use in animations that play regardless of whether the game
     * is paused or not. It must NOT be used for anything related to gameplay,
     * as that would break if we change the game speed.
     */
    public float getRenderingDeltaTime() {
        return renderingDeltaTime;
    }

    /**
     * If there's currently a room click listener, this returns the room that is
     * currently being hovered.
     *
     * @see #setClickEvent(RoomClickListener)
     */
    @Nullable
    public Room getHoveredRoom() {
        return hoveredRoom;
    }

    /**
     * True if this 'game' is actually an automated test.
     * <p>
     * Try to avoid using this where possible to keep the tests accurate,
     * but it's useful for things that relate to sound or rendering.
     */
    public boolean isRunningAutomatedTest() {
        return mainGame == null;
    }

    @NotNull
    public Image getMissingImage() {
        if (missingImage != null)
            return missingImage;

        missingImage = df.readImage(content.resourceContext, df.get("img/nullResource.png"));
        return missingImage;
    }

    public WindowRenderer getWindowRenderer() {
        if (content.windowRenderer != null)
            return content.windowRenderer;

        Image background = getImg("img/window_base.png");
        Image outline = getImg("img/window_outline.png");
        Image mask = getImg("img/window_mask.png");
        content.windowRenderer = new WindowRenderer(background, outline, mask);

        return content.windowRenderer;
    }

    /**
     * Vanilla's final score for the current run: the scrap collected, plus
     * ten points per beacon visited and twenty per ship defeated, multiplied
     * by the difficulty modifier (1x easy, 1.25x normal, 1.5x hard) and
     * truncated to an integer (FTLGame.exe 1.6.14 FUN_004461d0).
     */
    public int getFinalScore() {
        return computeFinalScore(scoreScrapCollected, scoreBeaconsVisited, scoreShipsDefeated, difficulty);
    }

    /**
     * The vanilla score formula, exposed separately so it can be tested
     * without playing a whole run.
     */
    public static int computeFinalScore(int scrapCollected, int beaconsVisited, int shipsDefeated,
                                        @Nullable Difficulty difficulty) {
        int base = scrapCollected + 10 * beaconsVisited + 20 * shipsDefeated;

        float multiplier;
        if (difficulty == Difficulty.EASY) {
            multiplier = 1f;
        } else if (difficulty == Difficulty.HARD) {
            multiplier = 1.5f;
        } else {
            // Normal - and a safe default if called before difficulty is set.
            multiplier = 1.25f;
        }

        return (int) (base * multiplier);
    }

    /** Count a crewmember who joined the player (bought in a store). */
    public void countCrewHired() {
        scoreCrewHired++;
    }

    public int getScoreCrewHired() {
        return scoreCrewHired;
    }

    public int getScoreScrapCollected() {
        return scoreScrapCollected;
    }

    public int getScoreBeaconsVisited() {
        return scoreBeaconsVisited;
    }

    public int getScoreShipsDefeated() {
        return scoreShipsDefeated;
    }

    /**
     * Scrap Recovery Arm (SCRAP_COLLECTOR) + Repair Arm (REPAIR_ARM) scrap
     * modifiers, from any source that isn't a store.
     *
     * Vanilla-measured (2026-09-15, save-editor experiment, augments-plan
     * §3.5): the augments COMPOUND as float multipliers and the result
     * truncates once - 13 base scrap paid 12, 23 base paid 21, both =
     * int(B * 0.85 * 1.1); the sequential-step models (Repair→Collect,
     * Collect→Repair, alt roundings) were all ruled out by measurement.
     *
     * Collector: +10% per arm, arms stack additively (dat: stackable,
     * value 0.1); vanilla does NOT boost store sales - those never route
     * through here, and resource purchases never carry scrap.
     *
     * Repair Arm: -15% scrap (value 0.15) - but NOT when the hull is at
     * maximum (wiki, confirmed as a rule by the store-sale exemption).
     * The max-hull check happens at collection time, before the +2 repair.
     */
    private int applyScrapModifiers(int scrap) {
        if (scrap <= 0)
            return scrap;

        float mult = 1f;

        if (player.getAugmentValue(AugmentBlueprint.REPAIR_ARM) > 0f &&
            player.getHealth() < player.getMaxHealth()) {
            mult *= 0.85f;
        }

        mult *= 1f + player.getAugmentValue(AugmentBlueprint.SCRAP_COLLECTOR);

        return (int) (scrap * mult);
    }

    public void givePlayerResources(@NotNull ResourceSet resources) {
        player.setFuelCount(player.getFuelCount() + resources.getFuel());
        player.setDronesCount(player.getDronesCount() + resources.getDroneParts());
        player.setMissilesCount(player.getMissilesCount() + resources.getMissiles());

        int scrapGain = resources.getScrap();

        // The score counts the base reward, before the Scrap Recovery Arm /
        // Repair Arm modifiers (vanilla's FUN_00615930 passes the unmodified
        // amount to the stat counter). Losses do not subtract from it.
        if (scrapGain > 0) {
            scoreScrapCollected += scrapGain;
        }

        player.setScrap(player.getScrap() + applyScrapModifiers(scrapGain));

        // Repair Arm: repairs 2 hull every time scrap is collected (wiki).
        if (scrapGain > 0 && player.getAugmentValue(AugmentBlueprint.REPAIR_ARM) > 0f) {
            player.setHealth(player.getHealth() + 2);
        }

        for (Blueprint item : resources.getItems()) {
            player.addBlueprint(item, true);
        }

        for (LivingCrewInfo info : resources.getCrew()) {
            player.addCrewMember(info, false, false);
            scoreCrewHired++;
        }

        for (RemoveCrewEval removed : resources.getLostCrew()) {
            LivingCrew crew = removed.getCrew();
            RemoveCrew info = removed.getInfo();

            if (player.getClonebay() != null) {
                String cloneMessage = info.getCloneText().resolve(Random.Default);
                if (!cloneMessage.isBlank()) {
                    shipUI.showSyntheticDialogue(new DialogueWindow.SyntheticEvent(cloneMessage));
                }

                // Never actually remove the crewmember if they're cloned
                if (info.getClone()) {
                    crew.jumpTo(player.findSpaceForCrew(player.getClonebay().getRoom(), crew.getMode()));
                    crew.onCloned(); // Deducts skills
                    continue;
                }
            }

            if (info.getTurnHostile()) {
                crew.setOwnerShip(null);
            } else {
                crew.removeFromShip();
            }
        }

        // Put all the intruders in the same room, as far as possible.
        int intruderRoomId = Random.Default.nextInt(player.getRooms().size());
        Room intruderRoom = player.getRooms().get(intruderRoomId);

        for (LivingCrewInfo info : resources.getIntruders()) {
            LivingCrew intruder = player.addCrewMember(info, false, true);

            RoomPoint slot = player.findSpaceForCrew(intruderRoom, AbstractCrew.SlotType.INTRUDER);
            intruder.jumpTo(slot);
        }

        // Apply the hull damage. Vanilla plays its eventDamage explosion
        // (a large explosion sample) once for the damage an event deals.
        // Negative amounts are hull REPAIRS - vanilla plays nothing for
        // those, and playing the damage boom for a repair was GitHub
        // issue #80.
        boolean anyDamage = resources.getDamage().stream()
                .anyMatch(damage -> damage.getAmount() > 0);
        if (anyDamage) {
            FTLSound eventDamage = getSounds().getSampleOrWarn("eventDamage");
            if (eventDamage != null) {
                eventDamage.play();
            }
        }
        for (EventHullDamage damage : resources.getDamage()) {
            String system = damage.getSystem();
            if (system == null) {
                // A null system means hull damage only
                player.setHealth(player.getHealth() - damage.getAmount());
                continue;
            }

            Room targetRoom;

            if (system.equals("random")) {
                AbstractSystem randomSystem = player.getSystems().get(Random.Default.nextInt(player.getSystems().size()));
                targetRoom = randomSystem.getRoom();
            } else if (system.equals("room")) {
                targetRoom = player.getRooms().get(Random.Default.nextInt(player.getRooms().size()));
            } else {
                Optional<AbstractSystem> foundSystem = player.getSystems().stream()
                        .filter(s -> s.getCodename().equals(system))
                        .findFirst();
                if (foundSystem.isPresent()) {
                    targetRoom = foundSystem.get().getRoom();
                } else {
                    // Just pick a random room if this system isn't installed.
                    // This might not be what FTL does, but it should be close
                    // enough - in vanilla, this is only used to damage your
                    // engines so this case shouldn't come up without mods.
                    targetRoom = player.getRooms().get(Random.Default.nextInt(player.getRooms().size()));
                }
            }

            Objects.requireNonNull(targetRoom);

            player.damage(targetRoom, Damage.hullAndSys(damage.getAmount()), null);

            if (damage.getEffectFire()) {
                targetRoom.spawnFire();
                targetRoom.spawnFire();
            }
            if (damage.getEffectBreach()) {
                targetRoom.spawnBreach();
            }

            // TEST_EVENT is a good way to test this, as it spawns both of them.
        }

        // Apply system/reactor upgrades
        for (EventSystemUpgrade upgrade : resources.getUpgrades()) {
            if (upgrade.getSystem().equals("reactor")) {
                int newPower = player.getPurchasedReactorPower() + upgrade.getAmount();
                player.setPurchasedReactorPower(Math.min(newPower, player.getMaxReactorPower()));
                continue;
            }

            AbstractSystem system = player.getSystems().stream()
                    .filter(s -> s.getCodename().equals(upgrade.getSystem()))
                    .findFirst().orElse(null);

            if (system == null)
                continue;

            int newPower = system.getEnergyLevels() + upgrade.getAmount();
            system.setEnergyLevels(Math.min(system.getBlueprint().getMaxPower(), newPower));
        }

        // Apply the fleet pursuit modifier
        Sector currentSector = currentBeacon.getSector();
        currentSector.setFleetAdvanceModifier(currentSector.getFleetAdvanceModifier() + resources.getModifyPursuit());
    }

    /**
     * Advance the fleet pursuit by the amount determined by the current beacon.
     */
    public void advanceFleet() {
        Sector sector = currentBeacon.getSector();

        // The last stand works differently, capturing two beacons per jump.
        if (sector.isLastStand()) {
            advanceFleetLastStand();
            return;
        }

        Point dangerZone = sector.getDangerZoneCentre();

        int advance = sector.getFleetAdvanceFor(currentBeacon);

        dangerZone.setX(dangerZone.getX() + advance);

        for (Beacon beacon : sector.getBeacons()) {
            int distSq = beacon.getPos().distToSq(dangerZone);
            if (distSq > Sector.DANGER_ZONE_RADIUS_SQUARED)
                continue;

            beacon.setOvertaken(true);
        }

        // The modifier is a counter of how long we apply no or double pursuit,
        // so we have to bring it back towards zero.
        int modifier = sector.getFleetAdvanceModifier();
        if (modifier < 0)
            modifier++;
        if (modifier > 0)
            modifier--;
        sector.setFleetAdvanceModifier(modifier);
    }

    private void advanceFleetLastStand() {
        Sector sector = currentBeacon.getSector();

        // Measured against FTL 1.6.14 saves, turn by turn (jumps and waits):
        // the beacons marked last turn fall to the fleet, as does the beacon
        // the flagship jumps to (but never the federation base), and then
        // new beacons are marked for the next turn.
        for (Beacon beacon : sector.getBeacons()) {
            if (beacon.isUnderAttack())
                beacon.setOvertaken(true);
        }

        // Make the flagship jump
        for (BossManager boss : sector.getBosses()) {
            boss.advanceFleet();

            Beacon bossBeacon = boss.getBeacon();
            if (bossBeacon != null && !bossBeacon.isBase())
                bossBeacon.setOvertaken(true);
        }

        // The danger zone keeps moving as in other sectors (vanilla saves
        // and draws it), but here it doesn't take any beacons by itself.
        Point dangerZone = sector.getDangerZoneCentre();
        dangerZone.setX(dangerZone.getX() + sector.getFleetAdvanceFor(currentBeacon));

        sector.markLastStandTargets(Random.Default);
    }

    /**
     * FOR DEBUG USE ONLY!
     * <p>
     * When reloading the game every frame, some UI stuff (like the selection
     * rectangle) breaks. It'd be a bit silly to serialise this, but it's
     * also very hard to meaningfully play with it being constantly cleared.
     * <p>
     * Thus, this copies over basic UI stuff that's very unlikely to cover
     * up any serialisation bugs.
     */
    void debugContinuousSaveRestore(InGameState prev) {
        // Swap over the entire debug console, since it has no state.
        // Without this, the debug console would close across a reload.
        // Note we copy it whether or not it's open, so we don't loose
        // it's command history when you close it.
        if (prev.debugConsole != null) {
            debugConsole = prev.debugConsole;
            debugConsole.setGame(this);
        }
        debugConsoleVisible = prev.debugConsoleVisible;

        shipUI.debugContinuousSaveRestore(prev.shipUI);
        System.arraycopy(prev.mouseDownPrev, 0, mouseDownPrev, 0, mouseDownPrev.length);

        paused = prev.paused;

        // Copy over the debug flags.
        // It'd be annoying to lose those, since they're not supposed
        // to be saved.
        List<DebugFlagManager.DebugFlag> oldFlags = prev.debugFlags.getAll();
        List<DebugFlagManager.DebugFlag> newFlags = debugFlags.getAll();
        for (int i = 0; i < newFlags.size(); i++) {
            newFlags.get(i).setSet(oldFlags.get(i).getSet());
        }
    }

    /**
     * FOR DEBUGGING USE ONLY!
     * <p>
     * This is called by {@link MainGame} when we're in continuous save-load mode,
     * and there's an exception during the save-load process.
     */
    public void debugFailedSaveRestore() {
        // Pause the game so we don't get an ongoing stream of these errors.
        paused = true;

        // Print a message in the debug console, so the player knows what happened.
        debugConsoleVisible = true;
        getDebugConsole().onFailedSaveRestore();
    }

    /**
     * Update the list of player-owned crew, to account for crew being added or removed.
     */
    /**
     * Show the game-over screen when the player has lost: either their ship
     * has been destroyed (shown once its explosion animation has finished)
     * or their last crewmember has died (once the death animation finishes).
     *
     * Crew being rebuilt by a clonebay don't count as lost - if it's powered
     * (or backup DNA is preserving them) they can still come back. If the
     * clonebay is unpowered they'll die in short order and we'll end up here.
     *
     * Any game-over screen ends the run: PlayerShipUI.showGameOverScreen
     * marks it finished, and the port deletes the run save there (issue
     * #179), so the main menu's Continue cannot resurrect it.
     */
    private void checkForGameOver() {
        if (shipUI == null || shipUI.isWindowOpen())
            return;

        if (player.isGone()) {
            shipUI.showGameOverScreen(GameOverWindow.Outcome.LOOSE_HULL);
            return;
        }

        // In the last stand the flagship destroys the federation base if it
        // holds it for three turns after arriving (vanilla
        // rebel_flagship_base_turns reaches four). The player is spared while
        // fighting the flagship on the base itself.
        if (isFederationBaseDestroyed()) {
            shipUI.showGameOverScreen(GameOverWindow.Outcome.LOOSE_BASE_DESTROYED);
            return;
        }

        // Do we still have living crew, either aboard us or on a ship we've
        // boarded? Ownership is checked so mid-teleport and mind-controlled
        // crew are handled.
        if (player.hasCrewOwnedByShip(player))
            return;
        if (enemy != null && enemy.hasCrewOwnedByShip(player))
            return;

        // Anyone in the cloning queue isn't lost yet.
        Clonebay clonebay = player.getClonebay();
        if (clonebay != null && !clonebay.getQueue().isEmpty())
            return;

        shipUI.showGameOverScreen(GameOverWindow.Outcome.LOOSE_CREW);
    }

    /**
     * True if a sector boss has held the federation base long enough to
     * destroy it, and the player isn't there fighting it. Public for
     * automated tests.
     */
    public boolean isFederationBaseDestroyed() {
        Sector sector = currentBeacon.getSector();
        for (BossManager boss : sector.getBosses()) {
            if (boss.isBaseDestroyed() && boss.getBeacon() != currentBeacon)
                return true;
        }
        return false;
    }

    public void updatePlayerCrew() {
        // Ignore calls during deserialisation
        if (isCurrentlyLoadingSave)
            return;

        playerCrew.clear();

        addPlayerCrew(player.getCrew());
        if (player.getClonebay() != null)
            addPlayerCrew(player.getClonebay().getQueue());
        if (enemy != null)
            addPlayerCrew(enemy.getCrew());
    }

    private <T extends AbstractCrew> void addPlayerCrew(List<T> crewList) {
        for (AbstractCrew crew : crewList) {
            // Filter out drones
            if (!(crew instanceof LivingCrew living))
                continue;

            // Filter out intruders, not including mind-controlled crew.
            if (living.getOwnerShip() != player)
                continue;

            playerCrew.add(living);
        }
    }

    public List<LivingCrew> getPlayerCrew() {
        return playerCrew;
    }

    public Map<Hotkey, HotkeyButton> getReverseHotkeyBindings() {
        return Collections.unmodifiableMap(reverseHotkeyBindings);
    }

    public String getButtonNameForHotkey(String hotkeyID, String defaultName) {
        Hotkey key = getHotkeyManager().getByID().get(hotkeyID);
        if (key == null) {
            return defaultName;
        }

        HotkeyButton button = reverseHotkeyBindings.get(key);
        if (button == null) {
            return defaultName;
        }

        return getTranslator().get(button.getText());
    }

    /**
     * Update our cache of which key each hotkey is bound to.
     * <p>
     * This should be called if you modify the keybinds inside the [SaveProfile].
     */
    public void updateHotkeyBindings() {
        assert mainGame != null;
        getHotkeyManager().calculateBindings(mainGame.getProfile(), forwardHotkeyBindings, reverseHotkeyBindings);
    }

    public boolean isEnemyHostile() {
        return enemyIsHostile;
    }

    private void setEnemyIsHostile(boolean enemyIsHostile) {
        if (this.enemyIsHostile == enemyIsHostile)
            return;

        this.enemyIsHostile = enemyIsHostile;

        if (player != null)
            player.enemyShipUpdated();

        if (enemy != null) {
            enemy.enemyShipUpdated();

            // Turn the enemy weapons off - this is only a visual thing at
            // this point, since the AI isn't being updated to fire them.
            for (Ship.Hardpoint hardpoint : enemy.getHardpoints()) {
                if (hardpoint.getWeapon() == null || enemy.getWeapons() == null)
                    continue;

                enemy.getWeapons().setWeaponPower(hardpoint.getWeapon(), false);
            }
        }
    }

    void showEventDialogue(Event event, int seed) {
        showEventDialogue(event, seed, null);
    }

    void showEventDialogue(Event event, int seed, String firstRunTip) {
        // The UI is null for automated tests
        if (shipUI != null) {
            shipUI.showEventDialogue(event, seed, firstRunTip);
        }
    }

    public List<Integer> getEventChoices() {
        return eventChoices;
    }

    public void setEventChoices(List<Integer> choices) {
        eventChoices = List.copyOf(choices);
    }

    public boolean isPlayerCrewFull() {
        return playerCrew.size() >= 8;
    }

    public boolean playerHasTooManyCrew() {
        return playerCrew.size() > 8;
    }

    public interface RoomClickListener {
        void roomClicked(Room room, GameContainer gc);

        default boolean canTargetRoom(@NotNull Room room) {
            return true;
        }
    }

    public enum QuestAddResult {
        CURRENT_SECTOR,
        NEXT_SECTOR,
        TOO_LATE,
    }

    /**
     * This represents all the parsed resources that can be pulled from a {@link Datafile}.
     * <p>
     * It's kept separate so that stuff like restarting the game (or starting a new game
     * where the mods and Advanced Edition mode are the same) is fast.
     */
    public static class GameContent {
        public final Datafile datafile;
        public final boolean enableAdvancedEdition;

        public final BlueprintManager blueprintManager;
        public final EventManager eventManager;
        public final CrewNameManager nameManager;
        public final Animations animations;
        public final SoundManager sounds;
        public final Translator translator;
        public final ShipGenerator generator;
        public final Achievement.AchievementTable achievements;
        public final ShipFamily.FamilyTable shipFamilies;
        public final HotkeyManager hotkeyManager;

        // These are loaded on-demand
        private final Map<String, Image> images = new HashMap<>();
        private final Map<String, SILFontLoader> fonts = new HashMap<>();
        private final Map<String, Cursor> cursors = new HashMap<>();

        // The context that owns the images and fonts
        private final ResourceContext resourceContext = new ResourceContext();

        // This is only here to avoid wasting heaps of resources in cont-save-load mode.
        private WindowRenderer windowRenderer;

        public GameContent(Datafile datafile, boolean enableAdvancedEdition) {
            this.datafile = datafile;
            this.enableAdvancedEdition = enableAdvancedEdition;

            blueprintManager = new BlueprintManager(datafile, enableAdvancedEdition);
            animations = new Animations(datafile);
            sounds = new RealSoundManager(datafile, resourceContext);
            generator = new ShipGenerator(datafile, blueprintManager);
            translator = new Translator(datafile, "en");
            eventManager = new EventManager(datafile, translator, blueprintManager, enableAdvancedEdition);
            nameManager = new CrewNameManager(datafile, "en");
            achievements = new Achievement.AchievementTable(datafile);
            hotkeyManager = new HotkeyManager();

            blueprintManager.finishLoading(this);

            // TODO load this via the usual asset system, so mods can override it
            SAXBuilder builder = com.pocketwormhole.android.SafeXML.builder();
            try {
                Document doc = builder.build(xyz.znix.xftl.sys.XftlResources.open("assets/data/xftl_ships.xml"));
                shipFamilies = new ShipFamily.FamilyTable(doc);
            } catch (JDOMException | IOException e) {
                throw new RuntimeException("Failed to load ship data", e);
            }
        }

        /**
         * Wrap some pre-loaded content.
         * <p>
         * This is used by automated tests.
         */
        public GameContent(
                Datafile datafile, boolean enableAdvancedEdition,
                BlueprintManager blueprintManager, EventManager eventManager,
                CrewNameManager nameManager, Animations animations,
                SoundManager sounds, Translator translator,
                ShipGenerator generator, Achievement.AchievementTable achievements,
                ShipFamily.FamilyTable shipFamilies, HotkeyManager hotkeyManager
        ) {
            this.datafile = datafile;
            this.enableAdvancedEdition = enableAdvancedEdition;
            this.blueprintManager = blueprintManager;
            this.eventManager = eventManager;
            this.nameManager = nameManager;
            this.animations = animations;
            this.sounds = sounds;
            this.translator = translator;
            this.generator = generator;
            this.achievements = achievements;
            this.shipFamilies = shipFamilies;
            this.hotkeyManager = hotkeyManager;
        }

        public void freeResources() {
            resourceContext.freeAll();
        }
    }

    private class GameUIProvider implements UIProvider {
        @NotNull
        @Override
        public SILFontLoader getFont(@NotNull String name) {
            return InGameState.this.getFont(name);
        }

        @NotNull
        @Override
        public Image getImg(@NotNull String path) {
            return InGameState.this.getImg(path);
        }

        @Nullable
        @Override
        public String translate(@NotNull String key) {
            return getTranslator().getTranslations().get(key);
        }

        @Nullable
        @Override
        public Colour getDebugOutlineColour(@NotNull Widget widget) {
            return null;
        }

        @NotNull
        @Override
        public WindowRenderer getWindowRenderer() {
            return content.windowRenderer;
        }
    }
}
