package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.crew.LivingCrew
import xyz.znix.xftl.crew.Skill
import xyz.znix.xftl.drones.CombatDrone
import xyz.znix.xftl.AbstractSystem
import xyz.znix.xftl.game.Difficulty
import xyz.znix.xftl.game.FlagshipBoss
import xyz.znix.xftl.game.InGameState
import xyz.znix.xftl.game.StoreData
import xyz.znix.xftl.layout.Room
import xyz.znix.xftl.sector.Beacon
import xyz.znix.xftl.sector.Event
import xyz.znix.xftl.sector.TextList
import xyz.znix.xftl.sector.IEventText
import xyz.znix.xftl.sector.EventText
import xyz.znix.xftl.layout.Door
import xyz.znix.xftl.math.Direction
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.systems.Artillery
import xyz.znix.xftl.systems.BackupBattery
import xyz.znix.xftl.systems.Cloaking
import xyz.znix.xftl.systems.Clonebay
import xyz.znix.xftl.systems.Drones
import xyz.znix.xftl.systems.Hacking
import xyz.znix.xftl.systems.MainSystem
import xyz.znix.xftl.systems.MindControl
import xyz.znix.xftl.systems.Shields
import xyz.znix.xftl.systems.SubSystem
import xyz.znix.xftl.systems.Weapons
import xyz.znix.xftl.weapons.AbstractWeaponBlueprint
import xyz.znix.xftl.weapons.DroneBlueprint
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Serialises the current run to vanilla FTL's continue.sav (format 11).
 *
 * The generated file can be dropped into a vanilla install (or another device
 * running Pocket Wormhole) and continued there. Vanilla's per-beacon state is
 * fully written; the map layout isn't stored, as both engines build the same
 * map from the save's seeds.
 *
 * Field order and encodings follow saveformat-ref/model11.py, which is
 * validated against real vanilla saves.
 */
object VanillaSaveWriter {
    // A vanilla breach's health when untouched (xftl's is 0-1).
    private const val BREACH_HEALTH_SCALE = 100f

    /** A room with no crew station. */
    private const val STATION_NONE = 4

    fun write(game: InGameState, out: OutputStream) {
        out.use { it.write(writeToByteArray(game)) }
    }

    fun writeToByteArray(game: InGameState): ByteArray {
        val w = VanillaSaveByteWriter()
        val player = game.player
        val sector = game.currentBeacon.sector

        // 1. Header
        w.int(VanillaSaveFormat.FILE_FORMAT)
        // Vanilla 1.6.14 writes random_native = false (verified in real
        // saves); match it byte-for-byte.
        w.bool(false) // random_native
        w.bool(game.isAdvancedEdition)
        w.int(game.difficulty.saveFormatValue)
        // The session score counters, in vanilla's order: ships defeated,
        // beacons visited, scrap collected, crew hired (starting crew
        // included; FTLGame.exe FUN_00442460 writes these here).
        w.int(game.scoreShipsDefeated)
        w.int(game.scoreBeaconsVisited)
        w.int(game.scoreScrapCollected)
        w.int(game.scoreCrewHired)
        val displayText = shipDisplayText(player)
        w.string(if (displayText != null) game.translator[displayText] else player.name)
        w.string(player.name)
        w.int(sector.sectorNumber + 1)
        w.int(0) // unknown_beta

        // state_vars: vanilla's achievement counters and such; we only keep
        // the ones an imported vanilla save brought along.
        w.int(game.vanillaStateVars.size)
        for ((name, value) in game.vanillaStateVars) {
            w.string(name)
            w.int(value)
        }

        // 2. Player ship
        writeShip(w, game, player)

        // 3. Cargo
        val cargo = player.cargoBlueprints.filterNotNull()
        w.int(cargo.size)
        for (item in cargo) {
            w.string(item.name)
        }

        // 4. Seeds and fleet state. Vanilla regenerates its own map from
        // these; the values only have to be self-consistent for OUR loader
        // when the save comes back to us.
        w.int(game.gameMap.generationSeed)
        w.int(sector.layoutSeed)
        w.int(sector.dangerZoneCentre.x)
        w.int(sector.dangerZoneCentre.y)
        w.int(sector.fleetAdvanceModifier)

        // 5. Beacon map state. Sectors are laid out like vanilla from the
        // layout seed written above, so vanilla rebuilds the same map and the
        // beacons go in their own (vanilla's) order.
        val beacons = sector.beacons
        val exportOrder: List<Beacon> = beacons
        val currentId = exportOrder.indexOf(game.currentBeacon)
        w.int(currentId)
        // Per the exe: a "fleet warning text present" flag, the fleet's
        // warning sentinel (-1 in real saves while no warning is active)
        // and its warning text. The fleet's actual danger-zone position is
        // carried by the danger-zone seeds above, so the fleet's advance
        // survives the round-trip (verified: real saves keep the same
        // dzx/dzy semantics).
        w.bool(false)
        w.int(-1)
        w.string("")
        w.bool(sector.mapRevealed) // sector_hazard_visible

        // Rebel flagship / fleet-pursuit state: active flag, fleet map
        // position (clamped by the exe to sectorCount-3), jumping flag,
        // retreating flag, base-turn counter. xftl's bosses only exist in
        // the Last Stand sector, which maps 1:1 onto vanilla's flagship
        // pursuit being active there.
        // The hop is how far along its path to the base the flagship is
        // (the sector is laid out like vanilla, so the path is vanilla's).
        val boss = sector.bosses.firstOrNull()
        val flagship = boss as? FlagshipBoss
        w.bool(boss?.beacon != null)
        w.int(flagship?.vanillaHop ?: 0)
        w.bool(boss?.jumping ?: false)
        w.bool(flagship?.runningAway ?: false) // retreating
        w.int(boss?.baseTurns ?: 0) // base_turns

        // Visited-sector route: one bool per SectorInfo entry across the
        // map's branching columns (matches real saves: ~20 entries). The
        // exe's loader walks this list to rebuild its highest-sector-reached
        // counter and sets its LAST STAND flag once that counter passes the
        // final column (sector number > 7). The old code wrote the BEACON
        // count with per-beacon visited flags here, which flagged deep
        // columns - including the Last Stand - as visited and dropped even
        // a sector-1 run into the endgame on load.
        val sectorEntries = game.gameMap.sectors.flatten()
        w.int(sectorEntries.size)
        for (info in sectorEntries) {
            w.bool(game.visitedSectors.contains(info))
        }

        w.int(sector.sectorNumber)
        w.bool(false) // hidden_crystal_world

        // 6. Beacons (in export order - see above)
        w.int(exportOrder.size)
        for (beacon in exportOrder) {
            writeBeacon(w, game, beacon)
        }

        // 7. Quests. Quests sitting on beacons are identified by the beacon's
        // event; delayed quests go to the distant-quest list. Indexes are
        // remapped through the export order so quests stay attached to the
        // right exported beacon.
        val questBeacons = beacons.withIndex().filter { it.value.hasQuest && !it.value.visited }
        w.int(questBeacons.size)
        for ((_, beacon) in questBeacons) {
            w.string(vanillaEventName(beacon.event))
            w.int(exportOrder.indexOf(beacon))
        }

        val delayed = game.delayedQuests
        w.int(delayed.size)
        for (quest in delayed) {
            w.string(vanillaEventName(quest))
        }

        // 8. Encounter tail: the template's bytes are real vanilla output
        // (proven to load), BUT its extended-ship-info section describes
        // the DONOR's ship, and vanilla cross-checks that against the ship
        // section (weapon-module count == weapon list length; drone pods
        // per drone type). Pasting a whole template/donor tail verbatim
        // only worked for a ship identical to the donor's - any other
        // loadout desynced vanilla's loader mid-tail: the phone->vanilla
        // freeze. Splice: proven prefix (mu, encounter, environment,
        // projectiles) + OUR ship's extended info + proven suffix (nu,
        // autofire, flagship, occupancy).
        //
        // A ship at the beacon (being fought or talked to) goes in after the
        // encounter, like the player's, with its AI state; then its own
        // extended info after the player's, and an extra int after nu.
        val nearby = game.enemy?.takeIf { it.health > 0 }
        val tail = VanillaSaveFormat.TAIL_PREFIX
        writeEncounter(w, nearby, textId(game.currentBeacon.event.text))
        w.bool(nearby != null)
        if (nearby != null) {
            w.bool(nearby.boss != null) // the rebel flagship
            writeShip(w, game, nearby)
            writeNearbyShipAI(w, nearby)
        }
        // The environment: red giant, pulsar, PDS, vulnerable ships, asteroid
        // field (with 5 ints of its own). The rest is proven template.
        val hazard = game.currentBeacon.environmentType
        val afterFlag = VanillaSaveFormat.TAIL_NEARBY_FLAG + 4
        w.bool(hazard == Beacon.EnvironmentType.SUN)
        w.bool(hazard == Beacon.EnvironmentType.PULSAR)
        w.raw(tail.copyOfRange(afterFlag + 8, afterFlag + 16))
        w.bool(hazard == Beacon.EnvironmentType.ASTEROID)
        if (hazard == Beacon.EnvironmentType.ASTEROID) repeat(5) { w.int(0) }
        w.raw(tail.copyOfRange(afterFlag + 20, tail.size - 4)) // Hazard timers.
        VanillaProjectiles.write(w, player, nearby)
        writeExtendedShipInfo(w, game, player)
        if (nearby != null) writeExtendedShipInfo(w, game, nearby)
        val suffix = VanillaSaveFormat.TAIL_SUFFIX
        w.raw(suffix.copyOfRange(0, 4)) // nu
        if (nearby != null) w.int(0) // xi
        if (nearby?.boss != null) {
            // The block that ends the file: the flagship has its rooms'
            // previous occupancy there, a count and an int per room
            w.raw(suffix.copyOfRange(4, suffix.size - 4))
            w.int(nearby.rooms.size)
            nearby.rooms.forEach { w.int(if (it.crew.isEmpty()) 0 else 1) }
        } else {
            w.raw(suffix.copyOfRange(4, suffix.size))
        }

        // The flagship's stage is in the block that ends the file
        val bytes = w.toByteArray()
        flagship?.let { setFlagshipStage(bytes, it.stage) }
        return bytes
    }

    private fun shipDisplayText(player: Ship) = player.type.shipTitle

    /**
     * unknown_mu and the encounter: the ship event's seed, the surrender,
     * escape, destroyed, dead crew, got away and last event ids, an unknown
     * int, the event text and the affected crew seed, and the choices made.
     * The text is the current beacon's event's, which vanilla shows again on
     * loading, like its own saves; no choices, so nothing is replayed. (The
     * template's encounter was another run's nebula event, which vanilla
     * replayed: a nebula and boarders at the beacon.)
     */
    private fun writeEncounter(w: VanillaSaveByteWriter, nearby: Ship?, text: String) {
        w.int(0) // unknown_mu
        w.int(nearby?.generationSeed ?: 0)
        w.string(VanillaSaveFormat.DEFAULT_SURRENDER_EVENT)
        w.string(VanillaSaveFormat.DEFAULT_ESCAPE_EVENT)
        w.string(VanillaSaveFormat.DEFAULT_DESTROYED_EVENT)
        w.string(VanillaSaveFormat.DEFAULT_DEAD_CREW_EVENT)
        w.string("") // got away
        w.string("") // last event
        w.int(0)
        w.string(text)
        w.int(-1) // affected crew seed
        w.int(0) // choices
    }

    /** A text's id in the text files (a text list's first), or "" if it has none. */
    private fun textId(text: IEventText?): String = when (text) {
        is EventText -> text.id ?: ""
        is TextList -> text.items.firstOrNull()?.let { textId(it) } ?: ""
        else -> ""
    }

    /**
     * The nearby ship's AI: surrendered, escaping, destroyed, the surrender
     * and escape hull thresholds, the ticks until it escapes, the stalemate
     * flag and ticks, boarding attempts and boarders needed.
     */
    private fun writeNearbyShipAI(w: VanillaSaveByteWriter, ship: Ship) {
        val escapeTimer = ship.escapeTimer
        w.bool(false)
        w.bool(escapeTimer != null)
        w.bool(false)
        w.int(ship.surrenderHealth)
        w.int(if (ship.escapeHealth > 0 || escapeTimer != null) ship.escapeHealth else -1)
        w.int(((escapeTimer ?: 15f) * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        w.bool(false)
        w.int(0)
        w.int(0)
        w.int(0)
    }

    /**
     * The name vanilla knows an event by: a named event's own name, or the
     * event list an entry of it came from (vanilla saves name the list and
     * pick from it again). Our IDs are rootEvent::NAME and LIST::eventListN.
     */
    private fun vanillaEventName(event: Event): String {
        val id = event.deserialisationId
        return when {
            id.startsWith("rootEvent::") -> id.removePrefix("rootEvent::")
            "::eventList" in id -> id.substringBefore("::eventList")
            else -> id
        }
    }

    /**
     * Set the flagship's stage in the block that ends the file: the stage,
     * three ints, then a count and that many ints of room occupancy.
     */
    private fun setFlagshipStage(bytes: ByteArray, stage: Int) {
        fun intAt(pos: Int) = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 16) or ((bytes[pos + 3].toInt() and 0xFF) shl 24)
        for (count in 0..60) {
            val countPos = bytes.size - 4 * (count + 1)
            val stagePos = countPos - 4 * 3
            if (stagePos < 0) return
            if (intAt(countPos) != count || intAt(stagePos) !in 1..3) continue
            for (i in 0 until 4) bytes[stagePos + i] = (stage shr (8 * i)).toByte()
            return
        }
    }

    private fun writeShip(w: VanillaSaveByteWriter, game: InGameState, ship: Ship) {
        w.string(ship.name)
        val title = ship.type.shipTitle
        // Vanilla's other ships all have this name
        w.string(if (ship !== game.player) "should not be seen" else if (title != null) game.translator[title] else ship.name)
        w.string(ship.type.img)

        // Vanilla writes ONE (race, name) pair PER CREW MEMBER (with the
        // ship's default crew names); initialCrew is a list of specifiers
        // carrying an amount, so expand them.
        val startingCrew = ArrayList<Pair<String, String>>()
        for (crewSpec in ship.type.initialCrew) {
            repeat(crewSpec.amount) {
                startingCrew.add(crewSpec.race to "")
            }
        }
        w.int(startingCrew.size)
        for ((race, name) in startingCrew) {
            w.string(race)
            w.string(name)
        }

        // Vanilla writes hostile=true for the player ship (verified in real
        // saves), then the jump state.
        w.bool(ship === game.player || game.isEnemyHostile)
        w.int((ship.ftlChargeProgress * 85000f).roundToInt())
        w.bool(false)
        w.int(0)

        w.int(ship.health)
        w.int(ship.fuelCount)
        w.int(ship.dronesCount)
        w.int(ship.missilesCount)
        w.int(ship.scrap)

        // Crew. Boarding-drone pawns are AbstractCrew but not LivingCrew;
        // vanilla stores them via the drones section, which we cover below.
        // Crew waiting in the clonebay are in vanilla's list too, dead, in the
        // order they'll be cloned.
        val crew = ship.crew.filterIsInstance<LivingCrew>()
        val cloneSystem = ship.clonebay
        val cloning = cloneSystem?.queue ?: emptyList()
        w.int(crew.size + cloning.size)
        for (member in crew) {
            writeCrew(w, game, member)
        }
        cloning.forEachIndexed { order, member ->
            writeCrew(w, game, member, cloneSystem?.room, order)
        }

        // Reactor
        w.int(ship.purchasedReactorPower)

        // The 16 fixed system slots
        for ((_, xftlName) in VanillaSaveFormat.SYSTEM_SLOTS) {
            // Each artillery gun (the flagship's) has a slot of its own
            val systems = ship.systems.filter { it.blueprint.name == xftlName }
            if (systems.isEmpty()) writeSystem(w, null)
            else if (xftlName == "artillery") systems.forEach { writeSystem(w, it) }
            else writeSystem(w, systems.first())
        }

        // Conditional post-system blocks, in vanilla's order: clonebay,
        // battery, shields (always), cloaking.
        val clonebay = ship.systems.firstOrNull { it is Clonebay } as Clonebay?
        if (clonebay != null) {
            val level = clonebay.powerSelected.coerceIn(1, Clonebay.durationCount)
            val goal = (Clonebay.durationForLevel(level) * VanillaSaveFormat.TICKS_PER_SECOND).toInt()
            w.int((clonebay.cloneProgress * goal).roundToInt())
            w.int(goal)
            w.int(0) // doom_ticks
        }

        val battery = ship.systems.firstOrNull { it is BackupBattery } as BackupBattery?
        if (battery != null) {
            w.bool(battery.timeRemaining != null)
            w.int(battery.undamagedEnergy) // used_battery
            w.int(((battery.timeRemaining ?: 0f) * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        }

        val shields = ship.systems.firstOrNull { it is Shields } as Shields?
        w.int(shields?.activeShields ?: 0)
        w.int(ship.superShield)
        w.int(ship.maxSuperShield)
        w.int(((shields?.rechargeTimer ?: 0f) * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        w.bool(false); w.int(0) // shield drop anim
        w.bool(false); w.int(0) // shield raise anim
        w.bool(false); w.int(0) // energy shield anim
        w.int(0); w.int(0) // unknown lambda/mu

        val cloaking = ship.systems.firstOrNull { it is Cloaking } as Cloaking?
        if (cloaking != null) {
            w.int(0) // unknown_alpha
            w.int(0) // unknown_beta
            w.int((cloaking.duration * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
            w.int(((cloaking.timeRemaining ?: 0f) * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        }

        // Rooms: o2, then per tile (fire health, ignition progress,
        // extinguish progress), then the station's square and direction
        // (FTL Profile Editor's SavedGameParser.readRoom). No fire: (0, 0, -1).
        val layoutRooms = ship.type.rooms
        for ((index, layoutRoom) in layoutRooms.withIndex()) {
            val room = ship.rooms.getOrNull(index)
            w.int(((room?.oxygen ?: 1f) * 100f).roundToInt())
            // (columns first, unlike the room's slots)
            for (x in 0 until layoutRoom.size.x) for (y in 0 until layoutRoom.size.y) {
                val fire = room?.fires?.getOrNull(x + y * layoutRoom.size.x)
                w.int(fire?.let { (it.health * 100f).roundToInt().coerceAtLeast(1) } ?: 0)
                w.int(0); w.int(-1)
            }
            val config = room?.system?.configuration
            val station = config?.computerPoint
            if (room != null && station != null) {
                w.int(station.x + station.y * room.width)
                w.int(stationDirection(config.computerDirection))
            } else {
                w.int(-1)
                w.int(STATION_NONE)
            }
        }

        // Breaches: (x, y, health), x/y being the breached square in the
        // ship's grid, layout X/Y_OFFSET included - not a room id and slot,
        // which vanilla takes for a square outside the ship and drops.
        // Health is out of 100 (FTL Profile Editor's SavedGameParser).
        val breaches = ArrayList<Triple<Int, Int, Int>>()
        for (room in ship.rooms) {
            for ((idx, breach) in room.breaches.withIndex()) {
                if (breach != null) {
                    breaches.add(Triple(ship.offset.x + room.x + idx % room.width, ship.offset.y + room.y + idx / room.width, (breach.health * BREACH_HEALTH_SCALE).roundToInt()))
                }
            }
        }
        w.int(breaches.size)
        for ((x, y, health) in breaches) {
            w.int(x)
            w.int(y)
            w.int(health)
        }

        // Doors: no count in the file - the entry count is implied by the
        // layout's door list, which Ship mirrors in the same order.
        val layoutDoorCount = ship.type.doors.size
        for (i in 0 until layoutDoorCount) {
            val door: Door? = ship.doors.getOrNull(i)
            val max = door?.maxHealth ?: 4
            val health = max - (door?.damage ?: 0)
            w.int(max)
            w.int(health)
            w.int(max)
            w.bool(door?.open ?: false)
            w.bool(false) // walking_through
            w.int(0) // unknown_delta
            w.int(0) // unknown_epsilon
        }

        w.int(0) // cloak_anim_ticks

        // Crystal lockdowns (AE): xftl doesn't model the flying-shard state,
        // so write an empty list (a lockdown in progress is lost on export).
        w.int(0)

        // Weapons on hardpoints. Vanilla's bool is the per-weapon 'armed'
        // flag (the weapon is powered - verified against real saves: a
        // three-weapon ship with 3 bars of weapons power has two armed and
        // one unarmed), so write the engine's per-weapon power state rather
        // than claiming everything is armed.
        val weapons = ship.hardpoints.mapNotNull { it.weapon }
        w.int(weapons.size)
        for (weapon in weapons) {
            w.string(weapon.type.name)
            w.bool(weapon.isPowered)
        }

        // Drones: slot entries. External drones have no body inside a room.
        val dronesSystem = ship.systems.firstOrNull { it is Drones } as Drones?
        val slotDrones = dronesSystem?.drones?.filterNotNull() ?: emptyList()
        w.int(slotDrones.size)
        for (info in slotDrones) {
            val external = info.type.type == DroneBlueprint.DroneType.COMBAT ||
                info.type.type == DroneBlueprint.DroneType.DEFENSE || info.type.type == DroneBlueprint.DroneType.SHIELD ||
                info.type.type == DroneBlueprint.DroneType.SHIP_REPAIR
            val bodyCoordinate = if (external) -1 else 0
            w.string(info.type.name)
            w.bool(if (external) info.instance?.isPowered == true else info.instance != null)
            w.bool(ship == game.player) // Player-controlled.
            repeat(4) { w.int(bodyCoordinate) } // Body x, y, room and square.
            w.int(if (external) 1 else 20)
        }

        // Augments
        w.int(ship.augments.size)
        for (aug in ship.augments) {
            w.string(aug.name)
        }
    }

    /**
     * The tail's per-ship section (vanilla's FUN_004a1830): deployed-drone
     * flags/pods, hacking/mind state, one weapon module per weapon, one per
     * artillery level, standalone drones. Everything is written from OUR
     * ship's live state - the byte counts here are cross-checked by
     * vanilla's loader against the ship section above.
     */
    private fun writeExtendedShipInfo(w: VanillaSaveByteWriter, game: InGameState, ship: Ship) {
        val ships = listOfNotNull(game.player, game.enemy)
        val owner = ships.indexOf(ship)
        // Drones: deployed and armed flags, followed by the flight pod for
        // space drones. Active beam drones keep the pod that emitted the beam.
        val dronesSystem = ship.systems.firstOrNull { it is Drones } as Drones?
        val slotDrones = dronesSystem?.drones?.filterNotNull() ?: emptyList()
        for (info in slotDrones) {
            val drone = info.instance as? CombatDrone
            val beam = drone?.let { VanillaBeams.activeDrone(it, ships) }
            w.bool(beam != null)
            w.bool(info.instance?.isPowered == true)
            if (beam != null && drone != null) {
                writeBeamDronePod(w, drone, ships.indexOf(drone.targetShip))
            } else {
                writeDronePod(w, info.type.type)
            }
        }

        // Hacking: target + timing fields + a hacking pod.
        val hacking = ship.systems.firstOrNull { it is Hacking } as Hacking?
        if (hacking != null && hacking.energyLevels > 0) {
            val flight = hacking.flyingProbe()
            val targetSystem = (hacking.landedTarget ?: flight?.target)?.system?.blueprint?.name
            val targetId = VanillaSaveFormat.SYSTEM_SLOTS.indexOfFirst { it.first == targetSystem }
            val launched = targetId != -1
            val goal = (hacking.pulseDuration * VanillaSaveFormat.TICKS_PER_SECOND).toInt()
            val pulse = hacking.pulseRemaining
            w.int(targetId) // -1 for none
            w.bool(launched)
            w.bool(launched) // Pod visible.
            w.bool(launched)
            w.int(if (pulse != null) (goal - pulse * VanillaSaveFormat.TICKS_PER_SECOND).toInt().coerceAtLeast(1) else goal)
            w.int(goal)
            w.bool(false)
            if (launched && flight != null) {
                writeFlyingHackingPod(w, flight, if (ship == game.player) 0 else 1)
            } else {
                writeDronePod(w, DroneBlueprint.DroneType.HACKING)
            }
        }

        // Mind control: the time since it took hold and how long it lasts
        // (vanilla's idle timer is full: goal, goal).
        val mind = ship.systems.firstOrNull { it is MindControl } as MindControl?
        if (mind != null && mind.energyLevels > 0) {
            val goal = (mind.duration * VanillaSaveFormat.TICKS_PER_SECOND).roundToInt()
            val left = mind.timeRemaining?.takeIf { mind.controlledCrew != null }
            w.int(if (left != null) (goal - left * VanillaSaveFormat.TICKS_PER_SECOND).roundToInt().coerceIn(0, goal - 1) else goal)
            w.int(goal)
        }

        // Weapon modules - the count MUST equal the ship section's weapon
        // list (vanilla reads exactly that many modules).
        val weapons = ship.hardpoints.mapNotNull { it.weapon }
        val weaponsSystem = ship.systems.firstOrNull { it is Weapons }
        if (weaponsSystem != null && weaponsSystem.energyLevels > 0) {
            w.int(weapons.size)
            for ((slot, weapon) in weapons.withIndex()) {
                val goal = (weapon.type.chargeTime * 1000).toInt()
                VanillaWeaponQueues.write(w, ships, weapon, goal, (weapon.chargeProgress * goal).toInt(),
                    10000 + owner * 10000 + slot * 1000)
            }
        }

        // Artillery: one module per artillery level; the gun's blueprint id
        // sits on the artillery hardpoint's spec (same lookup Artillery uses).
        for ((slot, artillery) in ship.artillery.withIndex()) {
            if (artillery.energyLevels <= 0) continue
            val bpId = artillery.configuration.spec.weapon
            val chargeTime = if (bpId != null)
                (game.blueprintManager[bpId] as? AbstractWeaponBlueprint)?.chargeTime ?: 10f
            else 10f
            val goal = (chargeTime * 1000).toInt()
            val mount = artillery.beamMountPosition
            VanillaWeaponQueues.write(w, ships, artillery.transferWeapon, goal,
                (artillery.chargeProgress * goal).toInt().coerceIn(0, goal),
                30000 + owner * 10000 + slot * 1000, ConstPoint(mount.x, mount.y))
        }

        // Standalone (system-less) drones: none.
        w.int(0)
    }

    private fun writeFlyingHackingPod(w: VanillaSaveByteWriter, flight: Hacking.FlyingProbe, owner: Int) {
        val destination = 1 - owner
        val position = flight.position
        val approach = flight.approach
        val attach = flight.attach
        // Vanilla holds the probe just outside the hull, twenty pixels before attachment.
        val goalX = if (flight.incoming) attach.x + approach.x * 20 else position.x
        val goalY = if (flight.incoming) attach.y + approach.y * 20 else -1000
        w.int(0) // Death timer.
        w.int(if (flight.incoming) destination else owner)
        w.int(destination)
        repeat(2) {
            w.int((position.xf * 1000).roundToInt())
            w.int((position.yf * 1000).roundToInt())
        }
        w.int(goalX * 1000); w.int(goalY * 1000)
        repeat(6) { w.int(Int.MIN_VALUE) } // Unset waypoints.
        w.int(500) // Buildup timer, in ticks.
        repeat(3) { w.int(0) }
        val angle = if (flight.incoming) (approach.opposite.angle - 90) * 1000 else -90000
        w.int(angle)
        w.int(Int.MAX_VALUE) // Hops to live.
        repeat(3) { w.int(0) }
        w.int(-1000)
        repeat(4) { w.int(0) }
        repeat(7) { w.int(0) } // Death animation.
        w.int(attach.x * 1000); w.int(attach.y * 1000)
        w.bool(false); w.bool(false) // Arrived and finished setup.
        repeat(14) { w.int(0) } // Landing and extension animations.
    }

    /** A drone pod: transient flight state, written as inert defaults. */
    private fun writeDronePod(w: VanillaSaveByteWriter, type: DroneBlueprint.DroneType) {
        when (type) {
            DroneBlueprint.DroneType.REPAIR, DroneBlueprint.DroneType.BATTLE -> return
            else -> {}
        }
        // 29 ints, then the death animation (2 bools + 5 ints). Vanilla reads
        // a fixed size: short pods shift everything after them, and what it
        // reads as the weapon modules' count then crashes it.
        repeat(29) { w.int(0) }
        w.bool(false); w.bool(false)
        repeat(5) { w.int(0) }
        when (type) {
            DroneBlueprint.DroneType.BOARDER -> repeat(9) { w.int(0) }
            DroneBlueprint.DroneType.HACKING -> {
                repeat(4) { w.int(0) }
                repeat(2) {
                    w.bool(false); w.bool(false)
                    repeat(5) { w.int(0) }
                }
            }
            DroneBlueprint.DroneType.COMBAT,
            DroneBlueprint.DroneType.SHIP_REPAIR -> repeat(5) { w.int(0) }
            DroneBlueprint.DroneType.DEFENSE -> {}
            DroneBlueprint.DroneType.SHIELD -> w.int(0)
            DroneBlueprint.DroneType.REPAIR, DroneBlueprint.DroneType.BATTLE -> {}
        }
    }

    private fun writeBeamDronePod(w: VanillaSaveByteWriter, drone: CombatDrone, space: Int) {
        val pos = drone.flightController.position
        val x = (pos.xf * 1000).roundToInt()
        val y = (pos.yf * 1000).roundToInt()
        w.int(0); w.int(space); w.int(space)
        repeat(2) { w.int(x); w.int(y) } // Current and previous position.
        val waypoint = drone.flightController.waypoint
        w.int(waypoint.x * 1000); w.int(waypoint.y * 1000)
        repeat(6) { w.int(0) }
        w.int(0); w.int(500); w.int(0) // Buildup, stationary time, cooldown.
        val angle = (Math.toDegrees(drone.flightController.rotation.toDouble()) * 1000).roundToInt()
        w.int(angle); w.int(angle)
        w.int(0); w.int(-1) // Exhaust and remaining attack cycles.
        repeat(7) { w.int(0) }
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0)
        w.int(x); w.int(y); w.int(0); w.int(angle); w.int(0)
    }

    /** A crewmember; with [cloneRoom], one waiting there to be cloned ([deathOrder]th). */
    private fun writeCrew(
        w: VanillaSaveByteWriter, game: InGameState, member: LivingCrew,
        cloneRoom: Room? = null, deathOrder: Int = -1
    ) {
        w.string(member.info.name)
        w.string(member.blueprint.name)
        w.bool(false) // boarding_drone
        w.int(if (cloneRoom != null) 0 else member.health.roundToInt())

        // Sprite position + room/square. Vanilla's sprite frame includes the
        // ship's layout offset - without it crew render outside the hull on
        // load. 17 = half a room-square, centring the crew in their square.
        val standing = member.standingPosition.takeIf { cloneRoom == null }
        val room = cloneRoom ?: standing?.room ?: member.room
        val squareX = standing?.x ?: 0
        val squareY = standing?.y ?: 0
        val square = squareY * room.width + squareX
        val off = room.ship.offset
        val spriteX = xyz.znix.xftl.Constants.ROOM_SIZE * (room.x + off.x + squareX) + 17
        val spriteY = xyz.znix.xftl.Constants.ROOM_SIZE * (room.y + off.y + squareY) + 17
        w.int(spriteX)
        w.int(spriteY)
        w.int(room.id)
        w.int(square)
        w.bool(member.ownerShip === game.player)

        w.int(if (cloneRoom != null) 1 else 0) // clone_ready
        w.int(deathOrder)

        // Sprite tints: (0, colour index) matches real saves.
        w.int(2)
        w.int(0)
        w.int(member.info.colour)

        w.bool(member.mindControlledBy != null)

        // Saved position (used by mind control release)
        val saved = member.savedPosition
        if (saved != null) {
            w.int(saved.x)
            w.int(saved.y)
        } else {
            w.int(square)
            w.int(room.id)
        }

        // Skills: xftl keeps 0..2 progress (1 = one colour change); vanilla
        // stores the number of performed actions, which is progress divided
        // by the crewmember's progress per action.
        for (skill in Skill.entries) {
            val progress = member.info.skills[skill] ?: 0f
            w.int((progress / member.skillAmountPerAction(skill)).roundToInt())
        }

        // Humans have a visual gender (colour < base colour count = male);
        // every other race is genderless.
        val male = member.blueprint.name == "human" &&
                member.info.colour < member.blueprint.baseNumberOfColours
        w.bool(male)

        // Crew stats (repairs, kills, evasions, jumps, masteries): xftl
        // doesn't track these.
        repeat(5) { w.int(0) }

        w.int((member.stunTimer * VanillaSaveFormat.TICKS_PER_SECOND).roundToInt()) // stun_ticks
        w.int(0) // health_boost
        w.int(-1) // clonebay_priority
        w.int(0) // damage_boost
        w.int(0) // unknown_lambda
        w.int(0) // universal_death_count

        // Skill masteries: one bool per level per skill.
        for (skill in Skill.entries) {
            val progress = member.info.skills[skill] ?: 0f
            w.bool(progress >= 1f)
            w.bool(progress >= 2f)
        }

        w.int(0) // unknown

        // Animation state: (running, ?, 5 ints)
        w.bool(false)
        w.bool(false)
        repeat(5) { w.int(0) }

        w.int(0) // unknown

        if (member.blueprint.name == "crystal") {
            w.int(0)
            w.int(0)
            w.int(0)
        }
    }

    private fun writeSystem(w: VanillaSaveByteWriter, system: AbstractSystem?) {
        if (system == null) {
            // Vanilla writes only the capacity for uninstalled systems.
            w.int(0)
            return
        }

        // Piloting, sensors and doors store their UPGRADE LEVEL as the
        // capacity (1-3), and their 'power' field is just the on/off switch
        // (verified against a real save with sensors powered off: capacity 1,
        // power 0). xftl can't switch subsystems off - they're always
        // running - so they're always written as powered, including while
        // broken: vanilla keeps the power assignment through damage. The
        // backup battery is the exception (it isn't a 0/1-powered subsystem).
        val plainSubsystem = system is SubSystem && system !is BackupBattery
        if (system.energyLevels <= 0) {
            w.int(0)
            return
        }

        w.int(system.energyLevels)
        val selectedPower = when {
            plainSubsystem -> 1
            system is MainSystem -> system.powerSelected
            else -> system.undamagedEnergy
        }
        w.int(selectedPower)
        w.int(system.damagedEnergyLevels)
        w.int(system.ionPowerLimit ?: 0)
        w.int((system.ionTimer * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        w.int((system.repairProgress * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        w.int((system.damageProgress * VanillaSaveFormat.TICKS_PER_SECOND).toInt())
        w.int(0) // battery_power
        w.int(system.hackedBy?.powerSelected ?: 0)
        w.bool(system.hackedBy != null) // the probe is on it, pulsing or not
        // Every system in a real FTL 1.6.14 save carries this triple: an
        // effectively-unlimited temporary capacity cap, no temporary loss,
        // and a divisor of one. Writing zeros instead makes vanilla treat the
        // system as having no available capacity - it drops the saved power
        // allocation and draws the system disabled (GitHub issue #181).
        w.int(1000) // tempcapacity_cap
        w.int(0) // tempcapacity_loss
        w.int(1) // tempcapacity_divisor
    }

    // Sprite paths verified to exist in the vanilla dat (img/stars/*).
    // Rotated per-beacon for variety.
    private val VERIFIED_SPRITES = listOf(
        "stars/planet_populated_orange.png",
        "stars/planet_gas_yellow.png",
        "stars/planet_peach.png",
        "stars/planet_populated_brown.png",
        "stars/planet_populated_dark.png",
    )

    private fun writeBeacon(w: VanillaSaveByteWriter, game: InGameState, beacon: Beacon) {
        val visited = beacon.visited
        w.int(if (visited) 1 else 0)
        if (visited) {
            // Background art: xftl generates this visually rather than
            // storing it, so write a valid generic entry with a sprite
            // path verified to exist in the dat.
            w.string("stars/bg_dullstars2.png")
            w.string(VERIFIED_SPRITES[beacon.pos.x % VERIFIED_SPRITES.size])
            w.int(0)
            w.int(0)
            w.int(180)
        }

        w.bool(visited || beacon.vanillaSeen) // seen

        // (the flagship is on its boss, not on the beacon it's at)
        val flagship = game.enemy?.takeIf { it.boss != null && it.health > 0 && beacon === game.currentBeacon }
        val ship = beacon.ship ?: flagship
        w.bool(ship != null)
        if (ship != null) {
            w.string(beacon.vanillaShipEvent ?: if (flagship != null) "LONG_FLEET" else vanillaEventName(beacon.event))
            w.string(ship.spec?.autoBlueprint?.resolve()?.name ?: "")
            w.int(ship.generationSeed ?: 0)
        }

        w.int(if (beacon.isOvertaken) 1 else 0) // fleet_presence
        w.bool(beacon.isUnderAttack) // under_attack

        w.bool(beacon.hasStore)
        if (beacon.hasStore) {
            writeStore(w, game, beacon)
        }
    }

    private fun writeStore(w: VanillaSaveByteWriter, game: InGameState, beacon: Beacon) {
        val data = beacon.getStore(game) ?: StoreData()

        // Vanilla's store: only the sections the store actually stocks are
        // written (2-4 shelves), each with EXACTLY three (avail, name, extra)
        // items - sold-out items keep their name with avail=0, and empty
        // sections are left out entirely. Vanilla's parser reads all three
        // items unconditionally, so inventing terminators hangs it (found by
        // the freeze bisect).
        val shelves = ArrayList<Triple<Int, Int, List<String?>>>()
        if (data.systems.any { it != null }) {
            shelves.add(Triple(VanillaSaveFormat.SHELF_SYSTEM, data.systems.size,
                data.systems.map { it?.name }))
        }
        if (data.weapons.any { it != null }) {
            shelves.add(Triple(VanillaSaveFormat.SHELF_WEAPON, data.weapons.size,
                data.weapons.map { it?.name }))
        }
        if (data.drones.any { it != null }) {
            shelves.add(Triple(VanillaSaveFormat.SHELF_DRONE, data.drones.size,
                data.drones.map { it?.name }))
        }
        if (data.augments.any { it != null }) {
            shelves.add(Triple(VanillaSaveFormat.SHELF_AUGMENT, data.augments.size,
                data.augments.map { it?.name }))
        }
        if (data.crew.any { it != null }) {
            shelves.add(Triple(VanillaSaveFormat.SHELF_CREW, data.crew.size,
                data.crew.map { it?.race?.name }))
        }

        w.int(shelves.size)
        for ((type, count, names) in shelves) {
            w.int(type)
            for (index in 0 until 3) {
                val name = names.getOrNull(index)
                if (name == null) {
                    // Sold-out slot: vanilla keeps the item with avail=0; the
                    // name is lost in xftl's model, so write a blank one.
                    w.bool(false)
                    w.string("")
                    w.int(0)
                } else {
                    w.bool(true)
                    w.string(name)
                    w.int(0) // extra data
                }
            }
        }

        w.int(data.availableResources.fuel)
        w.int(data.availableResources.missiles)
        w.int(data.availableResources.droneParts)
    }

    /**
     * The unmodelled encounter tail. Every real save examined starts it with
     * the four encounter-outcome event names, so those are written with the
     * current encounter's names (or vanilla's defaults), followed by empty
     * text and a zeroed blob. This is the one part of the file that hasn't
     * been byte-verified against vanilla's own writer - see the validation
     * checklist.
     */

    /** Vanilla's station direction: 0 down, 1 right, 2 up, 3 left. */
    private fun stationDirection(dir: Direction?): Int = when (dir) {
        Direction.DOWN -> 0
        Direction.RIGHT -> 1
        Direction.UP -> 2
        Direction.LEFT -> 3
        else -> STATION_NONE
    }

    private val Difficulty.saveFormatValue: Int
        get() = when (this) {
            Difficulty.EASY -> 0
            Difficulty.NORMAL -> 1
            Difficulty.HARD -> 2
        }
}
