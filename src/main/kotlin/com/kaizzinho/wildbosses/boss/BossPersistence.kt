package com.kaizzinho.wildbosses.boss

import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.kaizzinho.wildbosses.WildBosses
import com.kaizzinho.wildbosses.config.WildBossesConfig
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import java.util.UUID

object BossPersistence {

    private const val SPAWN_TICK_TAG_PREFIX = "wildbosses:spawned_at_"
    private const val CHECKPOINT_RETRY_LIMIT = 40
    private val pendingCheckpoints = linkedMapOf<UUID, PendingCheckpoint>()
    private val pendingClientResyncs = linkedMapOf<UUID, PendingClientResync>()

    private data class PendingCheckpoint(
        val entityUuid: UUID,
        val level: ServerLevel,
        val entityRef: PokemonEntity,
        var attempts: Int = 0
    )

    private data class PendingClientResync(
        val entityUuid: UUID,
        val level: ServerLevel,
        val tier: BossTier,
        val spawnedAtTick: Long
    )

    fun register() {
        WildBosses.logger.warn("[WildBosses-PERSISTENCE-PROBE] BossPersistence.register build=${WildBosses.PERSISTENCE_PROBE_BUILD}")

        ServerLifecycleEvents.SERVER_STOPPED.register {
            pendingCheckpoints.clear()
            pendingClientResyncs.clear()
            BossRegistry.clear()
        }

        ServerTickEvents.END_SERVER_TICK.register checkpointTick@{ _ ->
            if (
                pendingCheckpoints.isEmpty() &&
                pendingClientResyncs.isEmpty()
            ) return@checkpointTick

            val resyncs = pendingClientResyncs.values.toList()
            pendingClientResyncs.clear()
            for (resync in resyncs) {
                val entity = resync.level.getEntity(resync.entityUuid) as? PokemonEntity ?: continue
                if (entity.isRemoved) continue

                restoreRuntimeState(entity, resync.tier, resync.spawnedAtTick)
                entity.entityData.set(PokemonEntity.LABEL_LEVEL, -1, true)
                entity.setGlowingTag(false)
                entity.setGlowingTag(WildBossesConfig.data.enableBossGlow)

                logState("POST_TRACKING_RESYNC", entity, "tier=${resync.tier.name}")
            }

            val pending = pendingCheckpoints.values.toList()

            for (checkpoint in pending) {
                val entity = checkpoint.level.getEntity(checkpoint.entityUuid) as? PokemonEntity

                if (entity == null) {
                    if (!checkpoint.entityRef.isRemoved && checkpoint.attempts < CHECKPOINT_RETRY_LIMIT) {
                        checkpoint.attempts++
                        if (checkpoint.attempts == 1 || checkpoint.attempts % 10 == 0) {
                            WildBosses.logger.info(
                                "[BossPersistence-DEBUG] CHECKPOINT_RETRY uuid=${checkpoint.entityUuid} " +
                                    "attempt=${checkpoint.attempts} registry=${BossRegistry.isBoss(checkpoint.entityUuid)}"
                            )
                        }
                        continue
                    }

                    pendingCheckpoints.remove(checkpoint.entityUuid)
                    WildBosses.logger.warn(
                        "[BossPersistence-DEBUG] CHECKPOINT_GAVE_UP uuid=${checkpoint.entityUuid} " +
                            "attempts=${checkpoint.attempts} removed=${checkpoint.entityRef.isRemoved} " +
                            "registry=${BossRegistry.isBoss(checkpoint.entityUuid)}"
                    )
                    continue
                }

                if (entity.isRemoved || !isBossState(entity)) {
                    pendingCheckpoints.remove(checkpoint.entityUuid)
                    WildBosses.logger.info(
                        "[BossPersistence-DEBUG] CHECKPOINT_SKIP uuid=${checkpoint.entityUuid} " +
                            "entityPresent=true removed=${entity.isRemoved} " +
                            "bossTag=${entity.tags.contains("wildbosses:is_boss")} registry=${BossRegistry.isBoss(checkpoint.entityUuid)}"
                    )
                    continue
                }

                pendingCheckpoints.remove(checkpoint.entityUuid)
                entity.setPersistenceRequired()
                markChunkDirty(checkpoint.level, entity.blockPosition())
                logState("CHECKPOINT_READY", entity, "attempts=${checkpoint.attempts}")
            }
        }
    }

    fun mark(entity: PokemonEntity, spawnedAtTick: Long) {
        entity.setPersistenceRequired()
        entity.tags.removeIf { it.startsWith(SPAWN_TICK_TAG_PREFIX) }
        entity.tags.add("$SPAWN_TICK_TAG_PREFIX$spawnedAtTick")
    }

    fun restoreRuntimeState(entity: PokemonEntity, tier: BossTier, spawnedAtTick: Long) {
        mark(entity, spawnedAtTick)

        entity.tags.add("wildbosses:is_boss")
        entity.tags.removeIf { it.startsWith("wildbosses:tier_") }
        entity.tags.add("wildbosses:tier_${tier.name}")

        // tags and team keep boss state without custom synced ids
        entity.entityData.set(PokemonEntity.LABEL_LEVEL, -1)

        applyTierGlow(entity, tier)
    }

    fun applyTierGlow(entity: PokemonEntity, tier: BossTier) {
        val scoreboard = entity.server?.scoreboard
        val enabled = WildBossesConfig.data.enableBossGlow
        if (scoreboard != null) {
            val prefix = if (enabled) "wildbosses_" else "wildbosses_noglow_"
            val teamName = "$prefix${tier.name.lowercase()}"
            val team = scoreboard.getPlayerTeam(teamName) ?: scoreboard.addPlayerTeam(teamName)
            team.setColor(tier.color)
            scoreboard.addPlayerToTeam(entity.scoreboardName, team)
        }
        entity.setGlowingTag(enabled)
    }

    fun refreshActiveGlow() {
        for (instance in BossRegistry.allBosses()) {
            val entity = instance.lastKnownLevel?.getEntity(instance.entityUuid) as? PokemonEntity ?: continue
            if (!entity.isRemoved) applyTierGlow(entity, instance.tier)
        }
    }

    fun requestCheckpoint(entity: PokemonEntity) {
        val level = entity.level() as? ServerLevel ?: return
        entity.setPersistenceRequired()
        markChunkDirty(level, entity.blockPosition())
        pendingCheckpoints[entity.uuid] = PendingCheckpoint(entity.uuid, level, entity)
        WildBosses.logger.warn(
            "[WildBosses-PERSISTENCE-PROBE] CHECKPOINT_REQUESTED build=${WildBosses.PERSISTENCE_PROBE_BUILD} " +
                "species=${entity.pokemon.species.name} uuid=${entity.uuid}"
        )
        logState("CHECKPOINT_REQUESTED", entity)
    }

    fun markChunkDirty(level: ServerLevel, position: BlockPos) {
        if (level.hasChunkAt(position)) {
            level.getChunkAt(position).setUnsaved(true)
        }
    }

    fun requestClientResync(entity: PokemonEntity, tier: BossTier, spawnedAtTick: Long) {
        val level = entity.level() as? ServerLevel ?: return
        pendingClientResyncs[entity.uuid] = PendingClientResync(entity.uuid, level, tier, spawnedAtTick)
        logState("TRACKING_RESYNC_QUEUED", entity, "tier=${tier.name}")
    }

    fun readSpawnedAtTick(entity: PokemonEntity): Long? =
        entity.tags.firstOrNull { it.startsWith(SPAWN_TICK_TAG_PREFIX) }
            ?.removePrefix(SPAWN_TICK_TAG_PREFIX)
            ?.toLongOrNull()

    fun probeState(phase: String, entity: PokemonEntity, extra: String = "") {
        val labelLevel = runCatching { entity.entityData.get(PokemonEntity.LABEL_LEVEL) }.getOrNull()
        val tierTag = entity.tags.firstOrNull { it.startsWith("wildbosses:tier_") }
        val teamName = entity.team?.name ?: "<none>"
        val suffix = if (extra.isBlank()) "" else " $extra"
        WildBosses.logger.warn(
            "[WildBosses-PERSISTENCE-PROBE] $phase build=${WildBosses.PERSISTENCE_PROBE_BUILD} " +
                "species=${entity.pokemon.species.name} entityUuid=${entity.uuid} pokemonUuid=${entity.pokemon.uuid} " +
                "registry=${BossRegistry.isBoss(entity.uuid)} bossTag=${entity.tags.contains("wildbosses:is_boss")} " +
                "tierTag=$tierTag pokemonLevel=${entity.pokemon.level} labelLevel=$labelLevel team=$teamName " +
                "glowing=${entity.isCurrentlyGlowing()} persistenceRequired=${entity.isPersistenceRequired()} " +
                "removed=${entity.isRemoved}$suffix"
        )
    }

    fun logState(phase: String, entity: PokemonEntity, extra: String = "") {
        val labelLevel = runCatching { entity.entityData.get(PokemonEntity.LABEL_LEVEL) }.getOrNull()
        val tierTag = entity.tags.firstOrNull { it.startsWith("wildbosses:tier_") }
        val spawnTag = entity.tags.firstOrNull { it.startsWith(SPAWN_TICK_TAG_PREFIX) }
        val teamName = entity.team?.name ?: "<none>"
        val suffix = if (extra.isBlank()) "" else " $extra"

        WildBosses.logger.info(
            "[BossPersistence-DEBUG] $phase species=${entity.pokemon.species.name} " +
                "entityUuid=${entity.uuid} pokemonUuid=${entity.pokemon.uuid} " +
                "registry=${BossRegistry.isBoss(entity.uuid)} bossTag=${entity.tags.contains("wildbosses:is_boss")} " +
                "tierTag=$tierTag spawnTag=$spawnTag team=$teamName pokemonLevel=${entity.pokemon.level} " +
                "labelLevel=$labelLevel glowing=${entity.isCurrentlyGlowing()} " +
                "persistenceRequired=${entity.isPersistenceRequired()} removed=${entity.isRemoved} " +
                "dimension=${(entity.level() as? ServerLevel)?.dimension()?.location()} pos=${entity.blockPosition()}$suffix"
        )
    }

    private fun isBossState(entity: PokemonEntity): Boolean =
        entity.tags.contains("wildbosses:is_boss") ||
            BossRegistry.isBoss(entity.uuid) ||
            entity.team?.name?.startsWith("wildbosses_") == true

}
