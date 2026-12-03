package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.environment.AsteroidProjectile
import xyz.znix.xftl.math.ConstFPoint
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.weapons.ASBProjectile
import xyz.znix.xftl.weapons.AbstractWeaponProjectile
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Live environmental projectiles, which have a target but no firing ship. */
internal object VanillaHazards {
    const val ASTEROID = 2
    const val ASB = 6
    private const val SCALE = 1000f

    data class AsbFlight(val launch: ConstFPoint, val passedTarget: Boolean, val missed: Boolean)

    fun readAsb(r: VanillaSaveReader): AsbFlight {
        val launch = ConstFPoint(r.int() / SCALE, r.int() / SCALE)
        val passed = r.bool()
        r.int() // Current flight animation scale.
        val missed = r.bool() // Also set for decorative bolts.
        repeat(7) { r.int() } // Impact smoke animation.
        return AsbFlight(launch, passed, missed)
    }

    fun restore(shot: VanillaProjectiles.Shot, space: Ship, target: Ship) {
        if (shot.owner != -1) return
        if (shot.position.xf !in -800f..800f || shot.position.yf !in -800f..800f) return
        val asb = shot.asb
        if (asb?.passedTarget == true) return
        val room = target.rooms.firstOrNull { it.containsShipSpace(shot.goal) } ?: return

        val projectile = when {
            shot.kind == ASTEROID && space == target && shot.damage.hull == 1 -> AsteroidProjectile(room)
            asb != null && shot.image == "pds" && shot.damage.hull == 3 -> ASBProjectile(room, true)
            else -> return
        }
        if (shot.missed || asb?.missed == true) projectile.restoreMiss()
        val goal = if (space == target) shot.goal else {
            // Vanilla PDS can begin in the other ship's space, before it
            // switches over and starts flying toward the aim point.
            val angle = Math.toRadians(shot.heading / 1000.0)
            ConstPoint(shot.position.x + (5000 * cos(angle)).roundToInt(),
                shot.position.y + (5000 * sin(angle)).roundToInt())
        }
        projectile.drawUnderShip = space != target
        projectile.restoreInFlightPath(shot.position, goal, space)
        if (projectile is ASBProjectile && asb != null) {
            projectile.impactPoint = shot.goal
            projectile.restoreLaunchPosition(asb.launch)
        }
        space.projectiles += projectile
    }

    fun write(w: VanillaSaveByteWriter, ships: List<Ship>, space: Ship, shot: AbstractWeaponProjectile, id: Int) {
        val asb = shot as? ASBProjectile
        val destination = ships.indexOf(shot.target.ship)
        val goal = asb?.impactPoint ?: shot.targetPos
        val position = shot.position
        val missed = shot.isKnownMiss
        val scale = if (asb == null) 1000 else
            ((1f + (position - asb.launchPosition).fLength / 74f) * SCALE).roundToInt().coerceAtMost(12000)

        w.int(if (asb == null) ASTEROID else ASB)
        repeat(2) {
            w.int((position.xf * SCALE).roundToInt()); w.int((position.yf * SCALE).roundToInt())
        }
        w.int(shot.speed * 1000 / 16)
        w.int(goal.x * 1000); w.int(goal.y * 1000)
        w.int((Math.toDegrees(shot.rotation.toDouble()) * SCALE).roundToInt())
        w.int(-1); w.int(id)
        VanillaProjectiles.writeDamage(w, shot.computeDamage(), shot.type.shieldPiercing, -1, if (asb == null) id else -1)
        w.int(2000)
        w.int(destination); w.int(ships.indexOf(space)); w.int(destination)
        w.bool(false) // Dead.
        w.string(if (asb == null) shot.type.explosion.orEmpty() else "explosion_big4")
        w.string(if (asb == null) "" else "pds")
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Impact animation.
        w.bool(asb != null); w.bool(asb != null)
        val animationOffset = if (asb == null) -1000 else 0
        w.int(0); w.int(0); w.int(scale); w.int(animationOffset); w.int(animationOffset) // Flight animation.
        w.int(0); w.int(0) // Previous movement, recomputed on update.
        w.bool(shot.isKnownMiss); w.bool(false)
        w.string("hitHull1"); w.string("hitShield1"); w.string("miss")
        w.int(-1); w.bool(false); w.bool(false) // Entry angle, dying, passed target.
        w.int(if (asb == null) 2 else 5); w.bool(false)

        if (asb != null) {
            w.int((asb.launchPosition.xf * SCALE).roundToInt())
            w.int((asb.launchPosition.yf * SCALE).roundToInt())
            w.bool(false); w.int(scale); w.bool(missed)
            w.bool(false); w.bool(false)
            w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // No impact smoke before the hit.
        }
    }
}
