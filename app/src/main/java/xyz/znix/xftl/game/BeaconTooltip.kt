package xyz.znix.xftl.game

import xyz.znix.xftl.sector.Beacon
import xyz.znix.xftl.sector.GameMap

/**
 * What the player can currently know about a beacon on the jump map.
 */
internal class BeaconMapInfo(
    val isCurrent: Boolean,
    val hasFlagship: Boolean,
    val willBeOvertaken: Boolean,
    val showBasicInfo: Boolean,
    val showAdvInfo: Boolean,
)

/**
 * List the translation keys that describe [beacon] in its jump map tooltip.
 */
internal fun beaconTooltipKeys(beacon: Beacon, info: BeaconMapInfo): List<String> {
    val keys = ArrayList<String>()

    if (info.isCurrent)
        keys += "map_current_loc"
    if (info.hasFlagship)
        keys += "map_boss_loc"
    if (beacon.isBase)
        keys += "map_base_loc"
    if (beacon.isExit)
        keys += "map_exit_loc"
    if (info.willBeOvertaken && !beacon.isOvertaken)
        keys += "map_rebels_loc"

    contentsKey(beacon, info)?.let { keys += it }
    keys += environmentKeys(beacon, info)

    return keys
}

private fun contentsKey(beacon: Beacon, info: BeaconMapInfo): String? = when {
    beacon.isOvertaken -> "map_fleet_loc"
    beacon.hasQuest && !beacon.visited -> "map_quest_loc"
    beacon.hasStore && info.showBasicInfo -> if (beacon.visited) "map_store_loc" else "map_merchant_loc"

    // The other texts describe a beacon the player left or has yet to reach.
    info.isCurrent -> null

    beacon.state == Beacon.State.VISITED_DANGER -> "map_hostile_loc"
    beacon.visited -> "map_nothing_loc"
    beacon.event.isLastStandRepair && !info.willBeOvertaken -> "map_repair_loc"
    beacon.event.isDistressBeacon && info.showBasicInfo && !info.willBeOvertaken -> "map_distress_loc"
    beacon.event.loadShipName != null && info.showAdvInfo -> "map_ship_loc"
    else -> "map_unvisited_loc"
}

private fun environmentKeys(beacon: Beacon, info: BeaconMapInfo): List<String> {
    val keys = ArrayList<String>()

    // The map always draws nebulae, so they need no visibility check.
    if (beacon.environmentType.isNebula) {
        keys += when (beacon.sector.info.sectorClass) {
            GameMap.SectorClass.NEBULA -> "map_nebula_fleet_loc"
            else -> "map_nebula_loc"
        }
    }

    if (!info.showAdvInfo || !beacon.showsHazardIcon)
        return keys

    when (beacon.environmentType) {
        Beacon.EnvironmentType.ASTEROID -> keys += "map_asteroid_loc"
        Beacon.EnvironmentType.SUN -> keys += "map_sun_loc"
        Beacon.EnvironmentType.PULSAR -> keys += "map_pulsar_loc"
        Beacon.EnvironmentType.ION_STORM -> keys += "map_ion_loc"
        Beacon.EnvironmentType.NORMAL, Beacon.EnvironmentType.NEBULA -> Unit
    }
    if (beacon.event.asbTarget != null)
        keys += "map_pds_loc"

    return keys
}
