package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Ship
import xyz.znix.xftl.augments.AugmentBlueprint
import xyz.znix.xftl.environment.AsteroidProjectile
import xyz.znix.xftl.math.ConstFPoint
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.weapons.AbstractWeaponBlueprint
import xyz.znix.xftl.weapons.AbstractWeaponProjectile
import xyz.znix.xftl.weapons.ASBProjectile
import xyz.znix.xftl.weapons.BombBlueprint
import xyz.znix.xftl.weapons.Damage
import xyz.znix.xftl.weapons.FlakBlueprint
import xyz.znix.xftl.weapons.LaserBlueprint
import xyz.znix.xftl.weapons.MissileBlueprint
import xyz.znix.xftl.weapons.PowerSurgeLaserProjectile
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Live projectiles in a format-11 save. */
internal object VanillaProjectiles {
    private const val LASER = 1
    private const val MISSILE = 3
    private const val BOMB = 4
    private const val FLAK_COLLISION_TYPE = 2
    private const val SCALE = 1000f
    private val EMPTY_DAMAGE = ShotDamage(0, 0, 0, 0, 0, 0, 0, false, false, false, 0, 0)

    data class Shot(
        val kind: Int, val position: ConstFPoint, val goal: ConstPoint, val speed: Int,
        val owner: Int, val space: Int, val destination: Int, val entryAngle: Int,
        val image: String, val explosion: String, val missed: Boolean, val damage: ShotDamage, val flak: Boolean,
        val bomb: BombState? = null, val beam: VanillaBeams.Sweep? = null, val heading: Int = 0,
        val asb: VanillaHazards.AsbFlight? = null,
    )

    data class BombState(val missed: Boolean, val fuseTicks: Int, val superShield: Boolean, val fadeRemaining: Float,
                         val arrived: Boolean)

    data class ShotDamage(
        val hull: Int, val piercing: Int, val fire: Int, val breach: Int,
        val ion: Int, val system: Int, val crew: Int, val hullBuster: Boolean,
        val lockdown: Boolean, val shard: Boolean, val stunChance: Int, val stun: Int,
    ) {
        val harmless: Boolean get() = this == EMPTY_DAMAGE

        fun matches(type: AbstractWeaponBlueprint, baseHull: Int = type.damage): Boolean =
            piercing == type.shieldPiercing && fire == type.fireChance && breach == type.breachChance &&
                system == type.sysDamage && crew == type.personnelDamage && hullBuster == (type.hullBust > 0) &&
                lockdown == type.lockdown && !shard && stunChance == type.stunChance && stun == type.stun && hull == baseHull &&
                (ion == type.ionDamage ||
                    type.boost?.type == AbstractWeaponBlueprint.BoostType.DAMAGE &&
                    type.ionDamage > 0 && ion >= type.ionDamage)
    }

    fun read(r: VanillaSaveReader, queued: Boolean = false): List<Shot> = buildList {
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
            // Round down to keep a flak impact in the original tile, also at room edges.
            val goal = ConstPoint(Math.floorDiv(r.int(), 1000), Math.floorDiv(r.int(), 1000))
            val heading = r.int()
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
            repeat(7) { r.int() } // Impact animation.
            val flightPlaying = r.bool()
            r.bool(); r.int() // Loop, frame.
            val flightProgress = r.int()
            repeat(5) { r.int() } // Speed, position and previous frame's movement.
            val missed = r.bool()
            val hit = r.bool()
            repeat(3) { r.string() } // Impact sounds.
            val angle = r.int()
            val dying = r.bool()
            val passed = r.bool()
            val type = r.int()
            r.bool() // Target indicator.
            var bomb: BombState? = null
            var beam: VanillaBeams.Sweep? = null
            var asb: VanillaHazards.AsbFlight? = null
            when (kind) {
                LASER -> repeat(2) { r.int() }
                BOMB -> {
                    val bombMissed = r.bool()
                    val fuse = r.int()
                    val superShield = r.bool()
                    r.bool() // Zoltan shield bypass, already resolved at arrival.
                    val arrived = r.bool()
                    if (arrived && fuse > 0 || queued && !arrived) {
                        val fade = if (flightPlaying) (flightProgress / SCALE).coerceIn(0f, 1f) else 0f
                        bomb = BombState(bombMissed, fuse, superShield, fade, arrived)
                    }
                }
                VanillaBeams.TYPE -> beam = VanillaBeams.read(r)
                VanillaHazards.ASB -> asb = VanillaHazards.readAsb(r)
            }
            val flak = kind == LASER && type == FLAK_COLLISION_TYPE
            val asteroid = kind == VanillaHazards.ASTEROID && owner == -1 && type == 2 && damage.hull == 1
            val supported = kind == MISSILE || kind == LASER && type == 4 || flak || bomb != null || beam != null ||
                asteroid || asb != null && !asb.passedTarget
            if (supported && !dead && !dying && (beam != null || !hit && !passed)) {
                add(Shot(kind, position, goal, speed, owner, space, destination, angle, image, explosion, missed, damage,
                    flak, bomb, beam, heading, asb))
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
    fun restore(data: VanillaSaveData, player: Ship, enemy: Ship?) {
        if (data.projectiles.isEmpty()) return
        val ships = listOfNotNull(player, enemy)
        val weapons = player.sys.blueprintManager.blueprints.values.filterIsInstance<AbstractWeaponBlueprint>()
            .sortedBy { it.name }
        for (shot in data.projectiles) {
            val space = ships.getOrNull(shot.space) ?: continue
            val target = ships.getOrNull(shot.destination) ?: continue
            if (shot.kind == VanillaHazards.ASTEROID || shot.asb != null) {
                VanillaHazards.restore(shot, space, target)
                continue
            }
            val owner = ships.getOrNull(shot.owner) ?: continue
            if (shot.beam != null) {
                val savedOwner = (if (owner == player) data.ship else data.nearbyShip) ?: continue
                VanillaBeams.restore(shot, owner, target, savedOwner)
                continue
            }
            if (shot.bomb == null && (target == owner || shot.position.xf !in -800f..800f || shot.position.yf !in -800f..800f)) continue
            val room = target.rooms.firstOrNull { it.containsShipSpace(shot.goal) }
                ?: (if (shot.flak) target.rooms.minByOrNull { it.pixelCentre.distToSq(shot.goal) } else null)
                ?: continue

            val installed = owner.hardpoints.mapNotNull { it.weapon?.type }
            val bomb = shot.bomb
            if (bomb != null) {
                if (space != target) continue
                val type = (installed + weapons).asSequence().filterIsInstance<BombBlueprint>().firstOrNull {
                    it.projectile == shot.image && shot.damage.matches(it)
                } ?: continue
                val restored = type.makeBomb(room, bomb.missed || shot.missed, bomb.superShield, owner)
                val seconds = bomb.fuseTicks / SCALE + bomb.fadeRemaining * restored.animation.spec.totalTime
                restored.restoreFuse(shot.position, seconds)
                target.projectiles += restored
                continue
            }
            val projectile = if (shot.flak) {
                (installed + weapons).asSequence().filterIsInstance<FlakBlueprint>().filter {
                    shot.speed == (it.speed ?: 60) * 1000 && (shot.damage.harmless || shot.damage.matches(it))
                }.firstNotNullOfOrNull { it.restoreShard(room, shot.image, shot.damage.harmless, shot.goal) }
            } else {
                val compatible = (installed + weapons).filter {
                    ((shot.kind == LASER && it is LaserBlueprint) || (shot.kind == MISSILE && it is MissileBlueprint)) &&
                        it.projectile == shot.image && shot.damage.matches(it) &&
                        shot.speed == (it.speed ?: if (it is LaserBlueprint) 60 else 35) * 1000
                }
                when (val blueprint = compatible.firstOrNull { it.explosion == shot.explosion } ?: compatible.firstOrNull()) {
                    is LaserBlueprint -> blueprint.LaserProjectile(room)
                    is MissileBlueprint -> blueprint.MissileProjectile(room)
                    else -> {
                        val heavy = player.sys.blueprintManager.getOrNull("LASER_HEAVY_1") as? LaserBlueprint
                        if (shot.kind != LASER || owner != enemy || !data.nearbyShipIsFlagship || data.flagshipStage != 3 ||
                            heavy?.projectile != shot.image || !shot.damage.matches(heavy, baseHull = 1)) continue
                        PowerSurgeLaserProjectile(heavy, room)
                    }
                }
            } ?: continue
            projectile.chainDamage = shot.damage.ion - projectile.type.ionDamage
            projectile.drawUnderShip = space != target
            if (shot.entryAngle in 0..360) {
                projectile.entryAngle = Math.toRadians(shot.entryAngle.toDouble()).toFloat()
            }
            if (shot.missed) projectile.restoreMiss()
            val goal = if (space == target) shot.goal else ConstPoint(shot.position.x, -5000)
            projectile.restoreInFlightPath(shot.position, goal, space)
            space.projectiles += projectile
        }
    }

    fun write(w: VanillaSaveByteWriter, player: Ship, enemy: Ship?) {
        val ships = listOfNotNull(player, enemy)
        val shots = ships.flatMap { space ->
            space.projectiles.filter { shot ->
                when (shot) {
                    is AsteroidProjectile -> shot.isInFlight && shot.targetShip in ships
                    is ASBProjectile -> shot.isReal && shot.isInFlight && shot.targetShip in ships
                    is AbstractWeaponProjectile -> enemy != null && shot.isInFlight && shot.targetShip in ships &&
                        (shot is LaserBlueprint.LaserProjectile || shot is PowerSurgeLaserProjectile ||
                            shot is MissileBlueprint.MissileProjectile || shot is FlakBlueprint.FlakProjectile) &&
                        !shot.type.noSysDamage && !shot.type.noPersonnelDamage
                    is BombBlueprint.FiredBomb -> shot.owner in ships && shot.target.ship == space && shot.fuseRemaining != null &&
                        !shot.type.noSysDamage && !shot.type.noPersonnelDamage
                    else -> false
                }
            }.map { space to it }
        }
        val beams = VanillaBeams.active(ships)
        w.int(shots.size + beams.size)
        for ((index, shot) in shots.withIndex()) {
            val (space, projectile) = shot
            when (projectile) {
                is AsteroidProjectile -> VanillaHazards.write(w, ships, space, projectile, index + 100)
                is ASBProjectile -> VanillaHazards.write(w, ships, space, projectile, index + 100)
                is AbstractWeaponProjectile -> writeShot(w, ships, space, projectile, index + 100)
                is BombBlueprint.FiredBomb -> writeBomb(w, ships, projectile, index + 100)
            }
        }
        beams.forEachIndexed { index, beam -> VanillaBeams.write(w, ships, beam, shots.size + index + 100) }
    }

    fun writeShot(
        w: VanillaSaveByteWriter, ships: List<Ship>, space: Ship, shot: AbstractWeaponProjectile, id: Int,
    ) {
        val kind = if (shot is MissileBlueprint.MissileProjectile) MISSILE else LASER
        val flak = shot as? FlakBlueprint.FlakProjectile
        val decoy = flak?.isDecoy == true
        val target = shot.target.ship
        val destination = ships.indexOf(target)
        val owner = 1 - destination
        val current = ships.indexOf(space)
        val goal = shot.calculateTargetPosition()
        val pos = shot.position
        val damage = if (decoy) Damage() else shot.computeDamage()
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
        writeDamage(w, damage, if (decoy) 0 else shot.type.shieldPiercing, -1,
            if (kind == LASER && flak == null) id else -1)
        w.int(2000) // Lifetime in ticks.
        w.int(destination); w.int(current); w.int(destination)
        w.bool(false) // Dead.
        w.string(shot.type.explosion.orEmpty()); w.string(flak?.flightImage ?: shot.type.projectile.orEmpty())
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(if (decoy) 250 else 1000); w.int(0); w.int(0) // Impact animation.
        val animateFlight = kind == LASER && flak == null
        w.bool(animateFlight); w.bool(animateFlight)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Flight animation.
        w.int(0); w.int(0) // Previous frame's movement.
        w.bool(shot.isKnownMiss); w.bool(false)
        w.string(shot.type.hitShipSounds?.names?.firstOrNull().orEmpty())
        w.string(shot.type.hitShieldSounds?.names?.firstOrNull().orEmpty())
        w.string(shot.type.missSounds?.names?.firstOrNull() ?: "miss")
        w.int(Math.toDegrees(shot.entryAngle.toDouble()).roundToInt().mod(360))
        w.bool(false); w.bool(false) // Dying, passed target.
        w.int(if (flak != null) FLAK_COLLISION_TYPE else if (kind == LASER) 4 else 1)
        w.bool(flak != null && owner == 0 && !decoy) // Target indicator.
        if (kind == LASER) {
            w.int(0) // Spin angle.
            w.int(if (flak == null) 0 else 720000) // Spin speed.
        }
    }

    internal fun writeDamage(w: VanillaSaveByteWriter, damage: Damage, piercing: Int, owner: Int, id: Int) {
        w.int(damage.hullDamage); w.int(piercing)
        w.int(damage.fireChance / 10); w.int(damage.breachChance / 10)
        w.int(damage.ionDamage); w.int(damage.pureSysDamage); w.int(damage.pureCrewDamage / 15)
        w.bool(damage.emptyRoomBonus > 0)
        w.int(owner); w.int(id)
        w.bool(damage.lockdown); w.bool(false)
        w.int(damage.stunChance / 10); w.int(damage.stunDuration)
    }

    fun writeBomb(w: VanillaSaveByteWriter, ships: List<Ship>, bomb: BombBlueprint.FiredBomb, id: Int,
                  origin: ConstPoint? = null) {
        val owner = ships.indexOf(bomb.owner)
        val destination = ships.indexOf(bomb.target.ship)
        val goal = bomb.target.pixelCentre
        val space = if (origin != null) owner else destination
        w.int(BOMB)
        repeat(2) {
            w.int(origin?.x?.times(1000) ?: (bomb.position.xf * SCALE).roundToInt())
            w.int(origin?.y?.times(1000) ?: (bomb.position.yf * SCALE).roundToInt())
        }
        w.int(0) // Speed.
        w.int(goal.x * 1000); w.int(goal.y * 1000)
        w.int(0) // Heading.
        w.int(owner); w.int(id)
        writeDamage(w, Damage(bomb.type), bomb.type.shieldPiercing, owner, -1)
        w.int(2000) // Lifetime in ticks.
        w.int(destination); w.int(space); w.int(destination)
        w.bool(false) // Dead.
        w.string(bomb.type.explosion.orEmpty()); w.string(bomb.type.projectile.orEmpty())
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Impact animation.
        w.bool(true); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(0); w.int(0) // Casing, fully visible.
        w.int(0); w.int(0) // No movement.
        w.bool(false); w.bool(false) // The bomb's miss flag is stored below.
        w.string(bomb.type.hitShipSounds?.names?.firstOrNull().orEmpty())
        w.string(""); w.string("")
        w.int(-1); w.bool(false); w.bool(false)
        w.int(5); w.bool(false) // Collision type, target indicator.
        w.bool(bomb.missed)
        w.int(bomb.fuseRemaining?.let { (it * SCALE).roundToInt().coerceAtLeast(1) } ?: 400)
        w.bool(bomb.hitSuperShield)
        w.bool(origin != null && bomb.owner?.hasAugment(AugmentBlueprint.ZOLTAN_BYPASS) == true)
        w.bool(origin == null) // Arrived.
    }

    private fun angleUnits(radians: Float): Int = (Math.toDegrees(radians.toDouble()) * 1000).roundToInt()
}
