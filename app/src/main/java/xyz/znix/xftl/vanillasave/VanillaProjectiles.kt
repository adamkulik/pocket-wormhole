package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.math.ConstFPoint
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.weapons.AbstractWeaponBlueprint
import xyz.znix.xftl.weapons.AbstractWeaponProjectile
import xyz.znix.xftl.weapons.LaserBlueprint
import xyz.znix.xftl.weapons.MissileBlueprint
import xyz.znix.xftl.weapons.PowerSurgeLaserProjectile
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Live laser (including ion) and missile projectiles in a format-11 save. */
internal object VanillaProjectiles {
    private const val LASER = 1
    private const val MISSILE = 3
    private const val SCALE = 1000f

    data class Shot(
        val kind: Int, val position: ConstFPoint, val goal: ConstPoint, val speed: Int,
        val owner: Int, val space: Int, val destination: Int, val entryAngle: Int,
        val image: String, val explosion: String, val missed: Boolean, val damage: ShotDamage,
    )

    data class ShotDamage(
        val hull: Int, val piercing: Int, val fire: Int, val breach: Int,
        val ion: Int, val system: Int, val crew: Int, val hullBuster: Boolean,
        val lockdown: Boolean, val shard: Boolean, val stunChance: Int, val stun: Int,
    ) {
        fun matches(type: AbstractWeaponBlueprint, baseHull: Int = type.damage): Boolean =
            piercing == type.shieldPiercing && fire == type.fireChance && breach == type.breachChance &&
                system == type.sysDamage && crew == type.personnelDamage && hullBuster == (type.hullBust > 0) &&
                lockdown == type.lockdown && !shard && stunChance == type.stunChance && stun == type.stun && hull == baseHull &&
                (ion == type.ionDamage ||
                    type.boost?.type == AbstractWeaponBlueprint.BoostType.DAMAGE &&
                    type.ionDamage > 0 && ion >= type.ionDamage)
    }

    fun read(r: VanillaSaveReader): List<Shot> = buildList {
        val count = r.int()
        require(count in 0..r.remaining / 4) { "Bad projectile count $count" }
        repeat(count) {
            val kind = r.int()
            if (kind == 0) return@repeat
            check(kind in 1..6) { "Unknown projectile type $kind" }
            VanillaSaveParser.trace?.invoke(r.pos, "projectile$kind@${r.pos}")
            val position = ConstFPoint(r.int() / SCALE, r.int() / SCALE)
            repeat(2) { r.int() } // Previous position.
            val speed = r.int()
            val goal = ConstPoint((r.int() / SCALE).roundToInt(), (r.int() / SCALE).roundToInt())
            r.int() // Heading, derived from the route.
            val owner = r.int()
            r.int() // Projectile id.
            val damage = readDamage(r)
            r.int() // Lifespan.
            val destination = r.int()
            val space = r.int()
            r.int() // Target id.
            val dead = r.bool()
            val explosion = r.string()
            val image = r.string()
            repeat(16) { r.int() } // Two animations and previous frame's movement.
            val missed = r.bool()
            val hit = r.bool()
            repeat(3) { r.string() } // Impact sounds.
            val angle = r.int()
            val dying = r.bool()
            val passed = r.bool()
            val type = r.int()
            r.bool() // Target indicator.
            when (kind) {
                LASER -> repeat(2) { r.int() }
                4 -> repeat(5) { r.int() }
                5 -> repeat(25) { r.int() }
                6 -> repeat(12) { r.int() }
            }
            if ((kind == MISSILE || kind == LASER && type == 4) && !dead && !dying && !hit && !passed) {
                add(Shot(kind, position, goal, speed, owner, space, destination, angle, image, explosion, missed, damage))
            }
        }
    }

    private fun readDamage(r: VanillaSaveReader): ShotDamage {
        val hull = r.int()
        val piercing = r.int()
        val fire = r.int()
        val breach = r.int()
        val ion = r.int()
        val system = r.int()
        val crew = r.int()
        val hullBuster = r.bool()
        repeat(2) { r.int() } // Damage owner and projectile id.
        return ShotDamage(hull, piercing, fire, breach, ion, system, crew, hullBuster,
            r.bool(), r.bool(), r.int(), r.int())
    }

    @JvmStatic
    fun restore(data: VanillaSaveData, player: Ship, enemy: Ship) {
        val ships = listOf(player, enemy)
        val weapons = player.sys.blueprintManager.blueprints.values.filterIsInstance<AbstractWeaponBlueprint>()
            .sortedBy { it.name }
        for (shot in data.projectiles) {
            val owner = ships.getOrNull(shot.owner) ?: continue
            val space = ships.getOrNull(shot.space) ?: continue
            val target = ships.getOrNull(shot.destination) ?: continue
            if (target == owner) continue
            val room = target.rooms.firstOrNull { it.containsShipSpace(shot.goal) } ?: continue

            val installed = owner.hardpoints.mapNotNull { it.weapon?.type }
            val compatible = (installed + weapons).filter {
                ((shot.kind == LASER && it is LaserBlueprint) || (shot.kind == MISSILE && it is MissileBlueprint)) &&
                    it.projectile == shot.image && shot.damage.matches(it) &&
                    shot.speed == (it.speed ?: if (it is LaserBlueprint) 60 else 35) * 1000
            }
            val blueprint = compatible.firstOrNull { it.explosion == shot.explosion } ?: compatible.firstOrNull()
            val heavyLaser = player.sys.blueprintManager.getOrNull("LASER_HEAVY_1") as? LaserBlueprint
            val projectile = when (blueprint) {
                is LaserBlueprint -> blueprint.LaserProjectile(room)
                is MissileBlueprint -> blueprint.MissileProjectile(room)
                else -> {
                    if (shot.kind != LASER || owner != enemy || !data.nearbyShipIsFlagship || data.flagshipStage != 3 ||
                        heavyLaser?.projectile != shot.image ||
                        !shot.damage.matches(heavyLaser, baseHull = 1)) continue
                    PowerSurgeLaserProjectile(heavyLaser, room)
                }
            }
            projectile.chainDamage = shot.damage.ion - projectile.type.ionDamage
            projectile.drawUnderShip = space != target
            if (shot.entryAngle in 0..360) {
                projectile.entryAngle = Math.toRadians(shot.entryAngle.toDouble()).toFloat()
            }
            if (shot.missed) projectile.restoreMiss()
            val goal = if (space == target) shot.goal else ConstPoint(shot.position.x, -5000)
            if (shot.position.xf !in -800f..800f || shot.position.yf !in -800f..800f) continue
            projectile.restoreInFlightPath(shot.position, goal, space)
            space.projectiles += projectile
        }
    }

    fun write(w: VanillaSaveByteWriter, player: Ship, enemy: Ship?) {
        if (enemy == null) {
            w.int(0)
            return
        }
        val ships = listOf(player, enemy)
        val shots = ships.flatMap { space ->
            space.projectiles.filterIsInstance<AbstractWeaponProjectile>().filter {
                it.isInFlight && (it.type is LaserBlueprint || it.type is MissileBlueprint) &&
                    it.targetShip in ships && !it.type.noSysDamage && !it.type.noPersonnelDamage
            }.map { space to it }
        }
        w.int(shots.size)
        for ((index, shot) in shots.withIndex()) {
            val (space, projectile) = shot
            writeShot(w, ships, space, projectile, index + 100)
        }
    }

    private fun writeShot(
        w: VanillaSaveByteWriter, ships: List<Ship>, space: Ship, shot: AbstractWeaponProjectile, id: Int,
    ) {
        val kind = if (shot is MissileBlueprint.MissileProjectile) MISSILE else LASER
        val target = shot.target.ship
        val destination = ships.indexOf(target)
        val owner = 1 - destination
        val current = ships.indexOf(space)
        val goal = shot.calculateTargetPosition()
        val pos = shot.position
        val damage = shot.computeDamage()
        val heading = if (space == target) atan2(goal.y - pos.yf, goal.x - pos.xf) else (-Math.PI / 2).toFloat()

        w.int(kind)
        repeat(2) { // Current and previous position.
            w.int((pos.xf * SCALE).roundToInt())
            w.int((pos.yf * SCALE).roundToInt())
        }
        w.int(shot.speed * 1000 / 16)
        w.int(goal.x * 1000); w.int(goal.y * 1000)
        w.int(angleUnits(heading))
        w.int(owner); w.int(id)
        w.int(damage.hullDamage); w.int(shot.type.shieldPiercing)
        w.int(damage.fireChance / 10); w.int(damage.breachChance / 10)
        w.int(damage.ionDamage); w.int(damage.pureSysDamage); w.int(damage.pureCrewDamage / 15)
        w.bool(damage.emptyRoomBonus > 0)
        w.int(-1); w.int(if (kind == LASER) id else -1)
        w.bool(damage.lockdown); w.bool(false)
        w.int(damage.stunChance / 10); w.int(damage.stunDuration)
        w.int(2000) // Lifetime in ticks.
        w.int(destination); w.int(current); w.int(destination)
        w.bool(false) // Dead.
        w.string(shot.type.explosion.orEmpty()); w.string(shot.type.projectile.orEmpty())
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Impact animation.
        w.bool(kind == LASER); w.bool(kind == LASER)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Flight animation.
        w.int(0); w.int(0) // Previous frame's movement.
        w.bool(shot.isKnownMiss); w.bool(false)
        w.string(shot.type.hitShipSounds?.names?.firstOrNull().orEmpty())
        w.string(shot.type.hitShieldSounds?.names?.firstOrNull().orEmpty())
        w.string(shot.type.missSounds?.names?.firstOrNull() ?: "miss")
        w.int(Math.toDegrees(shot.entryAngle.toDouble()).roundToInt().mod(360))
        w.bool(false); w.bool(false) // Dying, passed target.
        w.int(if (kind == LASER) 4 else 1); w.bool(false) // Collision type, target indicator.
        if (kind == LASER) repeat(2) { w.int(0) } // Spin.
    }

    private fun angleUnits(radians: Float): Int = (Math.toDegrees(radians.toDouble()) * 1000).roundToInt()
}
