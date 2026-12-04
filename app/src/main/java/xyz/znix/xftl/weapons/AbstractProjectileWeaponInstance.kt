package xyz.znix.xftl.weapons

import org.jdom2.Element
import xyz.znix.xftl.Animations
import xyz.znix.xftl.Ship
import xyz.znix.xftl.drones.CombatDrone
import xyz.znix.xftl.layout.Room
import xyz.znix.xftl.math.ConstPoint
import xyz.znix.xftl.math.IPoint
import xyz.znix.xftl.rendering.Graphics
import xyz.znix.xftl.savegame.ObjectRefs
import xyz.znix.xftl.savegame.RefLoader
import xyz.znix.xftl.savegame.SaveUtil
import xyz.znix.xftl.systems.Weapons

abstract class AbstractProjectileWeaponInstance(type: AbstractWeaponBlueprint, ship: Ship) :
    AbstractWeaponInstance(type, ship), IRoomTargetingWeapon {

    // The list of all the rooms to fire at. This is required since artillery
    // weapons and all enemy-fired weapons aim at different rooms for each shot.
    protected val targets = ArrayList<Room>()

    // This isn't derived from the targets list, since after we fire our last
    // shot we have to keep running the firing animation until that ends.
    override var isFiring: Boolean = false

    // The number of shots we've fired on this firing cycle (from when the
    // user or AI selected the weapon to be fired until it stops shooting).
    // This is for charge weapon animations, NOT for chain weapons.
    private var shotsFired: Int = 0

    // This is the value of chainCount before it was incremented as
    // weapon started firing.
    private var firingChainCount: Int = 0

    private var firingAnimationTimer: Float = 0f
    private var waitingToFireAt: Room? = null
    private val resumedShots = ArrayDeque<AbstractWeaponProjectile>()
    private var nextLaunch = 0f

    internal fun resumeVolley(shots: List<AbstractWeaponProjectile>, seconds: Float) {
        if (shots.isEmpty()) return
        resumedShots.addAll(shots)
        nextLaunch = seconds
        isFiring = true
    }

    /** Remaining rounds in launch order, with time to the next release. */
    internal fun pendingVolley(): Pair<List<AbstractWeaponProjectile>, Float>? {
        if (resumedShots.isNotEmpty()) return resumedShots.toList() to nextLaunch
        val remaining = listOfNotNull(waitingToFireAt) + targets.asReversed()
        if (!isFiring || remaining.isEmpty()) return null
        val shots = remaining.flatMapIndexed { index, room ->
            val shotIndex = shotsFired + index + if (waitingToFireAt == null) 1 else 0
            makeProjectiles(room).onEach { preparePath(it, shotIndex / type.shots) }
        }
        val next = if (waitingToFireAt == null) Animations.PROJECTILE_WEAPON_FIRE_TIME else 0f
        return shots to (next + releaseTime() - firingAnimationTimer).coerceAtLeast(0f)
    }

    private fun releaseTime(): Float = totalAnimationTime *
        (animation.fireFrame - animation.chargedFrame).coerceAtLeast(0) /
        (animation.length - animation.chargedFrame).coerceAtLeast(1)

    // To support weapons that fire multiple shots per charge (assuming
    // a mod adds one), we have to divide out the number of shots to get
    // the index of the charge we're currently on.
    private val chargeIndex: Int get() = shotsFired / type.shots

    private val fireAnimationFrame: Int
        get() {
            require(isFiring)

            // firingAnimationTimer resets for each shot, so we have to add
            // an extra offset to get the time in the sequence for charger weapons.
            val time = firingAnimationTimer + chargeIndex * Animations.PROJECTILE_WEAPON_FIRE_TIME

            return animation.fireIndex(time, totalAnimationTime)
        }

    private val totalAnimationTime: Float get() = Animations.PROJECTILE_WEAPON_FIRE_TIME * maxTotalCharges

    protected var entryAngle: Float = 0f

    // Doesn't need to be serialised, as it's set by the weapons or artillery system.
    protected lateinit var projectileSpawnPos: IPoint
    protected lateinit var projectileSpawnChargeOffset: IPoint

    override fun update(dt: Float, chargeTime: Float, canCharge: Boolean) {
        super.update(dt, chargeTime, canCharge)

        // We shouldn't need to check targets.isEmpty here, but do
        // so anyway just in case to avoid getting in a situation where
        // we haven't fired all of our shots.
        if (!isFiring && targets.isEmpty()) {
            return
        }

        // If we're powered off, instantly stop firing.
        if (!isPowered) {
            stopFiring()
            return
        }

        if (resumedShots.isNotEmpty()) {
            if (dt == 0f) return
            nextLaunch -= dt
            val roundSize = (type as? FlakBlueprint)?.roundSize?.coerceAtLeast(1) ?: 1
            while (nextLaunch <= 0f && resumedShots.isNotEmpty()) {
                repeat(minOf(roundSize, resumedShots.size)) {
                    ship.projectiles += resumedShots.removeFirst()
                }
                type.launchSounds?.get()?.play()
                nextLaunch += Animations.PROJECTILE_WEAPON_FIRE_TIME
            }
            if (resumedShots.isEmpty()) stopFiring()
            return
        }

        firingAnimationTimer += dt

        // Surprisingly, weapons charge while firing.

        // Calculate the current frame, without taking into account multiple charges.
        // Otherwise all but the first shot would fire instantly.
        val singleChargeFrame = animation.fireIndex(firingAnimationTimer, totalAnimationTime)

        if (waitingToFireAt != null && singleChargeFrame >= animation.fireFrame) {
            fireFrameHit()
            waitingToFireAt = null
        }

        if (firingAnimationTimer >= Animations.PROJECTILE_WEAPON_FIRE_TIME) {
            if (targets.isEmpty()) {
                stopFiring()
            } else {
                shotsFired++
                primeShot()
            }
        }
    }

    override fun render(g: Graphics) {
        if (isFiring) {
            val frame = animation.spriteAt(ship.sys, fireAnimationFrame)
            frame.draw(0f, 0f)

            // Keep rendering the chain lights even when firing
            renderChainChargeLights()
        } else {
            super.render(g)
        }
    }

    override fun bindToWeaponsSystem(weapons: Weapons) {
        super.bindToWeaponsSystem(weapons)

        if (!this::projectileSpawnPos.isInitialized) {
            val firePos = animation.firePoint
            projectileSpawnPos = weapons.getProjectileSpawnPos(this, firePos)

            // Find the change in position for each subsequent shot in a charge weapon.
            val offsetFirePos = firePos + ConstPoint(-animation.chargeOffset, 0)
            val offsetSpawn = weapons.getProjectileSpawnPos(this, offsetFirePos)
            projectileSpawnChargeOffset = offsetSpawn - projectileSpawnPos
        }
    }

    private fun fireFrameHit() {
        for (projectile in makeProjectiles(waitingToFireAt!!)) launchProjectile(projectile)
        type.launchSounds?.get()?.play()
    }

    protected open fun makeProjectiles(target: Room): List<AbstractWeaponProjectile> {
        val projectile = buildProjectile(target)
        projectile.entryAngle = entryAngle

        // For the chain ion, mark the projectile as doing more damage
        if (type.boost?.type == AbstractWeaponBlueprint.BoostType.DAMAGE) {
            projectile.chainDamage = (type.boost.perShot * firingChainCount).toInt()
        }

        return listOf(projectile)
    }

    private fun launchProjectile(projectile: AbstractProjectile) {
        preparePath(projectile, chargeIndex)
        ship.projectiles += projectile
    }

    private fun preparePath(projectile: AbstractProjectile, charge: Int) {
        // Charge weapons shift a bit on each launch.
        val spawnPos = projectileSpawnPos + projectileSpawnChargeOffset * charge

        // Depending on whether we're the player or enemy ship, we need
        // to fly in different directions as they're angled differently.
        val endPos = spawnPos + ship.weaponFireDirection * 5000

        projectile.setInitialPath(spawnPos, endPos)
    }

    override fun fire(targetSource: () -> Room) {
        check(!isFiring) { "Cannot file while already firing!" }

        for (i in 0 until totalReadyCharges * type.shots) {
            targets.add(targetSource())
        }

        // Store the current chain count, in case we need it for the ion charger.
        // (we need the pre-firing value, as it determines the projectile damage)
        firingChainCount = chainCount

        entryAngle = (Math.random() * Math.PI * 2).toFloat()
        fire()
        primeShot()
    }

    override fun fireFromDrone(drone: CombatDrone, target: Room) {
        // If this is a multi-shot weapon, only fire a single shot.
        // We don't have any way of doing more than that.

        val projectile = buildProjectile(target)
        target.ship.projectiles += projectile

        // Draw the projectile on top of the ship. By default it's
        // set to draw under the ship, as it expects to be launched
        // from one ship area to another, at which point it switches this.
        projectile.drawUnderShip = false

        // Prevent defence drones from firing on this shot.
        projectile.firedByDrone = true

        projectile.setInitialPath(drone.flightController.position, projectile.calculateTargetPosition())

        type.launchSounds?.get()?.play()
    }

    open fun fireFromArtillery(possibleTargets: List<Room>, origin: IPoint) {
        projectileSpawnPos = origin
        projectileSpawnChargeOffset = ConstPoint.ZERO

        val remaining = ArrayList(possibleTargets)

        // Pick as many shots as required, while avoiding targeting the
        // same room with more than one projectile.
        // (Note that flak overrides this function since it doesn't
        //  have this requirement)
        for (i in 0 until type.shots) {
            val target = remaining.random()
            remaining.remove(target)
            targets += target
        }

        entryAngle = (Math.random() * Math.PI * 2).toFloat()

        // This applies boost for artillery weapons
        // Eg multiverse's playable flagship.
        fire()

        primeShot()
    }

    override fun onJump() {
        super.onJump()

        // Whatever we were firing at was left behind at the previous beacon
        // (GitHub issue #55).
        stopFiring()
    }

    private fun stopFiring() {
        isFiring = false
        targets.clear()
        waitingToFireAt = null
        resumedShots.clear()
        nextLaunch = 0f

        // Save space in the savefile, as these aren't written if they're zero.
        entryAngle = 0f
        firingAnimationTimer = 0f
        shotsFired = 0
        firingChainCount = 0
    }

    override fun saveToXML(elem: Element, refs: ObjectRefs) {
        super.saveToXML(elem, refs)

        if (waitingToFireAt != null && refs.contains(waitingToFireAt!!.ship)) {
            val fireAtElem = Element("waitingToFireAt")
            SaveUtil.addAttr(fireAtElem, "ship", refs[waitingToFireAt!!.ship])
            SaveUtil.addAttrInt(fireAtElem, "roomId", waitingToFireAt!!.id)
            elem.addContent(fireAtElem)
        }

        SaveUtil.addTagFloat(elem, "entryAngle", entryAngle, 0f)
        SaveUtil.addTagBoolIfTrue(elem, "isFiring", isFiring)
        SaveUtil.addTagFloat(elem, "fireAnimationTimer", firingAnimationTimer, 0f)
        SaveUtil.addTagInt(elem, "shotsFired", shotsFired, 0)
        SaveUtil.addTagInt(elem, "firingChainCount", firingChainCount, 0)
        SaveUtil.addTagFloat(elem, "nextLaunch", nextLaunch, 0f)
        for (shot in resumedShots) {
            if (!refs.contains(shot.target.ship)) continue
            val shotElem = Element("resumedShot")
            shot.saveToXML(shotElem, refs)
            elem.addContent(shotElem)
        }

        for (target in targets) {
            // Drop aims at ships that are no longer part of the save.
            if (!refs.contains(target.ship))
                continue

            val targetElem = Element("target")
            SaveUtil.addAttr(targetElem, "ship", refs[target.ship])
            SaveUtil.addAttrInt(targetElem, "roomId", target.id)
            elem.addContent(targetElem)
        }
    }

    override fun loadFromXML(elem: Element, refs: RefLoader) {
        super.loadFromXML(elem, refs)

        entryAngle = SaveUtil.getOptionalTagFloat(elem, "entryAngle") ?: 0f
        firingAnimationTimer = SaveUtil.getOptionalTagFloat(elem, "fireAnimationTimer") ?: 0f
        isFiring = SaveUtil.getOptionalTagBool(elem, "isFiring") ?: false
        shotsFired = SaveUtil.getOptionalTagInt(elem, "shotsFired") ?: 0
        firingChainCount = SaveUtil.getOptionalTagInt(elem, "firingChainCount") ?: 0
        nextLaunch = SaveUtil.getOptionalTagFloat(elem, "nextLaunch") ?: 0f
        for (shotElem in elem.getChildren("resumedShot")) {
            type.loadProjectileFromXML(ship.sys, shotElem, refs) { resumedShots += it as AbstractWeaponProjectile }
        }

        val waitingToFireAtElem = elem.getChild("waitingToFireAt")
        if (waitingToFireAtElem != null) {
            val roomId = SaveUtil.getAttrInt(waitingToFireAtElem, "roomId")
            val shipRef = SaveUtil.getAttr(waitingToFireAtElem, "ship")
            refs.asyncResolve(Ship::class.java, shipRef) { waitingToFireAt = it!!.rooms[roomId] }
        }

        for (targetElem in elem.getChildren("target")) {
            val roomId = SaveUtil.getAttrInt(targetElem, "roomId")
            val shipRef = SaveUtil.getAttr(targetElem, "ship")
            refs.asyncResolve(Ship::class.java, shipRef) { targets += it!!.rooms[roomId] }
        }
    }

    private fun primeShot() {
        isFiring = true
        waitingToFireAt = targets.removeAt(targets.lastIndex)
        firingAnimationTimer = 0f

        // Damage the cloak when the last shot is fired
        if (targets.isEmpty()) {
            damageCloak()
        }
    }

    protected abstract fun buildProjectile(target: Room): AbstractWeaponProjectile
}
