package xyz.znix.xftl.vanillasave

import xyz.znix.xftl.Animations
import xyz.znix.xftl.Ship
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.math.IPoint
import xyz.znix.xftl.weapons.AbstractProjectileWeaponInstance
import xyz.znix.xftl.weapons.AbstractWeaponInstance
import xyz.znix.xftl.weapons.BeamBlueprint
import xyz.znix.xftl.weapons.BombBlueprint
import xyz.znix.xftl.weapons.FlakBlueprint
import xyz.znix.xftl.weapons.LaserBlueprint
import xyz.znix.xftl.weapons.MissileBlueprint
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Projectiles that have been paid for and are still waiting in a weapon's firing animation. */
internal object VanillaWeaponQueues {
    data class Module(val ticks: Int, val goal: Int, val boost: Int, val charge: Int,
                      val frame: Int, val progress: Int, val firing: Boolean, val shots: List<VanillaProjectiles.Shot>)

    fun read(r: VanillaSaveReader): Module {
        VanillaSaveParser.trace?.invoke(r.pos, "weaponModule")
        val ticks = r.int()
        val goal = r.int()
        r.int(); r.int() // Subcooldown.
        val boost = r.int()
        val charge = r.int()
        repeat(2) {
            val count = r.int()
            require(count in 0..r.remaining / 8) { "Invalid weapon target count" }
            repeat(count * 2) { r.int() }
        }
        r.bool(); r.bool(); r.int() // Autofire, fire when ready, target ship.
        r.bool(); r.bool()
        val frame = r.int()
        val progress = r.int()
        repeat(3) { r.int() }
        r.int() // Protract progress.
        val firing = r.bool()
        r.bool() // Release trigger.
        r.int(); repeat(7) { r.int() } // Charge animation.
        r.int() // Last projectile id.
        return Module(ticks, goal, boost, charge, frame, progress, firing, VanillaProjectiles.read(r, queued = true))
    }

    @JvmStatic
    fun restore(data: VanillaSaveData, player: Ship, enemy: Ship?) {
        val ships = listOfNotNull(player, enemy)
        for ((index, ship) in ships.withIndex()) {
            val saved = (if (index == 0) data.ship else data.nearbyShip) ?: continue
            ship.hardpoints.mapNotNull { it.weapon }.zip(saved.weaponModules).forEach { (weapon, module) ->
                restoreWeapon(ships, index, weapon, module)
            }
            ship.artillery.zip(saved.artillery).forEach { (artillery, system) ->
                val module = system.artilleryModule ?: return@forEach
                if (artillery.powerSupplied > 0) {
                    artillery.transferWeapon.forceSetPowered(true)
                    restoreWeapon(ships, index, artillery.transferWeapon, module)
                }
            }
        }
    }

    private fun restoreWeapon(ships: List<Ship>, owner: Int, weapon: AbstractWeaponInstance, module: Module) {
        if (!weapon.isPowered) return
        weapon.chainCount = module.boost.coerceIn(0, weapon.type.boost?.maxCount ?: 0)
        weapon.extraCharges = module.charge.coerceIn(0, weapon.maxExtraCharges)
        if (module.shots.isEmpty()) return

        val phase = phase(weapon)
        val progress = (module.progress / 1000f).coerceIn(0f, 1f)
        // Vanilla plays one animation cycle per round. After its release frame,
        // the next round starts at the charged frame when that cycle ends.
        val untilRelease = when {
            !module.firing -> phase.trigger - phase.start
            module.frame < weapon.animation.fireFrame -> phase.trigger - progress
            else -> 1f - progress + phase.trigger - phase.start
        } * phase.duration
        val delay = untilRelease.coerceAtLeast(0.001f)
        val shots = module.shots.asReversed().filter { it.owner == owner && it.space == owner }
        when (weapon) {
            is BeamBlueprint.BeamInstance -> {
                val shot = shots.singleOrNull { it.beam != null } ?: return
                val target = ships.getOrNull(shot.destination) ?: return
                VanillaBeams.restore(shot, weapon.ship, target, null, weapon, delay)
            }
            is BombBlueprint.BombInstance -> {
                val shot = shots.singleOrNull { it.bomb?.arrived == false && it.damage.matches(weapon.type) } ?: return
                val target = ships.getOrNull(shot.destination) ?: return
                val room = target.rooms.firstOrNull { it.containsShipSpace(shot.goal) } ?: return
                weapon.resumeBomb(room, delay)
            }
            is AbstractProjectileWeaponInstance -> {
                val projectiles = shots.mapNotNull { shot ->
                    val target = ships.getOrNull(shot.destination)?.takeIf { it != weapon.ship } ?: return@mapNotNull null
                    val room = target.rooms.firstOrNull { it.containsShipSpace(shot.goal) }
                        ?: (if (shot.flak) target.rooms.minByOrNull { it.pixelCentre.distToSq(shot.goal) } else null)
                        ?: return@mapNotNull null
                    val type = weapon.type
                    if (!shot.damage.matches(type) && !(shot.flak && shot.damage.harmless)) return@mapNotNull null
                    val projectile = when (type) {
                        is LaserBlueprint -> type.takeIf { shot.kind == 1 }?.LaserProjectile(room)
                        is MissileBlueprint -> type.takeIf { shot.kind == 3 }?.MissileProjectile(room)
                        is FlakBlueprint -> type.takeIf { shot.flak }?.restoreShard(room, shot.image, shot.damage.harmless, shot.goal)
                        else -> null
                    } ?: return@mapNotNull null
                    projectile.chainDamage = shot.damage.ion - type.ionDamage
                    if (shot.entryAngle in 0..360) projectile.entryAngle = Math.toRadians(shot.entryAngle.toDouble()).toFloat()
                    if (shot.missed) projectile.restoreMiss()
                    val direction = weapon.ship.weaponFireDirection
                    val end = ConstPoint(shot.position.x + direction.x * 5000, shot.position.y + direction.y * 5000)
                    projectile.restoreInFlightPath(shot.position, end, weapon.ship)
                    projectile
                }
                weapon.resumeVolley(projectiles, delay)
            }
        }
    }

    private data class Phase(val start: Float, val trigger: Float, val duration: Float)

    private fun phase(weapon: AbstractWeaponInstance): Phase {
        val animation = weapon.animation
        val length = animation.length.coerceAtLeast(1)
        val duration = when (weapon) {
            is BeamBlueprint.BeamInstance -> 2f
            else -> {
                val time = if (weapon is BombBlueprint.BombInstance) Animations.BOMB_FIRE_TIME else
                    Animations.PROJECTILE_WEAPON_FIRE_TIME * weapon.maxTotalCharges
                time * length / (length - animation.chargedFrame).coerceAtLeast(1)
            }
        }
        return Phase(animation.chargedFrame.toFloat() / length, animation.fireFrame.toFloat() / length, duration)
    }

    fun write(w: VanillaSaveByteWriter, ships: List<Ship>, weapon: AbstractWeaponInstance,
              coolGoalMs: Int, coolMs: Int, firstId: Int, origin: ConstPoint? = null) {
        val volley = (weapon as? AbstractProjectileWeaponInstance)?.pendingVolley()?.takeIf {
            it.first.all { shot -> shot.target.ship in ships }
        }
        val bomb = (weapon as? BombBlueprint.BombInstance)?.pendingBomb()?.takeIf { it.first.ship in ships }
        val beam = (weapon as? BeamBlueprint.BeamInstance)?.pendingSwipe()?.let { (swipe, seconds) ->
            val muzzle = origin ?: weapon.ship.hardpoints.firstOrNull { it.weapon == weapon }?.spec?.position
            if (muzzle == null || swipe.aim.targetShip !in ships) null else VanillaBeams.Export(swipe, muzzle, false) to seconds
        }
        val delay = volley?.second ?: bomb?.second ?: beam?.second
        val roundSize = (weapon.type as? FlakBlueprint)?.roundSize?.coerceAtLeast(1) ?: 1
        val targets = volley?.first?.chunked(roundSize)?.map { it.first().target } ?: listOfNotNull(bomb?.first)
        val beamAim = beam?.first?.swipe?.aim
        val aims: List<IPoint> = if (beamAim == null) targets.map { it.pixelCentre } else {
            val start = beamAim.startShipPoint
            val end = ConstPoint(start.x + (beamAim.length * cos(beamAim.angle)).roundToInt(),
                start.y + (beamAim.length * sin(beamAim.angle)).roundToInt())
            listOf(end, start)
        }
        val dest = ships.indexOf(targets.firstOrNull()?.ship ?: beamAim?.targetShip)
        val phase = phase(weapon)
        val progress = if (delay == null) 0f else {
            val straight = phase.trigger - delay / phase.duration
            if (straight >= phase.start - 0.0005f) straight.coerceAtLeast(phase.start).coerceAtMost(phase.trigger - 0.002f)
            else (1f + straight - phase.start).coerceIn(phase.trigger, 0.999f)
        }.coerceAtLeast(0f)

        w.int(coolMs); w.int(coolGoalMs)
        w.int(0); w.int(0) // Subcooldown.
        w.int(weapon.chainCount); w.int(weapon.totalReadyCharges.takeIf { weapon.maxExtraCharges > 0 } ?: 0)
        w.int(0) // Current targets.
        w.int(aims.size)
        for (point in aims) {
            w.int(point.x); w.int(point.y)
        }
        w.bool(false); w.bool(false); w.int(dest)
        w.bool(true); w.bool(false)
        w.int((progress * weapon.animation.length).toInt())
        w.int((progress * 1000).roundToInt()); w.int(1000); w.int(0); w.int(0)
        w.int(if (delay != null) 1000 else 0) // Protract.
        w.bool(delay != null); w.bool(false)
        w.int(-1) // Charge firing animation index.
        w.bool(false); w.bool(false)
        w.int(0); w.int(0); w.int(1000); w.int(-1000); w.int(-1000)
        w.int(if (beam == null) -1 else firstId) // Last beam emitted by this launcher.

        w.int(volley?.first?.size ?: if (bomb != null || beam != null) 1 else 0)
        volley?.first?.asReversed()?.forEachIndexed { index, shot ->
            VanillaProjectiles.writeShot(w, ships, weapon.ship, shot, firstId + index)
        }
        if (bomb != null) {
            val type = weapon.type as BombBlueprint
            val shot = type.makeBomb(bomb.first, false, false, weapon.ship)
            val muzzle = origin ?: weapon.ship.weapons?.getProjectileSpawnPos(weapon, weapon.animation.firePoint)
                ?.let { ConstPoint(it.x, it.y) } ?: ConstPoint.ZERO
            VanillaProjectiles.writeBomb(w, ships, shot, firstId, muzzle)
        }
        if (beam != null) {
            VanillaBeams.write(w, ships, beam.first, firstId)
        }
    }
}
