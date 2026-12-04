package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.drones.CombatDrone
import xyz.znix.xftl.math.ConstPoint
import kotlin.math.roundToInt

/**
 * The flight of deployed combat drones (vanilla's `SpaceDrone` pod).
 *
 * Without it a drone that was flying when the game was saved starts again
 * from a random point, and vanilla, given an armed drone whose pod is empty
 * (no flight, `lifespan` 0), launches it anew and takes another drone part.
 */
object VanillaDrones {
    /** Vanilla's `lifespan` for an ordinary drone: it never runs out. */
    const val LIFESPAN_FOREVER = Int.MAX_VALUE

    /** Puts [ship]'s deployed combat drones where they were in the save. */
    @JvmStatic
    fun restoreFlights(ship: Ship, saved: VanillaSaveData.ShipData, ships: List<Ship>) {
        val slots = ship.drones?.drones ?: return
        for ((slot, info) in slots.withIndex()) {
            val drone = info?.instance as? CombatDrone ?: continue
            val pod = saved.drones.getOrNull(slot)?.combatPod ?: continue
            val waypoint = pod.waypoint ?: continue
            if (!drone.isPowered || ships.getOrNull(pod.space) != drone.targetShip) continue
            drone.resumeFlight(pod.position,
                ConstPoint(waypoint.xf.roundToInt(), waypoint.yf.roundToInt()))
        }
    }

    /** Whether [drone] is out in space with a flight to save. */
    fun inFlight(drone: CombatDrone?, ships: List<Ship>): Boolean =
        drone != null && drone.isPowered && drone.targetShip in ships

    /**
     * A flying combat drone's pod, laid out as [VanillaSaveWriter]'s inert
     * pod: 29 ints, the death animation, then the combat drone's 5 ints.
     */
    fun writeFlightPod(w: VanillaSaveByteWriter, drone: CombatDrone, space: Int, beamActive: Boolean) {
        val flight = drone.flightController
        val pos = flight.position
        val x = (pos.xf * 1000).roundToInt()
        val y = (pos.yf * 1000).roundToInt()
        val vel = flight.velocity
        // Vanilla's previous position is one frame (1/60 s) back.
        val prevX = ((pos.xf - vel.xf / 60f) * 1000).roundToInt()
        val prevY = ((pos.yf - vel.yf / 60f) * 1000).roundToInt()
        w.int(0); w.int(space); w.int(space)
        w.int(x); w.int(y)
        if (beamActive) { w.int(x); w.int(y) } else { w.int(prevX); w.int(prevY) }
        val waypoint = flight.waypoint
        w.int(waypoint.x * 1000); w.int(waypoint.y * 1000)
        repeat(6) { w.int(0) }
        // Buildup, stationary time, cooldown: a beam drone is holding still.
        w.int(0); w.int(if (beamActive) 500 else 0); w.int(0)
        val angle = (Math.toDegrees(flight.rotation.toDouble()) * 1000).roundToInt()
        w.int(angle); w.int(angle)
        w.int(0) // Exhaust.
        w.int(if (beamActive) -1 else LIFESPAN_FOREVER)
        repeat(7) { w.int(0) }
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0)
        w.int(x); w.int(y); w.int(0); w.int(angle); w.int(0)
    }
}
