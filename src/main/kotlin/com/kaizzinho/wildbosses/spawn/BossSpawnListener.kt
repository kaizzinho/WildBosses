package com.kaizzinho.wildbosses.spawn

import com.cobblemon.mod.common.api.events.CobblemonEvents
import com.cobblemon.mod.common.api.events.entity.SpawnEvent
import com.cobblemon.mod.common.api.pokemon.PokemonProperties
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.cobblemon.mod.common.api.spawning.spawner.PlayerSpawner
import com.cobblemon.mod.common.pokemon.Pokemon
import com.cobblemon.mod.common.pokemon.properties.UncatchableProperty
import com.kaizzinho.wildbosses.WildBosses
import com.kaizzinho.wildbosses.boss.BossEvolutionResolver
import com.kaizzinho.wildbosses.boss.BossMessageFormat
import com.kaizzinho.wildbosses.boss.BossPersistence
import com.kaizzinho.wildbosses.boss.BossRegistry
import com.kaizzinho.wildbosses.boss.BossSpawnCooldownData
import com.kaizzinho.wildbosses.boss.BossTier
import com.kaizzinho.wildbosses.config.WildBossesConfig
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import java.util.UUID
import kotlin.random.Random

object BossSpawnListener {

    private const val PENDING_PROMOTION_TIMEOUT_TICKS = 100L

    private data class PendingPromotion(
        val entityUuid: UUID,
        val targetPlayerUuid: UUID,
        val tier: BossTier,
        val queuedAtTick: Long,
        val spawnSource: String
    )

    private val pendingPromotions = linkedMapOf<UUID, PendingPromotion>()
    private val reservedPlayers = linkedSetOf<UUID>()
    private val alphaGetter by lazy {
        Pokemon::class.java.methods.firstOrNull { it.name == "isAlpha" && it.parameterCount == 0 }
    }
    private val spawnerGetter by lazy {
        SpawnEvent::class.java.methods.firstOrNull { it.name == "getSpawner" && it.parameterCount == 0 }
    }

    fun register() {
        ServerLifecycleEvents.SERVER_STOPPED.register {
            pendingPromotions.clear()
            reservedPlayers.clear()
        }

        CobblemonEvents.POKEMON_ENTITY_SPAWN.subscribe { event ->
            queueNaturalPromotion(event)
        }

        ServerEntityEvents.ENTITY_LOAD.register entityLoad@{ loadedEntity, world ->
            val entity = loadedEntity as? PokemonEntity ?: return@entityLoad
            val pending = pendingPromotions.remove(entity.uuid) ?: return@entityLoad
            reservedPlayers.remove(pending.targetPlayerUuid)

            if (entity.isRemoved || entity.tags.contains("wildbosses:is_boss")) return@entityLoad

            val targetPlayer = world.server.playerList.getPlayer(pending.targetPlayerUuid)
                ?: return@entityLoad

            val speciesLabels = entity.pokemon.species.labels
            if (speciesLabels.any { it in WildBossesConfig.data.excludedSpeciesLabels }) return@entityLoad

            val overworld = world.server.overworld()
            val currentTick = overworld.gameTime
            val cooldownData = BossSpawnCooldownData.get(overworld)
            if (cooldownData.isOnCooldown(targetPlayer.uuid, currentTick)) return@entityLoad

            WildBosses.logger.info(
                "[BossPersistence-DEBUG] NATURAL_PROMOTION_FINALIZED species=${entity.pokemon.species.name} " +
                    "uuid=${entity.uuid} tier=${pending.tier.name} source=${pending.spawnSource}"
            )

            applyBossPromotion(
                entity,
                pending.tier,
                targetPlayer,
                cooldownData,
                currentTick
            )
        }

        ServerTickEvents.END_SERVER_TICK.register cleanupTick@{ server ->
            if (pendingPromotions.isEmpty()) return@cleanupTick

            val currentTick = server.overworld().gameTime
            val stale = pendingPromotions.values.filter {
                currentTick - it.queuedAtTick >= PENDING_PROMOTION_TIMEOUT_TICKS
            }
            if (stale.isEmpty()) return@cleanupTick

            for (pending in stale) {
                pendingPromotions.remove(pending.entityUuid)
                reservedPlayers.remove(pending.targetPlayerUuid)
                WildBosses.logger.info(
                    "[BossPersistence-DEBUG] NATURAL_PROMOTION_EXPIRED uuid=${pending.entityUuid} " +
                        "tier=${pending.tier.name}"
                )
            }
        }
    }

    private fun queueNaturalPromotion(event: SpawnEvent<PokemonEntity>) {
        val entity = event.entity
        if (entity.tags.contains("wildbosses:is_boss")) return
        if (isAlphaPokemon(entity)) return

        val spawner = resolveSpawner(event)
        if (spawner != null && spawner !is PlayerSpawner) return
        if (pendingPromotions.containsKey(entity.uuid)) return
        if (Random.nextDouble() >= WildBossesConfig.data.bossSpawnChance) return

        val speciesLabels = entity.pokemon.species.labels
        if (speciesLabels.any { it in WildBossesConfig.data.excludedSpeciesLabels }) return

        val level = entity.level() as? ServerLevel ?: return
        val nearestPlayer = level.players().minByOrNull { it.distanceToSqr(entity) } ?: return
        if (nearestPlayer.uuid in reservedPlayers) return

        val overworld = level.server.overworld()
        val currentTick = overworld.gameTime
        val cooldownData = BossSpawnCooldownData.get(overworld)
        if (cooldownData.isOnCooldown(nearestPlayer.uuid, currentTick)) return

        val tier = BossTier.rollRandomTier()
        pendingPromotions[entity.uuid] = PendingPromotion(
            entityUuid = entity.uuid,
            targetPlayerUuid = nearestPlayer.uuid,
            tier = tier,
            queuedAtTick = currentTick,
            spawnSource = describeSpawner(spawner)
        )
        reservedPlayers += nearestPlayer.uuid

        WildBosses.logger.info(
            "[BossPersistence-DEBUG] NATURAL_PROMOTION_QUEUED species=${entity.pokemon.species.name} " +
                "uuid=${entity.uuid} tier=${tier.name} player=${nearestPlayer.name.string} source=${describeSpawner(spawner)}"
        )
    }


    private fun isAlphaPokemon(entity: PokemonEntity): Boolean {
        return runCatching {
            alphaGetter?.invoke(entity.pokemon) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun resolveSpawner(event: SpawnEvent<PokemonEntity>): Any? {
        return runCatching {
            spawnerGetter?.invoke(event)
        }.getOrNull()
    }

    private fun describeSpawner(spawner: Any?): String {
        if (spawner == null) return "legacy"

        val name = runCatching {
            spawner.javaClass.methods.firstOrNull {
                it.name == "getName" && it.parameterCount == 0
            }?.invoke(spawner)?.toString()
        }.getOrNull()

        return if (name.isNullOrBlank()) {
            spawner.javaClass.simpleName
        } else {
            "${spawner.javaClass.simpleName}:$name"
        }
    }

    private fun announceSpawn(entity: PokemonEntity, tier: BossTier, targetPlayer: ServerPlayer) {
        val mode = WildBossesConfig.data.bossSpawnMessageMode
        if (mode == "disabled") return

        val server = entity.server ?: return
        val level = entity.level() as? ServerLevel ?: return
        val dimension = dimensionName(level)
        val detail = if (mode == "coordinates") {
            val pos = entity.blockPosition()
            val positionText = "${pos.x} ${pos.y} ${pos.z}"
            val coordinates = Component.literal("${pos.x}, ${pos.y}, ${pos.z}")
                .withStyle { style ->
                    style.withColor(ChatFormatting.AQUA)
                        .withClickEvent(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, positionText))
                }
            BossMessageFormat.plainKey("wildbosses.message.spawned_at", coordinates, dimension)
        } else {
            BossMessageFormat.plainKey("wildbosses.message.spawned_near_dimension", targetPlayer.name.string, dimension)
        }
        val message = BossMessageFormat.build(
            BossMessageFormat.bossName(tier, entity.pokemon.species.name).append(detail)
        )
        val radius = WildBossesConfig.data.bossSpawnAlertRadius
        val recipients = when (WildBossesConfig.data.bossSpawnAlertRange) {
            "dimension" -> level.players()
            "blocks" -> level.players().filter { it.distanceToSqr(entity) <= radius.toDouble() * radius }
            "chunks" -> {
                val spawnChunk = entity.chunkPosition()
                level.players().filter { player ->
                    val playerChunk = player.chunkPosition()
                    kotlin.math.abs(playerChunk.x - spawnChunk.x) <= radius &&
                        kotlin.math.abs(playerChunk.z - spawnChunk.z) <= radius
                }
            }
            else -> server.playerList.players
        }
        recipients.forEach { it.sendSystemMessage(message) }
    }

    private fun dimensionName(level: ServerLevel): Component = when (level.dimension().location().toString()) {
        "minecraft:overworld" -> Component.translatable("wildbosses.dimension.overworld")
        "minecraft:the_nether" -> Component.translatable("wildbosses.dimension.nether")
        "minecraft:the_end" -> Component.translatable("wildbosses.dimension.end")
        else -> Component.literal(level.dimension().location().toString())
    }

    private fun applyBossStats(entity: PokemonEntity, tier: BossTier) {
        val properties = PokemonProperties()
        val tierConfig = WildBossesConfig.tier(tier.name)

        if (tierConfig.guaranteedPerfectIVs) {
            properties.minPerfectIVs = 6
        }

        if (Random.nextDouble() < tierConfig.shinyChance) {
            properties.shiny = true
        }

        properties.apply(entity.pokemon)
    }

    fun applyTierGlow(entity: PokemonEntity, tier: BossTier) {
        BossPersistence.applyTierGlow(entity, tier)
    }

    fun forcePromote(
        entity: PokemonEntity,
        tier: BossTier,
        targetPlayer: ServerPlayer,
        respectCooldown: Boolean = false
    ) {
        val server = entity.server ?: return
        val overworld = server.overworld()
        val currentTick = overworld.gameTime
        val cooldownData = BossSpawnCooldownData.get(overworld)

        if (respectCooldown && cooldownData.isOnCooldown(targetPlayer.uuid, currentTick)) {
            return
        }

        applyBossPromotion(entity, tier, targetPlayer, cooldownData, currentTick)
    }

    private fun applyBossPromotion(
        entity: PokemonEntity,
        tier: BossTier,
        targetPlayer: ServerPlayer,
        cooldownData: BossSpawnCooldownData,
        currentTick: Long
    ) {
        if (tier == BossTier.EPIC || tier == BossTier.LEGENDARY || tier == BossTier.MYTHIC) {
            val resolved = BossEvolutionResolver.resolveFinalForm(entity.pokemon.species, entity.pokemon.form)
            entity.pokemon.species = resolved.species
            entity.pokemon.form = resolved.form
            entity.pokemon.updateAspects()
        }

        applyBossStats(entity, tier)

        UncatchableProperty.uncatchable().apply(entity.pokemon)
        BossPersistence.restoreRuntimeState(entity, tier, currentTick)
        BossRegistry.register(entity, tier, currentTick)
        BossPersistence.requestCheckpoint(entity)
        announceSpawn(entity, tier, targetPlayer)

        cooldownData.startCooldown(targetPlayer.uuid, currentTick, WildBossesConfig.data.spawnCooldownTicks)
    }
}
