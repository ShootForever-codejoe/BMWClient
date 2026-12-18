/*
 * This file is part of LiquidBounce (https://github.com/CCBlueX/LiquidBounce)
 *
 * Copyright (c) 2015 - 2026 CCBlueX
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

package net.ccbluex.liquidbounce.features.module.modules.bmw.grimnoslow.food

import com.google.common.collect.Queues
import net.ccbluex.liquidbounce.bmw.getOppositeHand
import net.ccbluex.liquidbounce.config.types.nesting.Choice
import net.ccbluex.liquidbounce.config.types.nesting.ChoiceConfigurable
import net.ccbluex.liquidbounce.event.events.PacketEvent
import net.ccbluex.liquidbounce.event.events.PlayerUseMultiplier
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.event.tickHandler
import net.ccbluex.liquidbounce.features.module.modules.bmw.grimvelocity.modes.GrimVelocityAttackReduce
import net.ccbluex.liquidbounce.features.module.modules.world.scaffold.ModuleScaffold
import net.ccbluex.liquidbounce.utils.client.handlePacket
import net.minecraft.item.ItemStack
import net.minecraft.item.consume.UseAction
import net.minecraft.network.packet.Packet
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket
import net.minecraft.network.packet.s2c.common.CommonPingS2CPacket
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket
import net.minecraft.util.Hand
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Direction

internal class GrimNoSlowFoodNoC0F(
    override val parent: ChoiceConfigurable<*>,
    val useActions: Array<UseAction>
) : Choice("NoC0F") {

    private var step = Step.NONE
    private var packets = Queues.newConcurrentLinkedQueue<Packet<*>>()
    private var useHand: Hand? = null
    private var waitTicks = 0
    private var pendingInteract = false
    private var eatingTicks = 0
    private var itemUseTimeLeft = 0
    private var resetTicks = 0

    companion object {
        val working: Boolean
            get() = GrimNoSlowFood.running
                && GrimNoSlowFood.modes.activeChoice is GrimNoSlowFoodNoC0F
                && (GrimNoSlowFood.modes.activeChoice as GrimNoSlowFoodNoC0F).step != Step.NONE
    }

    override fun disable() {
        packets.clear()
        clear()
    }

    enum class Step {
        NONE,
        CANCEL_C0F,
        SWAP_HANDS,
        EATING,
        RESET
    }

    private fun clear() {
        step = Step.NONE
        useHand = null
        waitTicks = 0
        pendingInteract = false
        eatingTicks = 0
        itemUseTimeLeft = 0
        resetTicks = 0
    }

    private fun isUsable(stack: ItemStack) = stack.useAction in arrayOf(
        UseAction.EAT,
        UseAction.DRINK,
        UseAction.BOW,
        UseAction.SPEAR,
        UseAction.CROSSBOW
    )

    fun release() {
        if (step == Step.RESET) return

        mc.options.useKey.isPressed = false
        packets.removeIf {
            handlePacket(it)
            true
        }
        network.sendPacket(
            PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                BlockPos.ORIGIN,
                Direction.DOWN
            )
        )
        clear()
        step = Step.RESET
        resetTicks = 5
    }

    @Suppress("unused")
    private val tickHandler = tickHandler {
        if (resetTicks > 0) {
            resetTicks--
            if (resetTicks == 0) {
                step = Step.NONE
            }
        }

        if (step != Step.NONE && ModuleScaffold.enabled) {
            release()
            return@tickHandler
        }

        if (step == Step.CANCEL_C0F || step == Step.SWAP_HANDS) {
            waitTicks++
            if (waitTicks > 5) {
                release()
                return@tickHandler
            }
        }

        if (step == Step.EATING) {
            if (pendingInteract) {
                interaction.interactItem(player, getOppositeHand(useHand ?: player.activeHand ?: Hand.MAIN_HAND))
                pendingInteract = false
            }

            if (player.isUsingItem) {
                eatingTicks = 0
                if (itemUseTimeLeft in (player.itemUseTimeLeft / 2)..player.itemUseTimeLeft) {
                    release()
                    return@tickHandler
                } else {
                    itemUseTimeLeft = player.itemUseTimeLeft
                }
            } else {
                eatingTicks++
                if (eatingTicks > 5) {
                    release()
                    return@tickHandler
                }
            }

            if (!mc.options.useKey.isPressed) {
                release()
            }
        }
    }

    @Suppress("unused")
    private val playerUseMultiplierHandler = handler<PlayerUseMultiplier> { event ->
        if (player.activeItem.useAction !in useActions
            || player.activeHand == null
            || player.itemUseTimeLeft <= 0
            || GrimVelocityAttackReduce.Alink.ticks > 0
        ) {
            return@handler
        }

        val oppositeHand = getOppositeHand(player.activeHand!!)
        val oppositeStack = player.getStackInHand(oppositeHand)

        if (isUsable(oppositeStack)) {
            return@handler
        }

        if (step != Step.EATING) {
            mc.options.useKey.isPressed = false
        }

        if ((step == Step.NONE || step == Step.RESET) && mc.currentScreen == null) {
            step = Step.CANCEL_C0F
            useHand = player.activeHand
            waitTicks = 0
            pendingInteract = false
            eatingTicks = 0
        } else if (step == Step.EATING) {
            player.isSprinting = true
            event.forward = 1f
            event.sideways = 1f
        }
    }

    @Suppress("unused")
    private val packetHandler = handler<PacketEvent> { event ->
        val packet = event.packet

        if (step != Step.NONE && step != Step.RESET) {
            if (packet is CommonPingS2CPacket) {
                event.cancelEvent()
                packets.add(packet)
                if (step == Step.CANCEL_C0F) {
                    step = Step.SWAP_HANDS
                    waitTicks = 0
                    mc.send {
                        network.sendPacket(
                            PlayerActionC2SPacket(
                                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                                BlockPos.ORIGIN,
                                Direction.DOWN
                            )
                        )
                    }
                }
            }

            if (packet is EntityVelocityUpdateS2CPacket && packet.entityId == player.id) {
                packets.add(packet)
                event.cancelEvent()
            }

            if (packet is PlayerPositionLookS2CPacket) {
                release()
            }

            if (packet is PlayerInteractEntityC2SPacket) {
                event.cancelEvent()
            }
        }

        if (step == Step.SWAP_HANDS) {
            if (packet is ScreenHandlerSlotUpdateS2CPacket) {
                mc.options.useKey.isPressed = true
                step = Step.EATING
                waitTicks = 0
                pendingInteract = true
                eatingTicks = 0
            }
        }

        if (step == Step.EATING) {
            if (packet is PlayerActionC2SPacket
                && packet.action == PlayerActionC2SPacket.Action.RELEASE_USE_ITEM
            ) {
                release()
            }
        }

        if (step == Step.RESET) {
            if (packet is ScreenHandlerSlotUpdateS2CPacket) {
                step = Step.NONE
                resetTicks = 0
            }
        }
    }

}
