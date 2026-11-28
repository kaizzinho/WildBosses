package com.kaizzinho.wildbosses.battle

import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.kaizzinho.wildbosses.boss.BossTier
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.BossEvent
import java.util.UUID

object BossHealthBarManager {

    private const val ENABLED = false

    private const val UPDATE_INTERVAL_TICKS = 2L

    private data class ActiveBar(val bar: ServerBossEvent, val bossEntityUuid: UUID)

    private val activeBars = mutableMapOf<UUID, ActiveBar>()
    private var tickCounter = 0L

    private fun barColorFor(tier: BossTier): BossEvent.BossBarColor = when (tier) {
        BossTier.UNCOMMON -> BossEvent.BossBarColor.GREEN
        BossTier.RARE -> BossEvent.BossBarColor.BLUE
        BossTier.EPIC -> BossEvent.BossBarColor.PURPLE
        BossTier.LEGENDARY -> BossEvent.BossBarColor.YELLOW
        BossTier.MYTHIC -> BossEvent.BossBarColor.PINK
    }

    private fun barName(tier: BossTier, speciesName: String, level: Int): Component {
        val tierLabel = tier.name.lowercase().replaceFirstChar { it.uppercase() }
        return Component.literal("$tierLabel Boss $speciesName Lv $level")
            .withStyle(tier.color, ChatFormatting.ITALIC, ChatFormatting.BOLD)
    }

    fun start(bossEntity: PokemonEntity, player: ServerPlayer, tier: BossTier, level: Int) {
        if (!ENABLED) return

        activeBars[bossEntity.uuid]?.let { end(bossEntity.uuid) }

        val bar = ServerBossEvent(
            barName(tier, bossEntity.pokemon.species.name, level),
            barColorFor(tier),
            BossEvent.BossBarOverlay.PROGRESS
        )
        bar.addPlayer(player)

        val hpRatio = (bossEntity.pokemon.currentHealth / bossEntity.pokemon.maxHealth.toFloat()).coerceIn(0f, 1f)
        bar.setProgress(hpRatio)

        activeBars[bossEntity.uuid] = ActiveBar(bar, bossEntity.uuid)
    }

    fun end(bossEntityUuid: UUID) {
        if (!ENABLED) return
        activeBars.remove(bossEntityUuid)?.bar?.removeAllPlayers()
    }

    fun clear() {
        activeBars.values.forEach { it.bar.removeAllPlayers() }
        activeBars.clear()
        tickCounter = 0L
    }

    fun register() {
        if (!ENABLED) return

        ServerTickEvents.END_SERVER_TICK.register { server ->
            tickCounter++
            if (tickCounter % UPDATE_INTERVAL_TICKS != 0L) return@register
            if (activeBars.isEmpty()) return@register

            for ((bossUuid, active) in activeBars) {
                val entity = findEntity(server, bossUuid) ?: continue
                val hpRatio = (entity.pokemon.currentHealth / entity.pokemon.maxHealth.toFloat()).coerceIn(0f, 1f)
                active.bar.setProgress(hpRatio)
            }
        }
    }

    private fun findEntity(server: MinecraftServer, uuid: UUID): PokemonEntity? {
        for (level in server.allLevels) {
            val entity = level.getEntity(uuid)
            if (entity is PokemonEntity) return entity
        }
        return null
    }
}
