package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.drones.CombatDrone
import xyz.znix.xftl.math.ConstFPoint
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.math.IPoint
import xyz.znix.xftl.math.Point
import xyz.znix.xftl.systems.SelectedTarget
import xyz.znix.xftl.weapons.BeamBlueprint
import xyz.znix.xftl.weapons.DroneBlueprint
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The format-11 extension for a beam already sweeping across a ship. */
internal object VanillaBeams {
    const val TYPE = 5
    private const val SCALE = 1000f
    private const val PIXELS_PER_SPEED_UNIT = 16f

    data class Sweep(
        val origin: ConstFPoint, val start: ConstFPoint, val end: ConstFPoint,
        val tip: ConstFPoint, val lastContact: ConstFPoint, val length: Int, val fromDrone: Boolean,
        val superShieldReady: Boolean,
    )

    data class Export(val swipe: BeamBlueprint.ActiveSwipe, val muzzle: IPoint, val fromDrone: Boolean)

    fun read(r: VanillaSaveReader): Sweep {
        r.readPoint() // The emitting line's endpoint in the firing ship's space.
        val origin = r.readPoint()
        r.readPoint() // The line's shield intersection.
        val tip = r.readPoint()
        val end = r.readPoint()
        val start = r.readPoint()
        r.int() // The beam's lifetime.
        val length = (r.int() / SCALE).roundToInt()
        r.int()
        val lastContact = r.readPoint()
        repeat(5) { r.int() } // Animation time, last damage, emission angle, timer and shield penetration.
        val fromDrone = r.bool() // Source and target in the same space.
        val superShieldReady = r.bool()
        r.int() // Moving target id (normally the destination ship id).
        return Sweep(origin, start, end, tip, lastContact, length, fromDrone, superShieldReady)
    }

    private fun VanillaSaveReader.readPoint() = ConstFPoint(int() / SCALE, int() / SCALE)

    private fun mounts(ship: Ship): List<Pair<BeamBlueprint.BeamInstance, IPoint>> {
        val guns = ship.hardpoints.mapNotNull { hardpoint ->
            val beam = hardpoint.weapon as? BeamBlueprint.BeamInstance
            beam?.takeIf { it.isPowered }?.let { it to hardpoint.spec.position }
        }
        return guns + ship.artillery.mapNotNull { system ->
            system.poweredBeam?.let { it to system.beamMountPosition }
        }
    }

    fun restore(shot: VanillaProjectiles.Shot, owner: Ship, target: Ship, savedOwner: VanillaSaveData.ShipData?,
                mount: BeamBlueprint.BeamInstance? = null, delay: Float = 0f) {
        val sweep = shot.beam ?: return
        val sourceSpace = if (sweep.fromDrone) shot.destination else shot.owner
        if (shot.space != sourceSpace || owner == target || sweep.length !in 1..2000 || shot.speed <= 0) return
        val dx = sweep.end.xf - sweep.start.xf
        val dy = sweep.end.yf - sweep.start.yf
        val distance = sqrt(dx * dx + dy * dy)
        if (distance == 0f) return

        val travelled = ((sweep.tip.xf - sweep.start.xf) * dx + (sweep.tip.yf - sweep.start.yf) * dy) / distance
        val progress = (travelled / sweep.length).coerceIn(0f, 1f)
        if (progress >= 1f) return

        fun compatible(beam: BeamBlueprint.BeamInstance) =
            !beam.isFiring && beam.type.projectile == shot.image && shot.damage.matches(beam.type)

        val beam = if (sweep.fromDrone) {
            if (savedOwner == null) return
            val candidates = owner.drones?.drones.orEmpty().mapIndexedNotNull { slot, info ->
                val pod = savedOwner.drones.getOrNull(slot)?.combatPod ?: return@mapIndexedNotNull null
                val drone = info?.instance as? CombatDrone ?: return@mapIndexedNotNull null
                val gun = drone.beamWeapon ?: return@mapIndexedNotNull null
                if (drone.targetShip != target || !drone.isRunning || pod.space != shot.space || !compatible(gun))
                    return@mapIndexedNotNull null
                Triple(drone, gun, pod)
            }
            val nearest = candidates.minByOrNull { (_, _, pod) -> pod.position.distToSq(shot.position) }
            if (nearest != null) {
                val (drone, gun, pod) = nearest
                drone.resumeBeam(pod.position, pod.waypoint)
                gun
            } else {
                // Vanilla keeps the emitted beam alive even if its drone is no longer deployed.
                val type = savedOwner.drones.asSequence().mapNotNull { pod ->
                    val blueprint = owner.sys.blueprintManager.getOrNull(pod.name) as? DroneBlueprint
                    blueprint?.weaponBlueprint as? BeamBlueprint
                }.filter { it.projectile == shot.image && shot.damage.matches(it) }
                    .minByOrNull { abs(it.length - sweep.length) } ?: return
                type.BeamInstance(owner).also { target.detachedBeams += it }
            }
        } else if (mount != null) {
            mount.takeIf { compatible(it) } ?: return
        } else {
            mounts(owner).filter { (gun, _) -> compatible(gun) }
                .minWithOrNull(compareBy({ (gun, _) -> abs((gun.type as BeamBlueprint).length - sweep.length) },
                    { (_, mount) -> mount.distToSq(shot.position) }))?.first ?: return
        }

        val aim = SelectedTarget.BeamAim(beam, owner.hardpoints.indexOfFirst { it.weapon == beam }, target,
            sweep.start.toPixel())
        aim.angle = atan2(dy, dx)
        aim.length = sweep.length
        beam.forceSetPowered(true) // Artillery's next update will keep it powered.
        val lastContact = sweep.lastContact.takeIf { progress > 0f && it.xf > -10000 && it.yf > -10000 } ?: sweep.tip
        beam.resumeSwipe(aim, sweep.origin.toPixel(), progress,
            shot.speed / SCALE * PIXELS_PER_SPEED_UNIT, lastContact.toPixel().takeIf { progress > 0f },
            sweep.superShieldReady, delay)
    }

    private fun ConstFPoint.toPixel() = ConstPoint(kotlin.math.floor(xf).toInt(), kotlin.math.floor(yf).toInt())

    fun active(ships: List<Ship>): List<Export> = ships.flatMap { ship ->
        val mounted = mounts(ship).mapNotNull { (beam, muzzle) -> export(beam, muzzle, ships, false) }
        val drones = ship.drones?.drones.orEmpty().mapNotNull { info ->
            val drone = info?.instance as? CombatDrone ?: return@mapNotNull null
            activeDrone(drone, ships)
        }
        val detached = ship.detachedBeams.mapNotNull { beam ->
            val swipe = beam.activeSwipe()?.takeIf { it.source in ships && it.aim.targetShip in ships }
                ?: return@mapNotNull null
            Export(swipe, swipe.origin, true)
        }
        mounted + drones + detached
    }

    fun activeDrone(drone: CombatDrone, ships: List<Ship>): Export? {
        if (!drone.isRunning) return null
        val beam = drone.beamWeapon ?: return null
        val pos = drone.flightController.position
        return export(beam, ConstFPoint(pos.xf, pos.yf), ships, true)
    }

    private fun export(beam: BeamBlueprint.BeamInstance, muzzle: IPoint, ships: List<Ship>, fromDrone: Boolean): Export? {
        if (beam.type.noSysDamage || beam.type.noPersonnelDamage) return null
        val swipe = beam.activeSwipe()?.takeIf { it.aim.targetShip in ships } ?: return null
        return Export(swipe, muzzle, fromDrone)
    }

    fun write(w: VanillaSaveByteWriter, ships: List<Ship>, beam: Export, id: Int) {
        val (swipe, muzzle, fromDrone) = beam
        val aim = swipe.aim
        val owner = ships.indexOf(swipe.source)
        val destination = ships.indexOf(aim.targetShip)
        val type = aim.beamWeapon.type
        val start = ConstFPoint(aim.startShipPoint.x.toFloat(), aim.startShipPoint.y.toFloat())
        val delta = ConstFPoint(aim.length * cos(aim.angle), aim.length * sin(aim.angle))
        val end = start + delta
        val continuousTip = ConstFPoint(start.xf + delta.xf * swipe.progress, start.yf + delta.yf * swipe.progress)
        val lastContact = swipe.lastContact
        // PW advances the render cursor after sampling damage. On a tile boundary,
        // save the last sampled pixel so vanilla still processes the next tile.
        val tip = if (lastContact != null && !sameTile(aim.targetShip, lastContact, continuousTip.toPixel())) {
            lastContact
        } else continuousTip
        val angle = if (fromDrone) atan2((tip.y - muzzle.y).toDouble(), (tip.x - muzzle.x).toDouble())
            else if (owner == 0) 0.0 else -Math.PI / 2
        val emission = (Math.toDegrees(angle) * 1000).roundToInt().mod(360000)

        w.int(TYPE)
        repeat(2) { w.point(muzzle) } // Current and previous source position.
        w.int((swipe.pixelsPerSecond / PIXELS_PER_SPEED_UNIT * SCALE).roundToInt())
        w.point(tip)
        w.int(emission)
        w.int(owner); w.int(id)
        VanillaProjectiles.writeDamage(w, swipe.damage, type.shieldPiercing, -1, -1)
        w.int(2000) // Lifetime of the common projectile record.
        w.int(destination); w.int(if (fromDrone) destination else owner); w.int(destination)
        w.bool(false) // Dead.
        w.string(type.explosion ?: "explosion_missile1"); w.string(type.projectile.orEmpty())
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Impact animation.
        w.bool(true); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Contact animation.
        w.int(0); w.int(0) // The source doesn't move.
        w.bool(false); w.bool(false)
        repeat(3) { w.string("") }
        w.int(-1); w.bool(false); w.bool(false)
        w.int(5); w.bool(false)

        val emissionEnd = ConstFPoint((muzzle.x + 2000 * cos(angle)).toFloat(), (muzzle.y + 2000 * sin(angle)).toFloat())
        w.point(emissionEnd)
        w.point(if (fromDrone) muzzle else swipe.origin)
        w.point(tip); w.point(tip) // Recomputed on the next collision update.
        w.point(end); w.point(start)
        w.int(1000); w.int(aim.length * 1000)
        w.int(-125)
        if (swipe.progress == 0f && lastContact == null) {
            w.int(Int.MIN_VALUE); w.int(Int.MIN_VALUE) // No collisions processed yet.
        } else {
            w.point(tip) // Last contact: the portion up to here has already been processed.
        }
        w.int(0); w.int(swipe.hullDamageThroughShields ?: 0); w.int(emission)
        w.int(0) // Timer.
        w.bool(swipe.hullDamageThroughShields != null)
        w.bool(fromDrone); w.bool(swipe.superShieldReady)
        w.int(destination) // Moving target id, used by vanilla when reconnecting the beam on load.
    }

    private fun sameTile(ship: Ship, first: IPoint, second: IPoint): Boolean {
        val firstTile = Point(first)
        val secondTile = Point(second)
        ship.screenPosToShipPos(firstTile)
        ship.screenPosToShipPos(secondTile)
        return firstTile == secondTile
    }

    private fun VanillaSaveByteWriter.point(point: IPoint) {
        if (point is ConstFPoint) {
            int((point.xf * SCALE).roundToInt()); int((point.yf * SCALE).roundToInt())
        } else {
            int(point.x * 1000); int(point.y * 1000)
        }
    }
}
