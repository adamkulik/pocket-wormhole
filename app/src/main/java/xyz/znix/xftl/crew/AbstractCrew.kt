package xyz.znix.xftl.crew

import org.jdom2.Element
import xyz.znix.xftl.*
import xyz.znix.xftl.Constants.*
import xyz.znix.xftl.game.InGameState
import xyz.znix.xftl.game.LoopHandle
import xyz.znix.xftl.layout.BreachInstance
import xyz.znix.xftl.layout.Door
import xyz.znix.xftl.layout.Room
import xyz.znix.xftl.math.*
import xyz.znix.xftl.rendering.Colour
import xyz.znix.xftl.rendering.Graphics
import xyz.znix.xftl.rendering.Image
import xyz.znix.xftl.savegame.ISerialReferencable
import xyz.znix.xftl.savegame.ObjectRefs
import xyz.znix.xftl.savegame.RefLoader
import xyz.znix.xftl.savegame.SaveUtil
import xyz.znix.xftl.systems.Oxygen
import kotlin.math.*
import kotlin.random.Random

abstract class AbstractCrew(
    val blueprint: CrewBlueprint,
    private val anims: Animations,
    initialRoom: Room
) : ISerialReferencable {

    protected val game: InGameState get() = room.ship.sys

    /**
     * True while the ship this crewmember is standing on is hostile to
     * them, and hence one they may sabotage. Once a fight ends while both
     * ships are still present - in practice, when the enemy's crew has
     * been killed and the ship turns into a derelict - boarders must stop
     * breaking it: continuing is pointless, and wrecking the O2 system can
     * suffocate the boarding party long after the combat is over (GitHub
     * issue #50).
     */
    open val standingShipHostile: Boolean get() = true

    // Crew stun (Heavy Lasers and crystal weapons roll stunChance; the AE
    // stun bombs/ion stun apply an explicit duration; the Vengeance shard
    // rolls 20%): while the timer is above zero the crewmember is fully
    // disabled - no walking, fighting, repairing, firefighting, sabotaging,
    // door-punching or manning. Damage still applies normally.
    var stunTimer: Float = 0f
        private set

    val isStunned: Boolean
        get() = stunTimer > 0f

    fun stun(duration: Float) {
        stunTimer = max(stunTimer, duration)
    }

    // Crystal Lockdown: the per-crew recharge (50s, wiki). Transient - not
    // serialised; a jump recharge resets it (see Ship.resetAfterJump).
    var lockdownCooldown: Float = 0f
        internal set

    /** Whether this crewmember has the Lockdown ability at all. */
    open val lockdownCapable: Boolean get() = false

    val lockdownReady: Boolean
        get() = lockdownCapable && lockdownCooldown <= 0f && !isStunned &&
                currentAction != Action.DYING

    /**
     * Seal the room this crewmember is standing in with a crystal coating
     * (12 seconds, 50 second recharge). Returns false if not ready.
     */
    fun activateLockdown(): Boolean {
        if (!lockdownReady)
            return false

        room.lockdown(LOCKDOWN_DURATION)
        lockdownCooldown = LOCKDOWN_RECHARGE

        game.sounds.getSampleOrWarn(if (Random.nextBoolean()) "lockdown1" else "lockdown2")?.play()
        return true
    }

    val codename: String get() = blueprint.name

    var icon: FTLAnimation
    open val backImg: Image? = initialRoom.ship.sys.getImgIfExists("img/people/${codename}_color.png")
    val portraitAnim: AnimationSpec
    val portraitImage: Image

    // This is used to avoid restarting the walking animation unless necessary.
    private var walkDirection: Direction? = null

    // When you set the room, be sure to call positionChanged!
    var room: Room = initialRoom
        private set

    // The position of the top-left corner of the 35x35 sprite relative
    // to the ship's 0,0 screen position (NOT relative to the room).
    // These are measured in pixels, NOT in units of 35x35 cells.
    private var pixelSpaceX: Float = room.offsetX.f
        set(value) {
            field = value
            positionChanged()
        }
    private var pixelSpaceY: Float = room.offsetY.f
        set(value) {
            field = value
            positionChanged()
        }
    private val pixelPosition = Point(0, 0)
    private val pixelPositionCentre = Point(0, 0)

    fun getPixelPositionCentre(): IPoint = pixelPositionCentre

    /**
     * If this crewmember is exactly aligned with a cell, this is non-null.
     *
     * Note that this being null does NOT mean the unit is not moving! It's
     * very unlikely - the position would have to be an exact int value - but
     * it's not impossible.
     *
     * You should usually use [standingPosition] instead, unless you have
     * a good reason. This is because this might be non-null when we are
     * attacking doors (or some future movement-like action), which this
     * won't account for.
     */
    private var roomPosition: RoomPoint? = null

    /**
     * Get [roomPosition], but null if this unit is moving (when doors
     * are implemented properly, this will also be null if the crewmember
     * is attacking a door).
     *
     * This is also null if we've been set to move, but haven't since updated.
     */
    val standingPosition: RoomPoint?
        get() {
            // Note that we have to check if nextTargetPos is non-null rather than
            // if currentAction is MOVING. This is because when we come to a stop,
            // currentAction isn't instantly changed - on the last update where we're
            // still set to moving, we'll end the update having completed our movement.
            // This would break the updateCrewReservedSlots system, since we'd
            // still count as moving and thus not occupy a slot.
            if (nextTargetPos != null || pathingTarget != null) {
                return null
            }
            return roomPosition
        }

    open val showHealthBar: Boolean
        get() = health < maxHealth || game.shipUI.isCrewHighlighted(this)

    // Used for drawing the coloured outline around the crew.
    // Intruders on the player ship and crew on the enemy ship are hostile.
    // This isn't very nice to read, but it gets the job done.
    open val showRedOutline: Boolean
        get() = (mode == SlotType.INTRUDER) == (room.ship == game.player)

    /**
     * True if the player can see inside the crewmember's room.
     */
    open val providesPlayerVision: Boolean
        get() = false

    init {
        // Initialise pixelPosition, pixelPositionCentre, and roomPosition
        positionChanged()
    }

    @Suppress("LeakingThis")
    var health: Float = maxHealth
    open val maxHealth: Float get() = 100f

    open val canManSystem: Boolean get() = true
    open val repairSpeed: Float get() = 1f
    open val fireFightingSpeed: Float get() = 1f
    open val canPunch: Boolean get() = true
    open val canFight: Boolean get() = true
    open val canRepair: Boolean get() = true
    open val attackDamageMult: Float get() = 1f

    /**
     * The sound played (with a 1-3 suffix) each time this crewmember fires
     * while fighting or sabotaging: vanilla's CrewAnimation picks it by race.
     */
    open val shotSound: String get() = "crewLaser"
    open val hasDyingAnimation: Boolean get() = true
    open val suffocationMultiplier: Float get() = 1f
    open val fireDamageMult: Float get() = 1f
    open val playerControllable: Boolean get() = false
    open val movementSpeed: Float get() = BASE_MOVEMENT_SPEED

    /**
     * Movement speed multiplier from ship augments (Mantis Pheromones,
     * CREW_STIMS). Living crew get it from their home ship, so the buff
     * follows them when boarding; boarding drones don't benefit.
     */
    open val augmentSpeedMult: Float get() = 1f

    /**
     * The amount of oxygen to drain per second from this crew's room, and
     * all surrounding rooms with open doors, via the hull breach oxygen
     * draining logic.
     *
     * This should NOT be used for crew that refill oxygen in the current
     * room, unless you want them to also refill connected rooms.
     */
    open val anaerobicOxygenDrainRate: Float get() = 0f

    var pathingTarget: RoomPoint? = null
        private set(value) {
            field = value

            updateMovement()

            // If we're leaving a room, reset it's reserved slots so we don't keep taking up space there
            // The way it works in FTL (and should here) is that as soon as a crewmember starts walking, their
            // space is free and another crewmember can start pathing there.
            //
            // Likewise, if we start pathing to a room, mark that slot as taken.
            //
            // This is done by recalculating all the reserved slots on the ship. Previously
            // we kept a manually-updated list, but when we were adding and removing
            // crew it was very easy for it to fall out-of-sync with reality.
            room.ship.updateCrewReservedSlots()
        }

    var nextTargetPos: IPoint? = null
        set(value) {
            field = value

            // The direction may have changed. Only update the animation if
            // we're actually moving though, to avoid resetting other animations.
            if (currentAction == Action.MOVING) {
                updateAnimation()
            }
        }

    private var lastMode: SlotType = SlotType.CREW
    abstract val mode: SlotType

    // If we're currently attacking someone, the time until our next
    // punch or shot is fired.
    private var attackTimer: Float? = null
    private var attackDuration: Float = 1f
    private var damageTime: Float = 0f // Damage is applied half-way through the attack animation
    // Internal (not private) so the test kit can drive the targeting
    // seam directly.
    internal var enemyToAttack: AbstractCrew? = null
    private var isPunching: Boolean = false
    private var sharesHostileCell: Boolean = false

    private var doorAttackPos: IPoint? = null // Where to stand when attacking the door
    private var doorToAttack: Door? = null

    private var teleportingTo: Room? = null
    private var teleportTimer: Float = 0f

    private var cloneAnimationTimer: Float = 0f

    // The room slot of the fire we're currently putting out, or -1.
    private var currentFireSlot: Int = -1
    private var currentBreachSlot: Int = -1

    /**
     * True while something (normally a medbay) is actively healing this
     * crewmember.
     *
     * The healing system calls [markBeingHealed] every update in which it's
     * healing us. While the flag is set the green healing sparkles are drawn
     * above the crewmember.
     *
     * This isn't saved, as it's recomputed every update.
     */
    var isBeingHealed: Boolean = false
        private set

    /** The healing sparkles animation, created on first use. */
    private var healingAnimation: FTLAnimation? = null

    // Looping stun-stars animation, started on demand while stunned.
    private var stunAnimation: FTLAnimation? = null

    /**
     * Set by [markBeingHealed] this frame, and adopted into
     * [isBeingHealed] at the start of our update.
     *
     * This two-stage dance is needed because systems update before crewmembers
     * (see [xyz.znix.xftl.Ship.update], which updates rooms then crew) - the
     * medbay sets the flag, then a few lines later our update runs. Adopting
     * the flag there (instead of clearing it) keeps it visible for this
     * frame's render, and it's dropped on the next update if nobody re-marks
     * us.
     */
    private var healingRequestedThisFrame: Boolean = false

    /**
     * Called by whatever is healing this crewmember (normally the medbay)
     * every update in which the healing is actually happening.
     */
    fun markBeingHealed() {
        healingRequestedThisFrame = true
    }

    // Vanilla plays soft loops while crew work or fight. Like fire, their
    // volume scales with the number of crew contributing to the same loop.
    private val repairLoop by lazy { game.sounds.getLoop("repair") }
    private val extinguishLoop by lazy { game.sounds.getLoop("extinguish") }
    private val brawlingLoop by lazy { game.sounds.getLoop("brawling") }

    // Rock crew don't use the generic repair loop: vanilla plays their
    // 'thud' sounds instead (user-pinned by ear against vanilla 1.6.14,
    // GitHub issue #90 - no sounds.xml entry or ogg names it, this is a
    // runtime-composed race sound like the death sounds). A random thud
    // every REPAIR_THUD_CADENCE seconds reads as a continuous loop: all
    // three vanilla thud samples are exactly 2s long.
    private val rockRepairThuds by lazy {
        listOf("rockThud1", "rockThud2", "rockThud3").mapNotNull { game.sounds.getSampleOrWarn(it) }
    }
    private var repairThudTimer = 0f

    /**
     * Keep the repair sound going this frame. Most races use the generic
     * repair loop; Rocks play a random thud (see [rockRepairThuds]). Like
     * [LoopHandle.continueLoopPlayerOnly], thuds are only audible on the
     * player's own ship.
     */
    private fun continueRepairSound(dt: Float) {
        if (this is CrewRock) {
            if (rockRepairThuds.isEmpty())
                return
            if (!room.ship.isPlayerShip)
                return

            repairThudTimer -= dt
            if (repairThudTimer <= 0f) {
                rockRepairThuds.random().play()
                repairThudTimer += REPAIR_THUD_CADENCE
            }
        } else {
            repairLoop.continueLoopPlayerOnly(room.ship)
        }
    }

    val screenX: Int get() = pixelPosition.x
    val screenY: Int
        get() {
            val base = pixelPosition.y

            if (!sharesHostileCell)
                return base + 3

            // When we're fighting in the same cell as an enemy, displace both parties so
            // they don't fully overlap. Instead of 3 down, use 10 down or 4 up depending
            // on whether we're at the top or bottom.
            return when (mode) {
                SlotType.CREW -> base - 4
                SlotType.INTRUDER -> base + 10
            }
        }

    /**
     * The action this crewmember is currently performing.
     */
    var currentAction: Action = Action.IDLE
        private set(value) {
            val changed = field != value
            field = value

            if (!changed)
                return

            updateAnimation()

            // Reset stuff when we change to a different action.
            if (value != Action.FIRE_FIGHTING) {
                currentFireSlot = -1
            }
            if (value != Action.REPAIRING_BREACH) {
                currentBreachSlot = -1
            }
        }

    init {
        // Since the portrait doesn't have a background colour frame, use the top-left frame.
        // Drones need to use the correct image, though!
        val portrait = anims["${codename}_portrait"]
        portraitAnim = if (backImg == null) {
            portrait
        } else {
            val name = "$codename synthetic portrait animation"
            AnimationSpec(portrait.sheet, name, 0, 0, 1, 1f)
        }

        icon = portraitAnim.startLooping(game)
        portraitImage = portraitAnim.spriteAt(game, 0)

        @Suppress("LeakingThis")
        updateAnimation()
    }

    open fun update(dt: Float) {
        icon.update(dt)

        lockdownCooldown = (lockdownCooldown - dt).coerceAtLeast(0f)

        // Adopt whatever the medbay (or another healer) requested earlier
        // this frame - systems update before crew. Also keep the healing
        // animation running (if we have one) so it doesn't visibly jump when
        // healing resumes.
        isBeingHealed = healingRequestedThisFrame
        healingRequestedThisFrame = false
        healingAnimation?.update(dt)
        if (isStunned)
            stunAnimation?.update(dt)

        // If we're moving we shouldn't be vertically offset to match
        // the enemy, if not this will be updated later on.
        sharesHostileCell = false

        // If we switched between being a crewmember and an intruder, update
        // the room slot reservation stuff, to make sure we're still valid
        // to stand in this cell.
        if (lastMode != mode) {
            lastMode = mode
            room.ship.updateCrewReservedSlots()
        }

        if (room.oxygen < Oxygen.OXYGEN_CRITICAL_LEVEL) {
            dealDamage(SuffocationDamage(6.4f * dt * suffocationMultiplier))
        }

        val fires = room.fires.count { it != null }
        dealDamage(FireDamage(fires * 2.128f * dt * fireDamageMult))

        if (health == 0f) {
            // Zoltan crew deal damage when their animation starts, so
            // we need to call out when that happens.
            if (currentAction != Action.DYING) {
                onStartedDying()
            }

            if (!hasDyingAnimation) {
                onFinishedDying()
                return
            }

            // For crew with dying animations, play that before removing them.
            currentAction = Action.DYING

            if (icon.isStopped)
                onFinishedDying()

            return
        }

        // Playing the clone animation after being revived?
        if (cloneAnimationTimer > 0f) {
            cloneAnimationTimer = max(0f, cloneAnimationTimer - dt)
            currentAction = Action.CLONING
            return
        }

        if (teleportingTo != null) {
            currentAction = Action.TELEPORTING
            teleportTimer += dt

            // Run a timer matching the duration of the teleport animation, then:
            // 1. When the animation has fully played, move
            //    to the enemy ship and play it backwards.
            // 2. When that's done, the teleporting is finished.
            if (teleportTimer < TELEPORT_ANIMATION_TIME)
                return
            teleportTimer = 0f

            val destination = teleportingTo!!
            if (destination.ship != room.ship) {
                // Step 1

                // Before we swap modes, we have to remove ourselves
                // from the current ship - otherwise when we swap modes, we may
                // conflict with the other crew (both standing on the same cell)
                // and thus force someone to move.
                removeFromShip()

                // Clear out any movement, as the pathfinding system
                // is understandably unhappy about walking between ships.
                // This must come after removeFromShip: setting pathingTarget
                // recalculates the old ship's reserved slots, and if we were
                // still in its crew list a slot conflict would path us to a
                // room on the ship we're leaving. That target (and the
                // nextTargetPos derived from it) then came along to the new
                // ship, walking us off the edge of its rooms.
                nextTargetPos = null
                pathingTarget = null

                // Move to the other ship
                destination.ship.crew.add(this)

                // Set the current room to *somewhere* on the enemy ship, so
                // the mode is then correct.
                room = destination

                // Change the room over, preserving our current position if possible.

                val roomPosition = standingPosition
                if (roomPosition != null && destination.containsRelative(roomPosition)
                    && destination.isSlotFree(roomPosition, mode)
                ) {
                    // The corresponding position in this new room is free
                    val newPosition = RoomPoint(destination, roomPosition)
                    pixelSpaceX = newPosition.offsetX.f
                    pixelSpaceY = newPosition.offsetY.f
                    room = destination
                } else {
                    // If our preferred location is unavailable, pick another
                    // spot (potentially in a different room, if required).
                    val free = destination.ship.findSpaceForCrew(destination, mode)
                    pixelSpaceX = free.offsetX.f
                    pixelSpaceY = free.offsetY.f
                    room = free.room
                }

                // Update our position to account for the room change
                positionChanged()

                // Mark this slot as now in use
                room.ship.updateCrewReservedSlots()

                updateAnimation()

                onMidTeleport()

                // Fix the UI, since we removed ourselves from the player list while teleporting
                room.ship.sys.updatePlayerCrew()
            } else {
                // Step 2 - we're done
                teleportingTo = null
            }

            // When the teleportation finishes, immediately continue with
            // our regular stuff. This avoids the player animation breaking
            // from still having the teleport action set, but not being able
            // to check whether they're on the source or destination ship.
            if (teleportingTo != null)
                return
        }

        // A stunned crewmember does nothing at all: no walking, fighting,
        // repairing, firefighting, sabotaging, door-punching or manning
        // (manning is action-based, so dropping to IDLE un-mans the
        // station). The damage checks above already ran, so being stunned
        // doesn't protect against fires or suffocation.
        if (stunTimer > 0f) {
            stunTimer = (stunTimer - dt).coerceAtLeast(0f)
            currentAction = Action.IDLE
            isPunching = false
            attackTimer = null
            enemyToAttack = null
            updateAnimation()
            return
        }

        // Bash at the door until it's opened. We still have our target set
        // while this is happening, so this must be done before the moving check.
        if (doorAttackPos == pixelPosition && doorToAttack!!.isLockedFor(this)) {

            // Just in case this didn't get reset, we don't want to punch the door.
            isPunching = false

            updateAttack(Action.ATTACKING_DOOR, dt, {
                doorToAttack!!.attackDoor()
            }, {
                // Animation start, do nothing.
            })

            return
        }

        val nextTargetPos = this.nextTargetPos // Avoid mutability errors
        if (nextTargetPos != null) {
            currentAction = Action.MOVING

            val deltaX = nextTargetPos.x - pixelSpaceX
            val deltaY = nextTargetPos.y - pixelSpaceY

            val distance = sqrt(deltaX * deltaX + deltaY * deltaY)
            if (distance > 0.001f) {
                val directionX = deltaX / distance
                val directionY = deltaY / distance

                // Move closer towards our position
                val movement = min(distance, dt * movementSpeed * augmentSpeedMult)
                pixelSpaceX += directionX * movement
                pixelSpaceY += directionY * movement
            }

            // Check if we've switched room. Use our centre position, so
            // we switch room when we appear half-way across.
            // We must do this before updating our movement - if we're running
            // with a very high delta-time (for example, if we were stopped in
            // a debugger) then we'd be marked as being in the wrong room when
            // updateMovement was called.
            @Suppress("FoldInitializerAndIfToElvis")
            if (!room.containsShipSpace(pixelPositionCentre)) {
                val newRoom = room.ship.rooms.firstOrNull { it.containsShipSpace(pixelPositionCentre) }

                if (newRoom == null) {
                    throw IllegalStateException("Crewmember '$this' on ship '${room.ship.name}' walked into roomless position $pixelPosition")
                }

                room = newRoom

                // We should never be aligned to the grid while walking through
                // a door so we shouldn't have a roomPosition set, but check for
                // that just in case - if so, we need to update the room.
                positionChanged()
            }

            // Check if we've now reached our destination. If we're
            // very close, snap to the exact position.
            val newDistance = sqrt((nextTargetPos.x - pixelSpaceX).pow(2) + (nextTargetPos.y - pixelSpaceY).pow(2))
            if (newDistance < 0.01f) {
                pixelSpaceX = nextTargetPos.x.f
                pixelSpaceY = nextTargetPos.y.f

                this.nextTargetPos = null

                if (doorAttackPos == pixelPosition && doorToAttack!!.isLockedFor(this)) {
                    // Switch to attacking the door. Clear any punch left over
                    // from a fist-fight first: setting the action picks the
                    // animation, and only up/down punch animations exist.
                    isPunching = false
                    currentAction = Action.ATTACKING_DOOR
                } else {
                    // Calculate the next movement
                    updateMovement()
                }
            }

            // Check if a door needs to be held open for us.
            for (door in room.doors) {
                var centreX = door.offsetX
                var centreY = door.offsetY

                if (door.isVertical) {
                    centreY += ROOM_SIZE / 2
                } else {
                    centreX += ROOM_SIZE / 2
                }

                val distSq = pixelPositionCentre.distToSq(centreX, centreY)

                if (distSq < DOOR_OPEN_DISTANCE.pow(2)) {
                    door.crewRequestOpen(this)
                    break
                }
            }

            return
        }

        // If we're not centred but not moving, start walking to align ourselves to a cell.
        // This probably shouldn't happen, but check just in case.
        val roomPosition = this.roomPosition
        if (roomPosition == null) {
            this.nextTargetPos = pixelPositionCentre.divideTruncate(ROOM_SIZE.f) * ROOM_SIZE
            return
        }

        // Check if we're standing in the same cell as someone else.
        // This check is separate to the combat thing, since this
        // includes dying enemies (so their death animation is visible),
        // while the combat code doesn't (to avoid attacking
        // an already-dying enemy).
        sharesHostileCell = room.crew.any { it.mode != mode && it.standingPosition == roomPosition }

        // Check if any enemies are in the room
        val hostiles = room.crew.filter { it.mode != mode && it.currentAction != Action.DYING }
        if (hostiles.isNotEmpty() && canFight) {
            // Check if someone is standing in the same cell as us
            val sameCell = hostiles.firstOrNull { it.standingPosition == roomPosition }

            isPunching = sameCell != null && canPunch

            // Has the enemy walked out of the room?
            enemyToAttack?.let { target ->
                if (!hostiles.contains(target)) {
                    enemyToAttack = null
                    attackTimer = null
                }
            }

            updateAttack(Action.FIGHTING, dt, {
                val enemyWasDying = enemyToAttack!!.health <= 0f

                // Apply damage
                val damage = (3f..7f).random(Random.Default) * attackDamageMult
                enemyToAttack!!.dealDamage(CombatDamage(damage, this))

                if (enemyToAttack!!.health <= 0f && !enemyWasDying) {
                    onKilledCrew(enemyToAttack!!)
                }
            }, {
                // If we're punching someone always attack them, otherwise pick
                // someone in the room at random to shoot. Keep shooting the
                // crewmember we already targeted while they're still valid -
                // re-rolling every attack made the facing jump randomly between
                // shots (GitHub issues #57, #60).
                enemyToAttack = pickFightingTarget(sameCell, hostiles)
            })

            return
        }

        val system = room.system
        if (mode == SlotType.INTRUDER && standingShipHostile && system != null && !system.broken) {
            isPunching = false
            enemyToAttack = null

            updateAttack(Action.SABOTAGE, dt, {}, {})

            // Sabotage doesn't deal damage in bursts - it's constant 8% damage/second.
            // Note this is the same for any crew, regardless of the attack damage multiplier.
            val brokenLevel = system.attack(dt * 0.08f)

            if (brokenLevel) {
                onSabotagedSystem(system)
            }

            return
        }

        // If we're not fighting, clear all the combat-related variables.
        attackTimer = null
        enemyToAttack = null
        isPunching = false

        // If we're an intruder and there's nothing for us to do, just stand idle.
        // Otherwise, we'd start repairing breaches.
        if (mode == SlotType.INTRUDER) {
            currentAction = Action.IDLE
            return
        }


        // Check if this room is on fire, and we need to put it out.
        currentFireSlot = selectFireOrBreach(currentFireSlot, room.fires)
        if (currentFireSlot != -1) {
            currentAction = Action.FIRE_FIGHTING
            extinguishLoop.continueLoopPlayerOnly(room.ship)

            // See doc/fires. We include the 1.2x multiplier here, rather
            // than in the fire speed multiplier.
            val currentFire = room.fires[currentFireSlot]!!
            if (currentFire.health > 0f) {
                currentFire.health -= 1.2f * 0.08f * fireFightingSpeed * repairSpeed * dt

                if (currentFire.health == 0f) {
                    onFinishedExtinguishing()
                }
            }

            // TODO draw the fire extinguisher particles.

            return
        }

        // Do the same for fixing hull breaches.
        currentBreachSlot = selectFireOrBreach(currentBreachSlot, room.breaches)
        if (currentBreachSlot != -1) {
            currentAction = Action.REPAIRING_BREACH
            continueRepairSound(dt)

            val currentBreach = room.breaches[currentBreachSlot]!!
            currentBreach.health -= BreachInstance.CREW_REPAIR_RATE * repairSpeed * dt

            if (currentBreach.health == 0f) {
                onFinishedBreachRepair()
                room.breaches[currentBreachSlot] = null
            }

            return
        }

        // Check if the system in this room is broken, and if so repair it.
        system?.let { sys ->
            if (sys.damaged && canRepair) {
                currentAction = Action.REPAIRING
                continueRepairSound(dt)
                // The base repair speed is 8% per second, or 12.5 seconds to
                // repair one bar of damage.
                val didRepair = sys.repair(repairSpeed * 0.08f * dt)
                if (didRepair) {
                    // Builds skill in living crew
                    onFinishedRepair(sys)
                }
                return
            }
        }

        if (canManSystem && system?.isMannableBy(this) == true) {
            val computerPoint = system.configuration.computerPoint!!
            if (computerPoint posEq roomPosition) {
                currentAction = Action.MANNING
                return
            }

            // Walk to the computer if no-one is occupying that slot.
            // (don't specify ourselves as the allow argument, as we don't want
            //  to constantly call setTargetRoom when we're standing there)
            if (room.isSlotFree(computerPoint, mode)) {
                setTargetRoom(room)
            }
        }

        // Nothing else is being done
        currentAction = Action.IDLE
    }

    open fun draw(g: Graphics) {
        val sprite = computeSpriteDraw()

        drawBackground(sprite.frame, sprite.x0, sprite.y0, sprite.x1, sprite.y1, sprite.opacity)

        // Draw the actual image
        // This is moved into its own function so that living crew with layered
        // rendering can apply their different colour filters.
        drawImage(sprite.x0, sprite.y0, sprite.x1, sprite.y1, sprite.frame, sprite.opacity)
    }

    /**
     * Draw a red-tinted silhouette of this crewmember. This is how Slug
     * telepathy shows the crew aboard enemy ships: their positions are
     * visible even in rooms the player has no vision of, without revealing
     * the room's contents.
     */
    open fun drawTelepathy(g: Graphics) {
        val sprite = computeSpriteDraw()
        sprite.frame.draw(
            sprite.x0, sprite.y0, sprite.x1, sprite.y1,
            0f, 0f, sprite.frame.width.f, sprite.frame.height.f,
            sprite.opacity, Constants.CREW_TELEPATHY
        )
    }

    /**
     * Draw this crewmember's sprite scaled up around its centre. Used by
     * the touch UI's room-selection mode, which enlarges the selected
     * crew. The health bar is drawn separately via [drawScaledForeground]
     * (the engine draws all health bars in a second, on-top pass).
     */
    fun drawScaledBody(g: Graphics, scale: Float) {
        g.pushTransform()
        scaleAboutSpriteCentre(g, scale)
        draw(g)
        g.popTransform()
    }

    /**
     * The [drawScaledBody] counterpart for the foreground pass (health
     * bars, mind-control and healing animations).
     */
    fun drawScaledForeground(g: Graphics, scale: Float) {
        g.pushTransform()
        scaleAboutSpriteCentre(g, scale)
        drawForeground(g)
        g.popTransform()
    }

    private fun scaleAboutSpriteCentre(g: Graphics, scale: Float) {
        val sprite = computeSpriteDraw()
        val centreX = sprite.x0 + sprite.frame.width / 2f
        val centreY = sprite.y0 + sprite.frame.height / 2f

        g.translate(centreX, centreY)
        g.scale(scale, scale)
        g.translate(-centreX, -centreY)
    }

    // The shared sprite position/bounds maths for draw() and drawTelepathy().
    private fun computeSpriteDraw(): SpriteDraw {
        val cf = icon.currentFrame

        var spriteY = screenY
        var opacity = 1f
        var stretch = 0f
        if (currentAction == Action.TELEPORTING) {
            // The sprite image (and not the health bar - hence why this isn't
            // built into screenY) moves up when teleporting, since it needs
            // to go further up on the screen.
            spriteY -= 8

            // The player fades out, and stretches upwards while teleporting.
            val progress = teleportTimer / TELEPORT_ANIMATION_TIME
            if (room.ship != teleportingTo?.ship) {
                // Teleporting up
                opacity *= 1 - progress
                stretch = icon.frame * TELEPORT_IMAGE_STRETCH
            } else {
                // Teleporting down (the 2nd half of the animation)
                stretch = icon.frame * TELEPORT_IMAGE_STRETCH
                opacity *= progress
            }
        }

        if (currentAction == Action.CLONING) {
            // Cloning has the same animation as the 2nd half of teleporting.
            // Note here though that cloneAnimationTimer goes down rather than up.
            val progress = 1 - cloneAnimationTimer / TELEPORT_ANIMATION_TIME
            spriteY -= 8
            stretch = icon.frame * TELEPORT_IMAGE_STRETCH
            opacity *= progress
        }

        // Calculate the bounds of the image
        val height = cf.height * (stretch + 1)
        val x0 = screenX.f
        val y0 = spriteY - stretch * cf.height
        val x1 = x0 + cf.width
        val y1 = y0 + height

        return SpriteDraw(cf, x0, y0, x1, y1, opacity)
    }

    private class SpriteDraw(
        val frame: Image,
        val x0: Float,
        val y0: Float,
        val x1: Float,
        val y1: Float,
        val opacity: Float
    )

    fun drawPortrait(x: Int, y: Int, backgroundHighlight: Boolean, scale: Float = 1f) {
        val x1 = x.f + portraitImage.width * scale
        val y1 = y.f + portraitImage.height * scale

        if (backgroundHighlight) {
            drawBackground(portraitImage, x.f, y.f, x1, y1, 1f)
        }

        drawImage(
            x.f, y.f, x1, y1,
            portraitImage, 1f
        )
    }

    private fun drawBackground(image: Image, x0: Float, y0: Float, x1: Float, y1: Float, opacity: Float) {
        if (backImg == null) {
            return
        }

        // Bit of a hack, since we're drawn from the ship
        val isSelected = game.shipUI.isCrewHighlighted(this)

        // Draw the background image - the coloured hint that changes
        // when you mouse over the crew.
        // This is missing for drones, which makes sense as you can't
        // select them.
        val backSubImg = backImg!!.getSubImage(
            image.textureOffsetX,
            image.textureOffsetY,
            image.width,
            image.height
        )
        val backColour = when {
            showRedOutline -> CREW_HOSTILE_BG
            isSelected -> CREW_SELECTED_BG
            else -> CREW_DESELECTED_BG
        }
        backSubImg.draw(x0, y0, x1, y1, 0f, 0f, image.width.f, image.height.f, opacity, backColour)
    }

    protected open fun drawImage(
        // The corners of the image as it should be drawn on-screen.
        // This is stretched for the teleport animation.
        x0: Float, y0: Float,
        x1: Float, y1: Float,

        // The image to be drawn, from the base sprite sheet.
        baseFrame: Image,

        alpha: Float
    ) {
        baseFrame.draw(x0, y0, x1, y1, 0f, 0f, baseFrame.width.f, baseFrame.height.f, alpha, Colour.white)
    }

    open fun drawForeground(g: Graphics) {
        // It should already be pretty obvious what their health is...
        if (currentAction == Action.DYING)
            return

        // Draw the health bar
        if (showHealthBar) {
            val healthBox = game.getImg("img/people/health_box.png")
            healthBox.draw(screenX - 1f, screenY.f)

            val friendly = (mode == SlotType.CREW) == room.ship.isPlayerShip

            val width = ceil(25f * health / maxHealth).toInt()
            g.colour = if (friendly) Colour.green else Colour.red
            g.fillRect(screenX + 4f, screenY + 3f, width.f, 3f)
        }

        // Draw the healing sparkles centred above the crewmember's head.
        // Note drawForeground has already returned if we're dying.
        if (isBeingHealed) {
            if (healingAnimation == null)
                healingAnimation = HEALING_ANIM.startLooping(game)

            val anim = healingAnimation!!
            anim.draw(
                screenX.f + (icon.currentFrame.width - anim.width) / 2f,
                screenY.f - anim.height / 2f
            )
        }

        // Draw the stun stars centred above the crewmember's head (same
        // anchor as the healing sparkles - the strip is 5 frames of 14x14).
        if (isStunned) {
            if (stunAnimation == null)
                stunAnimation = STUN_ANIM.startLooping(game)

            val anim = stunAnimation!!
            anim.draw(
                screenX.f + (icon.currentFrame.width - anim.width) / 2f,
                screenY.f - anim.height / 2f
            )
        }
    }

    open fun dealDamage(damage: AbstractCrewDamage) {
        if (game.debugFlags.noCrewDamage.set)
            return

        // If we're currently playing the dying animation, nothing can stop it.
        // Similarly, if we've hit zero health, we shouldn't then be able to
        // heal back out of it.
        // If on one update a crewmember was both damaged and then healed, they'd
        // never be able to die as long as both of those were done before the
        // crew's update function was called, as the health would be clamped at
        // zero then incremented by healing.
        if (currentAction == Action.DYING || health == 0f)
            return

        val oldHealth = health

        // Clamp max health to avoid over-healing with the heal burst
        health = (health - damage.amount).coerceIn(0f, maxHealth)

        // Vanilla plays a warning beep when one of the player's crew is
        // damaged down to 25 HP or below (sounds.xml: lowCrewHealth ->
        // ship/bp_SFX_HealthWarning.ogg). It's edge-triggered - vanilla
        // compares the int-truncated health before and after the damage -
        // so it doesn't repeat while they stay low; healing back above the
        // threshold re-arms it. Only real crew (vanilla IsCrew()) belonging
        // to the player (vanilla iShipId == 0) beep: intruders, defenders
        // and boarding-drone pawns are silent. Ref: vanilla
        // CrewMember::DirectModifyHealth via the FTL-Hyperspace hook.
        if (damage.amount > 0f && this is LivingCrew && ownerShip?.isPlayerShip == true) {
            if (health.toInt() <= LOW_HEALTH_WARNING_HP && oldHealth.toInt() > LOW_HEALTH_WARNING_HP) {
                game.sounds.getSampleOrWarn("lowCrewHealth")?.play()
            }
        }

        // Dying is handled in the update loop
    }

    /**
     * Update the attack animation for fighting and sabotage actions.
     */
    /**
     * Pick who to fight this attack cycle: whoever occupies our cell
     * (melee) takes priority, then we stick with our current target while
     * they're still a valid hostile - re-rolling every attack made the
     * facing jump randomly between shots (GitHub issues #57, #60) - and
     * only brand-new fights pick a target at random.
     */
    internal fun pickFightingTarget(sameCell: AbstractCrew?, hostiles: List<AbstractCrew>): AbstractCrew {
        return when {
            sameCell != null -> sameCell
            hostiles.contains(enemyToAttack) -> enemyToAttack!!
            else -> hostiles.random()
        }
    }

    private fun updateAttack(action: Action, dt: Float, dealDamage: () -> Unit, onAnimationStart: () -> Unit) {
        // Reset everything if we switch between attacking and sabotaging
        // Otherwise we could end up doing damage after we started attacking
        // a system, and have a null enemy we're shooting at.
        if (currentAction != action) {
            attackTimer = null
            enemyToAttack = null
            isPunching = false
        }
        currentAction = action

        // Melee fights play the brawling loop while punches fly - vanilla
        // behaviour, the volume scales with the number of fighting crew.
        if (action == Action.FIGHTING && isPunching)
            brawlingLoop.continueLoopAnyShip()

        if (attackTimer != null) {
            attackTimer = attackTimer!! - dt
        }

        if (attackTimer != null && attackTimer!! <= damageTime) {
            damageTime = -1f

            dealDamage()

            // When shooting (rather than punching), play the little laser graphic.
            // Purely cosmetic - the damage has already been applied.
            if (!isPunching) {
                // Vanilla shoots at the room's centre when sabotaging a
                // system, so boarders fire (and are heard) there too.
                val target = when (action) {
                    Action.SABOTAGE -> room.pixelCentre
                    else -> enemyToAttack?.getPixelPositionCentre()
                }
                if (target != null) {
                    // Fire from gun height (slightly above the sprite centre).
                    val muzzle = Point(getPixelPositionCentre().x, getPixelPositionCentre().y - 6)
                    room.ship.spawnCrewShot(muzzle, target, room)

                    // Vanilla plays one of three shots per attack, picked
                    // by race (issues #17, #72).
                    game.sounds.getSampleOrWarn("$shotSound${(1..3).random()}")?.play()
                }
            }
        }

        if (attackTimer == null || attackTimer!! <= 0f) {
            attackTimer = (1.0f..1.3f).random(Random.Default)
            attackDuration = attackTimer!!

            // Apply the damage half-way through the animation
            damageTime = attackTimer!! / 2f

            onAnimationStart()

            // Restart the fighting animation, and set its duration equal to that of the attack.
            updateAnimation()
        }
    }

    /**
     * Recalculate (via pathfinding) the player's current [nextTargetPos] to get to
     * their desired target.
     */
    private fun updateMovement() {
        // Clear these out, so they don't stick around when we're not pathing to a door.
        // Otherwise this could result in us attacking a door in the update loop, if
        // we're supposed to be idle.
        val oldDoorToAttack = doorToAttack
        val oldAttackPos = doorAttackPos
        doorAttackPos = null
        doorToAttack = null

        val currentTarget = pathingTarget ?: return

        // It's fine to compare floats, since we snap into position.
        if (currentTarget.offsetX.f == pixelSpaceX && currentTarget.offsetY.f == pixelSpaceY) {
            pathingTarget = null
            return
        }

        // Rather than using roomPosition, recalculate it here from our centre.
        // This is because we might have our movement changed when we're already moving.
        val roomPos = findNearestRoomPos()

        // If we're already in the same cell as our target, we can safely walk there.
        // Using the pathfinder wouldn't do anything useful - indeed, we'd get
        // a null pointer exception since [next] would be null.
        if (roomPos == currentTarget) {
            nextTargetPos = ConstPoint(roomPos.offsetX, roomPos.offsetY)
            return
        }

        val pf = room.ship.pathFinder
        pf.path(currentTarget)
        val current = pf.nodes.getValue(roomPos)
        val next = current.next!!.pos

        // Walking through doorways is a bit more complicated than
        // other cases, because doors can be locked. Thus this is split
        // into its own method.
        if (next.room != room) {
            nextTargetPos = walkThroughDoor(roomPos, next, oldDoorToAttack, oldAttackPos)
            return
        }

        // We're being to walk somewhere in the same room. If we were walking
        // through a doorway when our target was changed, first walk back fully
        // inside the room before we go anywhere else.
        // We need to do this rather than just grid-aligning ourselves, to avoid
        // walking in odd directions if we were misaligned due to attacking a door.
        val roomX = room.offsetX
        val roomY = room.offsetY
        val clampedX = pixelPosition.x.coerceIn(roomX..roomX + room.pixelWidth - ROOM_SIZE)
        val clampedY = pixelPosition.y.coerceIn(roomY..roomY + room.pixelHeight - ROOM_SIZE)

        if (clampedX == pixelPosition.x && clampedY == pixelPosition.y) {
            // We're already within the room limits
            nextTargetPos = ConstPoint(next.offsetX, next.offsetY)
        } else {
            nextTargetPos = ConstPoint(clampedX, clampedY)
        }
    }

    private fun walkThroughDoor(
        current: RoomPoint,
        next: RoomPoint,
        oldDoorToAttack: Door?,
        oldAttackPos: IPoint?
    ): IPoint {
        // Figure out what door we're supposed to walk through.
        // It's fine to only check next in hasRoomPos, since we should
        // only ever have one door in a single room that can connect
        // to a given cell in another room.
        val door = current.room.doors.first { it.hasRoomPos(next) }

        // If we're not either grid-aligned or already walking through
        // the door, align ourselves.
        if (roomPosition == null && !door.checkPlayerPos(room, pixelPosition)) {
            return ConstPoint(current.offsetX, current.offsetY)
        }

        // Unless the door is locked, we can walk right through.
        if (!door.isLockedFor(this)) {
            return ConstPoint(next.offsetX, next.offsetY)
        }

        // If we're already attacking this door, don't move.
        if (oldDoorToAttack == door) {
            oldAttackPos?.let {
                doorToAttack = oldDoorToAttack
                doorAttackPos = it
                return it
            }
        }

        // Align ourselves with some point along the face of the door, and
        // from there we'll start shooting at it.

        // How far we have to move towards the door to stand in the shooting position.
        // There's 11 set somewhere in vanilla (CrewMember::GetNewGoal) for this, but
        // I can't figure out how it's related, and our value was measured from
        // a screenshot so it should be reasonable.
        val gapOffset = 8

        // The position along the face of the door to stand at
        val faceOffset = (-8..8).random()

        // This is the top-left corner of the door
        val doorX = door.offsetX
        val doorY = door.offsetY

        val currentX = current.offsetX
        val currentY = current.offsetY

        // Line up along the face of the door, with the previously selected
        // random offset to make multiple crew visible.
        val pos = when {
            door.isVertical && pixelSpaceX < doorX -> ConstPoint(currentX + gapOffset, doorY + faceOffset)
            door.isVertical -> ConstPoint(currentX - gapOffset, doorY + faceOffset)

            pixelSpaceY < doorY -> ConstPoint(doorX + faceOffset, currentY + gapOffset)
            else -> ConstPoint(doorX + faceOffset, currentY - gapOffset)
        }
        doorAttackPos = pos
        doorToAttack = door
        return pos
    }

    private fun dirAsString(dir: Direction): String {
        return when (dir) {
            Direction.UP -> "up"
            Direction.DOWN -> "down"
            Direction.LEFT -> "left"
            Direction.RIGHT -> "right"

            Direction.RIGHT_DOWN -> "right"
            Direction.LEFT_UP -> "up"
            Direction.DOWN_LEFT -> "left"
            Direction.UP_RIGHT -> "up"
        }
    }

    protected open fun updateAnimation() {
        icon = when (currentAction) {
            Action.IDLE -> portraitAnim.startLooping(game)

            Action.MOVING -> {
                // We can have a null targetPos for a short amount of time, while
                // changing as we reach a target position before it's reset.
                val target = nextTargetPos ?: return

                val deltaX = target.x - pixelSpaceX
                val deltaY = target.y - pixelSpaceY
                val direction = Direction.bestFit(deltaX, deltaY)

                // If we're already using the right animation, don't restart it.
                if (walkDirection == direction)
                    return
                walkDirection = direction

                anims["${codename}_walk_${dirAsString(direction)}"].startLooping(game)
            }

            Action.MANNING -> anims["${codename}_type_${dirAsString(room.system!!.configuration.computerDirection!!)}"]
                .startLooping(game)

            Action.REPAIRING, Action.REPAIRING_BREACH -> anims["${codename}_repair"].startLooping(game)

            Action.FIGHTING, Action.SABOTAGE, Action.ATTACKING_DOOR -> {
                // Figure out the direction.
                val dir: Direction = when {
                    // When sabotaging, boarders in a two-cell room face the obvious
                    // centre, and in a four-cell room the top two point down, the
                    // bottom-left boarder faces right, and the bottom-right one
                    // faces left.
                    currentAction == Action.SABOTAGE -> when {
                        room.width == 1 && roomPosition!!.y == 0 -> Direction.DOWN
                        room.width == 1 && roomPosition!!.y == 1 -> Direction.UP

                        room.height == 1 && roomPosition!!.x == 0 -> Direction.RIGHT
                        room.height == 1 && roomPosition!!.x == 1 -> Direction.LEFT

                        roomPosition!!.y == 0 -> Direction.DOWN
                        roomPosition!!.x == 0 -> Direction.RIGHT
                        else -> Direction.UP
                    }

                    // When attacking the door, face towards the middle of the door.
                    // Since crew are distributed across the face of the door randomly,
                    // this means a group is all facing towards the same point.
                    currentAction == Action.ATTACKING_DOOR -> Direction.bestFit(
                        pixelPositionCentre,
                        doorToAttack?.pixelCentre ?: ConstPoint.ZERO // Null while deserialising
                    )

                    // If two parties are in the same cell, the crewmember stands
                    // at the top and the intruder stands at the bottom.
                    sharesHostileCell && mode == SlotType.CREW -> Direction.DOWN
                    sharesHostileCell && mode == SlotType.INTRUDER -> Direction.UP

                    // When combat is starting, we might not have the enemy selected yet.
                    enemyToAttack == null -> Direction.UP

                    // Otherwise we're standing in the open, shooting at someone.
                    else -> Direction.bestFit(pixelPosition, enemyToAttack!!.pixelPosition)
                }

                // We have to update the icon each time the punch timer expires,
                // so make it obvious if that isn't done by not looping.
                val icon = when (isPunching) {
                    true -> anims["${codename}_punch_${dirAsString(dir)}"].startSingle(game)
                    false -> anims["${codename}_shoot_${dirAsString(dir)}"].startSingle(game)
                }

                // Vanilla plays the shooting animation once per attack - each
                // race has fully-authored per-direction shoot strips (3-4
                // frames, 1s, matching the attack cycle), and the exe has a
                // CrewAnimation::UpdateShooting/FireShot/GetFiringFrame chain
                // driving the firing visuals. Restarting per attack and
                // stretching it over attackDuration (like punches) matches the
                // vanilla rhythm: strike, hold the final aim frame, strike
                // again.

                // Leave the animation at its default 1 second if
                // the attack timer isn't set, as the animation will
                // be updated again once it's set.
                // Note we have to use attackDuration not attackTimer,
                // to avoid the animation duration changing after serialisation
                // since attackTimer will have decreased.
                if (attackTimer != null) {
                    icon.duration = attackDuration
                }

                icon
            }

            // Don't loop, we'll disappear when the animation finishes
            Action.DYING -> anims["${codename}_death_right"].startSingle(game)

            Action.TELEPORTING -> {
                // If we're beaming back down on the destination ship, play it backwards.
                val backwards = teleportingTo?.ship == room.ship

                // Stop at the end, as it would look weird if we restarted for a moment.
                anims["${codename}_teleport"].startSingle(game, 1f, backwards)
            }

            Action.CLONING -> {
                // This just re-uses the teleport animation
                anims["${codename}_teleport"].startSingle(game, 1f, true)
            }

            Action.FIRE_FIGHTING -> {
                // Note that currentFireSlot can be zero while we're deserialising
                // It'll later be changed and updateAnimation called again, but in
                // the meantime we mustn't crash.
                val firePos = when {
                    currentFireSlot == -1 -> ConstPoint.ZERO
                    else -> room.slotToPoint(currentFireSlot)
                }

                val direction: Direction = if (firePos posEq roomPosition!!) {
                    // If it's in the same cell as us, point down.
                    Direction.DOWN
                } else {
                    Direction.bestFit(roomPosition!!, firePos)
                }

                anims["${codename}_fire_${dirAsString(direction)}"].startLooping(game)
            }
        }

        if (currentAction != Action.MOVING) {
            walkDirection = null
        }
    }

    fun setTargetRoom(value: Room): Boolean {
        val computerPoint = value.system?.configuration?.computerPoint
        if (computerPoint != null)
            if (setTargetRoom(value, computerPoint))
                return true

        // If we're being told to go to our current room, see if our
        // current position is still valid. This might not be the case
        // if this was called by updateCrewReservedSlots.
        val currentPos = standingPosition
        if (value == room && currentPos != null) {
            if (setTargetRoom(room, currentPos)) {
                return true
            }
        }

        val freeSlot = value.firstFreeSlot(mode)
        if (freeSlot != null) {
            if (setTargetRoom(value, freeSlot)) {
                return true
            }
        }

        return false
    }

    fun setTargetRoom(value: Room, pos: IPoint): Boolean {
        // Check if the slot is free. We have to do this *before* checking
        // if we're already pathing to or in the slot.
        // This only matters if we're not marked as occupying this slot - this
        // should never be the case, but if two crew walk into the same
        // slot somehow it will happen while the conflict is being resolved.
        if (!value.isSlotFree(pos, mode, this))
            return false

        // If we're already going to, or are at, this point then do nothing.
        if (pathingTarget?.room == value && pathingTarget!! posEq pos)
            return true
        if (room == value && standingPosition?.posEq(pos) == true)
            return true

        // Verify we have a path to this room
        val pf = room.ship.pathFinder
        pf.path(RoomPoint(value, ConstPoint.ZERO))
        val pNode = pf.nodes.getValue(findNearestRoomPos())
        if (pNode.next == null && value != room)
            return false

        pathingTarget = RoomPoint(value, pos)
        return true
    }

    fun jumpTo(newPoint: RoomPoint): Unit = jumpTo(newPoint.room, newPoint)

    /**
     * Set the room and position to the given values.
     *
     * This ensures movement is updated appropriately and only once.
     *
     * [newPoint] is given in units of cells, not pixels.
     */
    fun jumpTo(newRoom: Room, newPoint: IPoint) {
        room = newRoom
        pixelSpaceX = newRoom.offsetX.f + newPoint.x * ROOM_SIZE
        pixelSpaceY = newRoom.offsetY.f + newPoint.y * ROOM_SIZE


        // This has already been done when we updated the pixel positions,
        // but make it explicit since we changed rooms.
        positionChanged()

        updateMovement()

        // If we stay in the manning state and switch room, we'll crash as
        // the system will disappear.
        currentAction = Action.IDLE

        // Unless we're moving (but even then do it just to be safe),
        // we're now occupying a different slot. Thus update them all.
        room.ship.updateCrewReservedSlots()
    }

    /**
     * Immediately remove this crew from the ship. This is run after
     * the dying animation finishes.
     */
    open fun removeFromShip() {
        room.ship.crew.remove(this)
        room.ship.updateCrewReservedSlots()

        // If we're paused, make sure this applies immediately
        room.ship.sys.updatePlayerCrew()
    }

    /**
     * [playSound] is false for crew going down with their destroyed ship:
     * vanilla only plays the hull explosion then, not a scream per crew.
     */
    open fun onStartedDying(playSound: Boolean = true) {
        if (!playSound)
            return

        // Death sounds: engi, mantis, rock, zoltan and crystal crew have
        // race-specific ones (the engiDeath wiring is user-confirmed by
        // ear against vanilla); every other race (human, slug, ghost,
        // anaerobic) uses the generic gendered set death1-2 /
        // femaleDeath1-3 - slugs reusing the human sounds is also the
        // fandom wiki's Slugs-trivia note. The old slug mapping played
        // shrikeDeath, a leftover of the cut Shrike race that sounds like
        // the Engi death, which is what the reporter heard.
        val deathSound = when (codename) {
            "engi" -> "engiDeath"
            "mantis" -> "mantisDeath"
            "rock" -> "rockDeath"
            "zoltan" -> "energyDeath"
            "crystal" -> "crystalDeath"
            else -> if ((this as? LivingCrew)?.info?.isFemale == true)
                "femaleDeath${(1..3).random()}"
            else
                "death${(1..2).random()}"
        }
        game.sounds.getSampleOrWarn(deathSound)?.play()
    }

    open fun onFinishedDying() {
        removeFromShip()
    }

    open fun onCloned() {
        health = maxHealth

        // Play the teleport animation after cloning.
        cloneAnimationTimer = TELEPORT_ANIMATION_TIME

        // Clear out movement for the same reason as when teleporting - we might
        // be respawning on a different ship than the one we were killed on.
        // In any case, in vanilla crew don't run back to the place they died.
        nextTargetPos = null
        pathingTarget = null

        // Switch to the cloning state immediately, so we don't spend one frame
        // with our old animation.
        currentAction = Action.CLONING
    }

    /**
     * Called whenever this crewmember does the final point of repair to fix
     * a system by a level.
     */
    open fun onFinishedRepair(sys: AbstractSystem) {
    }

    /**
     * Called whenever this crewmember finishes repairing a breach.
     */
    open fun onFinishedBreachRepair() {
    }

    /**
     * Called whenever this crewmember finishes putting out a fire.
     */
    open fun onFinishedExtinguishing() {
    }

    open fun onKilledCrew(enemy: AbstractCrew) {
    }

    open fun onSabotagedSystem(system: AbstractSystem) {
    }

    /**
     * Teleport to a room on an enemy ship, playing the teleport animation.
     */
    fun teleportAnimatedTo(room: Room) {
        // Make sure we're teleporting to another ship
        require(room.ship != this.room.ship)

        teleportingTo = room
        teleportTimer = 0f
    }

    /**
     * A hook function for subclasses, called just after the crew swaps
     * between the two ships.
     */
    protected open fun onMidTeleport() {
    }

    /**
     * Find the RoomPos that best fits our current pixel position.
     *
     * This is distinct from [roomPosition], which is null unless
     * we're exactly pixel-aligned.
     */
    fun findNearestRoomPos(): RoomPoint {
        return RoomPoint(
            room,
            (pixelPositionCentre.x - room.offsetX) / ROOM_SIZE,
            (pixelPositionCentre.y - room.offsetY) / ROOM_SIZE
        )
    }

    private fun positionChanged() {
        pixelPosition.set(pixelSpaceX.toInt(), pixelSpaceY.toInt())
        pixelPositionCentre.x = pixelPosition.x + ROOM_SIZE / 2
        pixelPositionCentre.y = pixelPosition.y + ROOM_SIZE / 2

        // Check we're pixel-aligned. Being exact about floats is fine
        // since we snap into position anyway.
        if (pixelSpaceX.toInt().toFloat() != pixelSpaceX || pixelSpaceY.toInt().toFloat() != pixelSpaceY) {
            roomPosition = null
            return
        }

        // Calculate our cell-aligned position, if we are cell-aligned.
        val roomPosX = pixelPosition.x - room.offsetX
        val roomPosY = pixelPosition.y - room.offsetY
        if (roomPosX % ROOM_SIZE != 0 || roomPosY % ROOM_SIZE != 0) {
            roomPosition = null
            return
        }

        val cellX = roomPosX / ROOM_SIZE
        val cellY = roomPosY / ROOM_SIZE

        // Only update the position if it has changed, to save an allocation.
        val currentPos = roomPosition
        if (currentPos != null && currentPos.x == cellX && currentPos.y == cellY && currentPos.room == room) {
            return
        }

        roomPosition = RoomPoint(room, cellX, cellY)
    }

    private fun selectFireOrBreach(currentSlot: Int, slots: Array<*>): Int {
        var newSlot = currentSlot
        var changedSlot = false
        if (newSlot != -1 && slots[newSlot] == null) {
            // The fire we were fighting has gone out, so either pick
            // a different one or switch to another action.
            newSlot = -1
            changedSlot = true
        }
        if (newSlot == -1 && canRepair) {
            newSlot = findFirstFireOrBreach(slots)
        }
        if (newSlot == -1)
            return newSlot

        // We have to change our animation if we move on to a new fire.
        if (changedSlot) {
            updateAnimation()
        }
        return newSlot
    }

    private fun findFirstFireOrBreach(slots: Array<*>): Int {
        // This order is annoyingly different to the crew slot order
        for (x in 0 until room.width) {
            for (y in 0 until room.height) {
                val idx = x + y * room.width

                if (slots[idx] != null) {
                    return idx
                }
            }
        }

        return -1
    }

    open fun saveToXML(elem: Element, refs: ObjectRefs) {
        SaveUtil.addObjectId(elem, refs, this)
        elem.setAttribute("type", codename)

        // We can't use the normal point serialisation since
        // it doesn't support floating-point values.
        SaveUtil.addAttrFloat(elem, "x", pixelSpaceX)
        SaveUtil.addAttrFloat(elem, "y", pixelSpaceY)

        SaveUtil.addAttrFloat(elem, "health", health)
        SaveUtil.addAttr(elem, "action", currentAction.name)

        if (pathingTarget != null) {
            SaveUtil.addRoomPoint(elem, "pathingTarget", pathingTarget!!)
        }

        if (nextTargetPos != null) {
            SaveUtil.addPoint(elem, "nextTargetPos", nextTargetPos!!)
        }

        if (doorToAttack != null) {
            val doorAttackElem = Element("doorToAttack")
            val doorId = room.ship.doors.indexOf(doorToAttack!!)
            SaveUtil.addAttrInt(doorAttackElem, "id", doorId)
            SaveUtil.addAttrInt(doorAttackElem, "standX", doorAttackPos!!.x)
            SaveUtil.addAttrInt(doorAttackElem, "standY", doorAttackPos!!.y)
            elem.addContent(doorAttackElem)
        }

        // Combat stuff
        if (currentAction.isAttackAction) {
            val combat = Element("combat")

            // The target can already be gone from the game - eg a boarding
            // drone whose ship has left - and saving the reference would
            // throw, failing the whole save. Leave both it and the attack
            // timer out instead: on load the crewmember picks a new target,
            // exactly as when one walks out of the room.
            val target = enemyToAttack?.takeIf { refs.contains(it) }
            if (target != null || enemyToAttack == null)
                SaveUtil.addAttrFloat(combat, "attackTimer", attackTimer)
            SaveUtil.addAttrFloat(combat, "attackDuration", attackDuration)
            SaveUtil.addAttrFloat(combat, "damageTimer", damageTime)
            SaveUtil.addAttrRef(combat, "enemy", refs, target)
            SaveUtil.addAttrBool(combat, "isPunching", isPunching)
            SaveUtil.addAttrBool(combat, "sharesHostileCell", sharesHostileCell)
            // isPunching and sharesHostileCell are only used for animations
            elem.addContent(combat)
        }

        // Only save a teleport whose destination ship is part of the save.
        if (teleportingTo != null && refs.contains(teleportingTo!!.ship)) {
            val teleport = Element("teleporting")
            teleport.setAttribute("destRoom", teleportingTo!!.id.toString())
            teleport.setAttribute("destShip", refs[teleportingTo!!.ship])
            teleport.setAttribute("timer", teleportTimer.toString())
            elem.addContent(teleport)
        }

        if (currentAction == Action.CLONING) {
            SaveUtil.addTagFloat(elem, "cloneTimer", cloneAnimationTimer)
        }

        if (currentAction == Action.FIRE_FIGHTING) {
            SaveUtil.addTagInt(elem, "fireSlot", currentFireSlot)
        }

        if (currentAction == Action.REPAIRING_BREACH) {
            SaveUtil.addTagInt(elem, "breachSlot", currentBreachSlot)
        }

        // Serialise the animation progress, so we can use it for stuff like
        // checking if the dying animation has finished.
        SaveUtil.addAttrFloat(elem, "animTimer", icon.timer)
    }

    open fun loadFromXML(elem: Element, refs: RefLoader) {
        SaveUtil.registerObjectId(elem, refs, this)

        // The 'type' property is already read by the class that spawns us,
        // we just need to check it.
        require(codename == elem.getAttributeValue("type")) { "Wrong crewmember type was spawned!" }

        pixelSpaceX = SaveUtil.getAttrFloat(elem, "x")
        pixelSpaceY = SaveUtil.getAttrFloat(elem, "y")

        // Correctly set what room we're in - as soon as we start setting
        // target positions and stuff like that, we'll be updating the
        // occupied cells which needs to know what room we're in.
        room = room.ship.rooms.first { it.containsShipSpace(pixelPositionCentre) }
        positionChanged()

        health = SaveUtil.getAttrFloat(elem, "health")
        currentAction = Action.valueOf(SaveUtil.getAttr(elem, "action"))

        if (elem.getChild("pathingTarget") != null) {
            pathingTarget = SaveUtil.getRoomPoint(elem, "pathingTarget", room.ship)
        } else {
            // This might be required if we're spawned into the wrong
            // room, while we're being created but before being deserialised.
            pathingTarget = null
        }

        // Have to deserialise this after pathingTarget, since setting
        // that overwrites it.
        if (elem.getChild("nextTargetPos") != null) {
            nextTargetPos = SaveUtil.getPoint(elem, "nextTargetPos")
        } else {
            nextTargetPos = null
        }

        val doorAttackElem = elem.getChild("doorToAttack")
        if (doorAttackElem != null) {
            val doorId = SaveUtil.getAttrInt(doorAttackElem, "id")
            val standX = SaveUtil.getAttrInt(doorAttackElem, "standX")
            val standY = SaveUtil.getAttrInt(doorAttackElem, "standY")

            doorToAttack = room.ship.doors[doorId]
            doorAttackPos = ConstPoint(standX, standY)
        } else {
            // Just in case this is set for the same reason as nextTargetPos.
            doorToAttack = null
            doorAttackPos = null
        }

        // Combat stuff
        val combat = elem.getChild("combat")
        if (currentAction.isAttackAction) {
            attackTimer = combat.getAttributeValue("attackTimer")?.toFloatOrNull()
            attackDuration = SaveUtil.getAttrFloat(combat, "attackDuration")
            damageTime = SaveUtil.getAttrFloat(combat, "damageTimer")
            SaveUtil.getAttrRef(combat, "enemy", refs, AbstractCrew::class.java) { enemyToAttack = it }
            isPunching = SaveUtil.getAttrBool(combat, "isPunching")
            sharesHostileCell = SaveUtil.getAttrBool(combat, "sharesHostileCell")
        }

        val teleport = elem.getChild("teleporting")
        if (teleport != null) {
            val roomId = teleport.getAttributeValue("destRoom").toInt()
            val shipRef = teleport.getAttributeValue("destShip")
            refs.asyncResolve(Ship::class.java, shipRef) { teleportingTo = it!!.rooms[roomId] }
            teleportTimer = teleport.getAttributeValue("timer").toFloat()
        }

        if (currentAction == Action.CLONING) {
            cloneAnimationTimer = SaveUtil.getTagFloat(elem, "cloneTimer")
        }

        if (currentAction == Action.FIRE_FIGHTING) {
            currentFireSlot = SaveUtil.getTagInt(elem, "fireSlot")
        }

        if (currentAction == Action.REPAIRING_BREACH) {
            currentBreachSlot = SaveUtil.getTagInt(elem, "breachSlot")
        }

        // Load this *after* the enemy we're attacking is set, which
        // means during resolution time.
        refs.addOnResolveFunction {
            // The icon might be changed by our newly-loaded combat stuff.
            // Otherwise, this would be set when currentAction is.
            updateAnimation()

            icon.timer = SaveUtil.getAttrFloat(elem, "animTimer")
        }
    }

    enum class SlotType {
        CREW,
        INTRUDER;

        val other
            get() = when (this) {
                CREW -> INTRUDER
                INTRUDER -> CREW
            }
    }

    enum class Action {
        IDLE,
        MOVING,
        ATTACKING_DOOR,
        MANNING, // Working at a computer
        REPAIRING,
        REPAIRING_BREACH,
        FIRE_FIGHTING,
        FIGHTING,
        SABOTAGE,
        TELEPORTING,
        DYING,
        CLONING, // Playing the animation after being cloned
        ;

        val isAttackAction: Boolean
            get() = when (this) {
                ATTACKING_DOOR, SABOTAGE, FIGHTING -> true
                else -> false
            }

        /**
         * Is the crew member in an idle-ish state, where they'll remain in
         * that state for a prolonged period of time if no more damage occurs?
         */
        val isIdle: Boolean
            get() = when (this) {
                IDLE, MANNING -> true
                else -> false
            }
    }

    companion object {
        /**
         * When one of the player's crew is damaged across this many HP
         * (int-truncated, vanilla semantics), the lowCrewHealth warning
         * sound plays. Vanilla uses a flat 25 HP for every race - not a
         * fraction of max health.
         */
        const val LOW_HEALTH_WARNING_HP = 25

        // How often a repairing Rock's random thud sound replays. The thud
        // samples are 2s long but the audible hit is at the front, so pace
        // them faster than that or the repair reads as silence between hits
        // (tuned by ear against vanilla; nudge if needed).
        const val REPAIR_THUD_CADENCE = 1f

        // The per-frame time; a full loop of the healing animation takes
        // 11 * this many seconds.
        private const val HEALING_ANIM_FRAME_TIME = 0.15f

        // Same pace for the stun stars (by-eye; tune if the spin looks off).
        private const val STUN_ANIM_FRAME_TIME = 0.15f

        /**
         * The green sparkles vanilla FTL draws above crewmembers being healed
         * in a medbay. Vanilla hardcodes this effect - it isn't listed in
         * animations.xml - so the animation is defined here instead.
         * The strip is 11 frames of 32x32.
         */
        private val HEALING_ANIM = AnimationSpec(
            Animations.SpriteSheetSpec("img/people/healing_strip11.png", 32, 32, 352, 32),
            "healing", 0, 0, 11, HEALING_ANIM_FRAME_TIME
        )

        /**
         * The crew-stun stars: img/people/stun_strip5.png is 5 frames of
         * 14x14, drawn centred above the stunned crewmember's head.
         */
        private val STUN_ANIM = AnimationSpec(
            Animations.SpriteSheetSpec("img/people/stun_strip5.png", 14, 14, 70, 14),
            "stun", 0, 0, 5, STUN_ANIM_FRAME_TIME
        )

        // Crystal Lockdown timings, from the wiki's Crystal Lockdown page.
        const val LOCKDOWN_DURATION: Float = 12f
        const val LOCKDOWN_RECHARGE: Float = 50f

        const val TELEPORT_ANIMATION_TIME: Float = 0.5f
        const val TELEPORT_IMAGE_STRETCH: Float = 0.1f

        // See https://mikehopley.github.io/ftl-crew-speed/
        // This is in pixels per second, taken from the fastest
        // speed, converted to pixels and rounded from 79.8 to 80.
        const val BASE_MOVEMENT_SPEED: Float = 80f

        const val DOOR_OPEN_DISTANCE: Float = ROOM_SIZE / 2f - 2f
    }
}
