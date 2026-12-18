/*
 * This file is part of LiquidBounce (https://github.com/CCBlueX/LiquidBounce)
 *
 * Copyright (c) 2015 - 2025 CCBlueX
 *
 * LiquidBounce is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * LiquidBounce is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with LiquidBounce. If not, see <https://www.gnu.org/licenses/>.
 */

package net.ccbluex.liquidbounce.features.module.modules.bmw.grimvelocity.modes

import com.google.common.collect.Queues
import net.ccbluex.liquidbounce.bmw.PlacementManager
import net.ccbluex.liquidbounce.bmw.notifyAsMessage
import net.ccbluex.liquidbounce.config.types.NamedChoice
import net.ccbluex.liquidbounce.config.types.nesting.Choice
import net.ccbluex.liquidbounce.config.types.nesting.ChoiceConfigurable
import net.ccbluex.liquidbounce.config.types.nesting.ToggleableConfigurable
import net.ccbluex.liquidbounce.event.EventManager
import net.ccbluex.liquidbounce.event.events.*
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.event.tickHandler
import net.ccbluex.liquidbounce.features.module.modules.bmw.grimnoslow.food.GrimNoSlowFoodNoC0F
import net.ccbluex.liquidbounce.features.module.modules.bmw.grimvelocity.GrimVelocityMode
import net.ccbluex.liquidbounce.features.module.modules.bmw.grimvelocity.ModuleGrimVelocity
import net.ccbluex.liquidbounce.features.module.modules.combat.killaura.ModuleKillAura
import net.ccbluex.liquidbounce.features.module.modules.movement.ModuleFreeze
import net.ccbluex.liquidbounce.features.module.modules.world.scaffold.ModuleScaffold
import net.ccbluex.liquidbounce.render.drawBox
import net.ccbluex.liquidbounce.render.engine.type.Color4b
import net.ccbluex.liquidbounce.render.renderEnvironmentForWorld
import net.ccbluex.liquidbounce.render.withPositionRelativeToCamera
import net.ccbluex.liquidbounce.utils.aiming.RotationManager
import net.ccbluex.liquidbounce.utils.aiming.RotationTarget
import net.ccbluex.liquidbounce.utils.aiming.data.Rotation
import net.ccbluex.liquidbounce.utils.aiming.features.MovementCorrection
import net.ccbluex.liquidbounce.utils.aiming.features.processors.anglesmooth.impl.*
import net.ccbluex.liquidbounce.utils.aiming.utils.projectPointsOnBox
import net.ccbluex.liquidbounce.utils.client.handlePacket
import net.ccbluex.liquidbounce.utils.combat.shouldBeAttacked
import net.ccbluex.liquidbounce.utils.entity.boxedDistanceTo
import net.ccbluex.liquidbounce.utils.entity.getBoundingBoxAt
import net.ccbluex.liquidbounce.utils.entity.getNearestPoint
import net.ccbluex.liquidbounce.utils.entity.squaredBoxedDistanceTo
import net.ccbluex.liquidbounce.utils.kotlin.Priority
import net.ccbluex.liquidbounce.utils.math.copy
import net.ccbluex.liquidbounce.utils.math.sq
import net.ccbluex.liquidbounce.utils.movement.DirectionalInput
import net.ccbluex.liquidbounce.utils.render.WireframePlayer
import net.minecraft.entity.Entity
import net.minecraft.entity.LivingEntity
import net.minecraft.entity.TrackedPosition
import net.minecraft.network.packet.Packet
import net.minecraft.network.packet.s2c.common.CommonPingS2CPacket
import net.minecraft.network.packet.s2c.common.DisconnectS2CPacket
import net.minecraft.network.packet.s2c.play.*
import net.minecraft.util.Hand
import net.minecraft.util.hit.EntityHitResult
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box
import net.minecraft.util.math.Vec3d
import kotlin.math.sqrt

object GrimVelocityAttackReduce : GrimVelocityMode("AttackReduce") {

    private val attackCount by intRange("AttackCount", 5..5, 0..20)
    private val autoAttackCount by boolean("AutoAttackCount", true)

    private enum class AttackMode(override val choiceName: String) : NamedChoice {
        ONE_TIME("OneTime"),
        PER_TICK("PerTick")
    }

    private val attackMode by enumChoice("AttackMode", AttackMode.PER_TICK)
    private val attackTargetRange by float("AttackTargetRange", 3f, 0f..6f)

    object Alink : ToggleableConfigurable(
        this, "Alink", true
    ) {
        val inAir by boolean("AlinkInAir", true)
        val targetRange by floatRange("AlinkTargetRange", 2.5f..4f, 0f..20f)
        val maxDelay by int("AlinkMaxDelay", 3, 0..200, "ticks")

        object AutoRotate : ToggleableConfigurable(
            this, "AutoRotate", true
        ) {
            val rotationTime by int("RotationTime", 2, 0..20, "ticks")
            val angleSmooth = choices(GrimVelocityAttackReduce, "AngleSmooth", 0) {
                val linearAngleSmooth = LinearAngleSmooth(it)
                val interpolationAngleSmooth = InterpolationAngleSmooth(it)

                @Suppress("DEPRECATION")
                listOfNotNull(
                    linearAngleSmooth,
                    SigmoidAngleSmooth(it),
                    interpolationAngleSmooth,
                    AccelerationAngleSmooth(it),
                    MinaraiAngleSmooth(it, interpolationAngleSmooth)
                ).toTypedArray()
            }
            val notDuringKillAura by boolean("NotDuringKillAura", false)

            val canRotate: Boolean
                get() = enabled
                    && (!notDuringKillAura
                    || !ModuleKillAura.running
                    || ModuleKillAura.targetTracker.target == null)
        }

        init {
            tree(AutoRotate)
        }

        var ticks = -1
        var target: Entity? = null
        var targetPos: TrackedPosition? = null

        override fun onDisabled() {
            EventManager.callEvent(AlinkUpdateEvent(
                0, maxDelay, false
            ))
        }
    }

    private val jumpReset = tree(object : ToggleableConfigurable(
        GrimVelocityAttackReduce, "JumpReset", false
    ) {
        val onlyPressJumpKey by boolean("OnlyPressJumpKey", true)
        val chance by int("Chance", 100, 1..100, "%")
    })

    private val requireKillAura by boolean("RequireKillAura", true)
    private val debug by boolean("Debug", false)

    private val renderTargetMode = choices(
        "RenderTargetMode", Wireframe, arrayOf(
            Box, Model, Wireframe, None
        )
    )

    init {
        tree(Alink)
    }

    private var target: Entity? = null
    var attackQueue = 0
        private set
    private var receiveDamage = false
    private var releaseReason: String? = null
    private var velocity = 0.0
    private var jumpResetStep = JumpResetStep.NONE
    private val packets = Queues.newConcurrentLinkedQueue<Packet<*>>()

    override val shouldStopBacktrack: Boolean
        get() = Alink.ticks >= 0 || attackQueue > 0

    private val isInAir: Boolean
        get() = !player.isOnGround && !player.isInFluid && !player.isInsideWall

    private enum class JumpResetStep {
        NONE,
        SHOULD_JUMP,
        JUMP,
        NO_JUMP
    }

    override fun disable() {
        reset()
        jumpResetStep = JumpResetStep.NONE
        EventManager.callEvent(
            AlinkUpdateEvent(
                0, Alink.maxDelay, false
            )
        )
    }

    private fun reset() {
        target = null
        attackQueue = 0
        receiveDamage = false
        releaseReason = null
        velocity = 0.0
        packets.clear()
        Alink.target = null
        Alink.targetPos = null
        Alink.ticks = -1
    }

    private fun log(content: String) {
        if (debug) notifyAsMessage(ModuleGrimVelocity, content)
    }

    private fun rotate(target: Entity, targetPos: Vec3d) {
        val box = target.getBoundingBoxAt(targetPos)
        val points = mutableListOf<Vec3d>().apply {
            projectPointsOnBox(player.eyePos, box) { point ->
                add(point)
            }
        }
        val bestPoint = points.minByOrNull { it.squaredDistanceTo(player.eyePos) }
            ?: getNearestPoint(player.eyePos, box)
        val rotation = Rotation.lookingAt(bestPoint, player.eyePos)

        RotationManager.setRotationTarget(
            plan = RotationTarget(
                rotation = rotation,
                processors = listOf(Alink.AutoRotate.angleSmooth.activeChoice),
                ticksUntilReset = Alink.AutoRotate.rotationTime,
                resetThreshold = 2f,
                considerInventory = false,
                movementCorrection = MovementCorrection.STRICT
            ),
            priority = Priority.IMPORTANT_FOR_USER_SAFETY,
            provider = ModuleGrimVelocity
        )
    }

    private fun findTarget() {
        target = (mc.crosshairTarget as? EntityHitResult)?.entity
            ?.takeIf {
                !it.isRemoved
                    && it.shouldBeAttacked()
                    && it.boxedDistanceTo(player) <= if (Alink.enabled) {
                        Alink.targetRange.start
                    } else {
                        attackTargetRange
                    }
            }

        if (Alink.ticks == -1) Alink.target = target

        if (target != null || !Alink.enabled) return

        var targetAround = world.entities.filter { entity ->
            entity is LivingEntity
                && entity != player
                && !entity.isRemoved
                && entity.shouldBeAttacked()
                && entity.boxedDistanceTo(player) <= Alink.targetRange.endInclusive
                && entity.id != Alink.target?.id
        }.minByOrNull { entity -> entity.distanceTo(player) }

        var targetPos = targetAround?.pos

        if (Alink.target != null
            && Alink.targetPos != null
            && (targetPos == null
                || Alink.target!!.getBoundingBoxAt(Alink.targetPos!!.pos).squaredBoxedDistanceTo(player.eyePos)
                <= targetAround!!.getBoundingBoxAt(targetPos).squaredBoxedDistanceTo(player.eyePos))
        ) {
            targetPos = Alink.targetPos!!.pos
            targetAround = Alink.target
        }

        if (targetAround == null || targetPos == null) return

        if (targetAround.getBoundingBoxAt(targetPos)
                .squaredBoxedDistanceTo(player.eyePos) <= Alink.targetRange.start.sq()
            && Alink.AutoRotate.canRotate
        ) {
            rotate(targetAround, targetPos)
            if (Alink.ticks >= 0) {
                target = targetAround
            }
        }

        if (Alink.ticks == -1) Alink.target = targetAround
    }

    private fun getCurrentAttackCount(): Int {
        if (!autoAttackCount) return attackCount.random()

        if (attackMode == AttackMode.PER_TICK) {
            return if (velocity < 1000.0) 0 else 5
        }

        return when {
            velocity < 1000.0 -> 0
            velocity < 2000.0 -> 3
            velocity < 10000.0 -> 4
            else -> 5
        }
    }

    @Suppress("unused")
    private val packetEventHandler = handler<PacketEvent> { event ->
        val packet = event.packet

        if (Alink.ticks >= 0) {
            when (packet) {
                is DisconnectS2CPacket,
                is PlayerRespawnS2CPacket,
                is GameJoinS2CPacket -> {
                    reset()
                }

                is PlayerPositionLookS2CPacket -> {
                    releaseReason = "flag"
                }

                is EntityS2CPacket -> {
                    event.cancelEvent()
                    packets.add(packet)
                    if (Alink.targetPos != null && packet.getEntity(world) == Alink.target) {
                        Alink.targetPos!!.pos =Alink. targetPos!!.withDelta(
                            packet.deltaX.toLong(),
                            packet.deltaY.toLong(),
                            packet.deltaZ.toLong()
                        )
                    }
                }

                is EntityPositionS2CPacket -> {
                    event.cancelEvent()
                    packets.add(packet)
                    if (Alink.targetPos != null && packet.entityId == Alink.target?.id) {
                        Alink.targetPos!!.pos = packet.change.position.copy()
                    }
                }

                is EntityPositionSyncS2CPacket -> {
                    event.cancelEvent()
                    packets.add(packet)
                    if (Alink.targetPos != null && packet.id == Alink.target?.id) {
                        Alink.targetPos!!.pos = packet.values.position()
                    }
                }

                is EntityVelocityUpdateS2CPacket,
                is CommonPingS2CPacket -> {
                    event.cancelEvent()
                    packets.add(packet)
                }
            }

            return@handler
        }

        if (pause) return@handler

        if (packet is EntityDamageS2CPacket && packet.entityId == player.id) {
            receiveDamage = true
        }

        if (packet is EntityVelocityUpdateS2CPacket && packet.entityId == player.id && receiveDamage) {
            receiveDamage = false

            if (ModuleFreeze.running
                || ModuleScaffold.running
                || !(!requireKillAura || ModuleKillAura.running)
                || GrimNoSlowFoodNoC0F.working
                || PlacementManager.working
            ) return@handler

            if (attackQueue > 0) {
                reset()
            }

            velocity = sqrt((packet.velocityX.sq() + packet.velocityY.sq()).toDouble())

            val currentAttackCount = getCurrentAttackCount()
            if (currentAttackCount == 0) return@handler

            findTarget()
            if (Alink.enabled && Alink.target == null && !(Alink.inAir && isInAir)) return@handler

            if (!player.isSprinting
                || (Alink.enabled && (target == null || (Alink.inAir && isInAir)))
            ) {
                if (!player.isSprinting) {
                    log("Alink... (not sprinting)")
                } else {
                    log("Alink...")
                }
                if (Alink.target != null) {
                    Alink.targetPos = TrackedPosition().apply { pos = Alink.target!!.pos }
                }
                Alink.ticks = Alink.maxDelay
                event.cancelEvent()
                packets.add(packet)
            } else {
                val shouldJump = (1..100).random() <= jumpReset.chance
                if (shouldJump && !jumpReset.onlyPressJumpKey) {
                    jumpResetStep = JumpResetStep.JUMP
                }

                if (target != null) {
                    attackQueue = currentAttackCount
                    log("Attack count: $attackQueue")
                }
            }
        }
    }

    @Suppress("unused")
    private val tickHandler = tickHandler {
        if (Alink.ticks > 0) Alink.ticks--

        EventManager.callEvent(
            AlinkUpdateEvent(
                if (Alink.ticks == -1) 0 else (Alink.maxDelay - Alink.ticks),
                Alink.maxDelay,
                Alink.enabled
            )
        )

        if (attackQueue > 0) {
            if (target == null || target !in world.entities) {
                reset()
                return@tickHandler
            }

            when (attackMode) {
                AttackMode.ONE_TIME -> {
                    if (!player.isSprinting) {
                        log("Not sprinting")
                        reset()
                        return@tickHandler
                    }

                    for (i in 1..attackQueue) {
                        if (target !in world.entities) break

                        player.isSprinting = false
                        interaction.attackEntity(player, target!!)
                        player.swingHand(Hand.MAIN_HAND)
                        player.setVelocity(
                            player.velocity.x * 0.6,
                            player.velocity.y,
                            player.velocity.z * 0.6
                        )
                    }

                    reset()
                }

                AttackMode.PER_TICK -> {
                    if (target!!.boxedDistanceTo(player) > attackTargetRange) {
                        log("Unable to attack")
                        attackQueue--
                        if (attackQueue == 0) {
                            reset()
                        }
                        return@tickHandler
                    }

                    if (!player.isSprinting) {
                        log("Not sprinting")
                        attackQueue--
                        if (attackQueue == 0) {
                            reset()
                        }
                        return@tickHandler
                    }

                    if (Alink.AutoRotate.canRotate) {
                        rotate(target!!, target!!.pos)
                    }

                    player.isSprinting = false
                    interaction.attackEntity(player, target!!)
                    player.swingHand(Hand.MAIN_HAND)
                    player.setVelocity(
                        player.velocity.x * 0.6,
                        player.velocity.y,
                        player.velocity.z * 0.6
                    )

                    attackQueue--
                    if (attackQueue == 0) {
                        reset()
                    }
                }
            }
        }
    }

    @Suppress("unused")
    private val tickPacketProcessEventHandler = handler<TickPacketProcessEvent> {
        if (releaseReason != null) {
            packets.removeIf {
                handlePacket(it)
                true
            }

            if (releaseReason!!.isEmpty()) {
                log("Finish alink")
            } else {
                log("Finish alink ($releaseReason)")
            }

            if (attackQueue == 0) {
                reset()
            } else {
                log("Attack count: $attackQueue")
            }

            Alink.ticks = -1
            Alink.target = null
            Alink.targetPos = null
            releaseReason = null

            if (jumpResetStep == JumpResetStep.SHOULD_JUMP) {
                jumpResetStep = if (jumpReset.onlyPressJumpKey) {
                    JumpResetStep.NONE
                } else {
                    JumpResetStep.JUMP
                }
            } else if (jumpResetStep == JumpResetStep.NO_JUMP) {
                jumpResetStep = JumpResetStep.NONE
            }
        }
    }

    @Suppress("unused")
    private val movementInputEventHandler = handler<MovementInputEvent> { event ->
        if (attackQueue > 0) {
            event.directionalInput = DirectionalInput(
                forwards = true,
                backwards = false,
                left = false,
                right = false
            )
        }

        if (Alink.ticks >= 0 && releaseReason == null) {
            findTarget()
            var attack = false

            if (Alink.ticks == 0) {
                releaseReason = "max delay"
                if (target != null) {
                    attack = true
                }

            } else if (player.abilities.flying) {
                releaseReason = "spectator"

            } else if (Alink.target !in world.entities && !isInAir) {
                releaseReason = "no target"

            } else if (Alink.targetPos != null
                && player.pos.distanceTo(Alink.targetPos!!.pos) > Alink.targetRange.endInclusive
                && !isInAir
            ) {
                releaseReason = "out of range"

            } else if (target != null && (!Alink.inAir || !isInAir)) {
                releaseReason = ""
                attack = true
            }

            if (attack) {
                attackQueue = getCurrentAttackCount()
                event.directionalInput = DirectionalInput(
                    forwards = true,
                    backwards = false,
                    left = false,
                    right = false
                )
            }
        }

        if (releaseReason != null && jumpReset.enabled) {
            val shouldJump = (1..100).random() <= jumpReset.chance
            if (shouldJump) {
                jumpResetStep = JumpResetStep.SHOULD_JUMP
                event.jump = false
            } else {
                jumpResetStep = JumpResetStep.NO_JUMP
            }
        }

        if (jumpResetStep == JumpResetStep.JUMP) {
            event.jump = true
            jumpResetStep = JumpResetStep.NONE
        }
    }

    @Suppress("unused")
    private val playerVelocityStrafeHandler = handler<PlayerVelocityStrafe> {
        if (jumpResetStep == JumpResetStep.JUMP) {
            player.isSprinting = true
        }
    }

    private sealed class RenderChoice(name: String) : Choice(name) {
        final override val parent: ChoiceConfigurable<*>
            get() = renderTargetMode

        protected fun getEntityPosition(): Pair<Entity, Vec3d>? {
            if (Alink.ticks == -1) return null
            val entity = Alink.target ?: return null
            val pos = Alink.targetPos?.pos ?: return null
            return entity to pos
        }
    }

    private object Box : RenderChoice("Box") {
        private val color by color("Color", Color4b(36, 32, 147, 87))

        @Suppress("unused")
        private val renderHandler = handler<WorldRenderEvent> { event ->
            val (entity, pos) = getEntityPosition() ?: return@handler

            val dimensions = entity.getDimensions(entity.pose)
            val d = dimensions.width.toDouble() / 2.0

            val box = Box(-d, 0.0, -d, d, dimensions.height.toDouble(), d).expand(0.05)

            renderEnvironmentForWorld(event.matrixStack) {
                withPositionRelativeToCamera(pos) {
                    drawBox(box, color)
                }
            }
        }
    }

    private object Model : RenderChoice("Model") {
        private val lightAmount by float("LightAmount", 0.3f, 0.01f..1f)

        @Suppress("unused")
        private val renderHandler = handler<WorldRenderEvent> { event ->
            val (entity, pos) = getEntityPosition() ?: return@handler

            val light = world.getLightLevel(BlockPos.ORIGIN)
            val reducedLight = (light * lightAmount.toDouble()).toInt()

            renderEnvironmentForWorld(event.matrixStack) {
                withPositionRelativeToCamera(pos) {
                    mc.entityRenderDispatcher.render(
                        entity,
                        0.0,
                        0.0,
                        0.0,
                        1f,
                        event.matrixStack,
                        mc.bufferBuilders.entityVertexConsumers,
                        reducedLight
                    )
                }
            }
        }
    }

    private object Wireframe : RenderChoice("Wireframe") {
        private val color by color("Color", Color4b(255, 255, 255, 100))
        private val outlineColor by color("OutlineColor", Color4b(255, 255, 255, 255))

        @Suppress("unused")
        private val renderHandler = handler<WorldRenderEvent> {
            val (entity, pos) = getEntityPosition() ?: return@handler

            val wireframePlayer = WireframePlayer(pos, entity.yaw, entity.pitch)
            wireframePlayer.render(it, color, outlineColor)
        }
    }

    private object None : RenderChoice("None")

}
