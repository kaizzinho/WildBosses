package com.kaizzinho.wildbosses.battle

import com.cobblemon.mod.common.api.battles.model.PokemonBattle
import com.cobblemon.mod.common.battles.BattleRegistry
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor
import com.kaizzinho.wildbosses.WildBosses
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import java.util.UUID

object BossBattleSessionManager {

    private data class Session(
        val battle: PokemonBattle,
        val bossEntityUuid: UUID,
        val playerUuid: UUID
    )

    private val activeSessions = mutableMapOf<UUID, Session>()

    fun track(bossEntityUuid: UUID, battle: PokemonBattle) {
        val playerUuid = battle.actors.filterIsInstance<PlayerBattleActor>()
            .firstOrNull()?.entity?.uuid ?: return
        if (activeSessions.containsKey(battle.battleId)) return

        activeSessions[battle.battleId] = Session(battle, bossEntityUuid, playerUuid)
        battle.onEndHandlers.add { endedBattle ->
            if (activeSessions.remove(endedBattle.battleId) == null) return@add
            clearBossTracking(bossEntityUuid)
            if (endedBattle.winners.isEmpty()) {
                BossBattleResultListener.recoverInterruptedBattle(bossEntityUuid)
            }
        }
    }

    fun register() {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            stopSessions { it.playerUuid == handler.player.uuid }
        }

        ServerLifecycleEvents.SERVER_STOPPING.register {
            stopSessions { true }
        }

        ServerLifecycleEvents.SERVER_STOPPED.register {
            activeSessions.clear()
            BossEnrageManager.clear()
            BossHealthBarManager.clear()
            StrayLootWatcher.clear()
            MegaEvolutionManager.clearPendingMegaTriggers()
            BattleTierScalingListener.clearPendingMessages()
            BossBattleResultListener.clearPendingAwards()
        }
    }

    private fun stopSessions(matches: (Session) -> Boolean) {
        for (session in activeSessions.values.toList().filter(matches)) {
            try {
                if (!session.battle.ended && BattleRegistry.getBattle(session.battle.battleId) != null) {
                    session.battle.stop()
                    WildBosses.logger.info(
                        "[WildBosses] Stopped interrupted Boss battle ${session.battle.battleId}"
                    )
                }
            } catch (e: Exception) {
                WildBosses.logger.warn(
                    "[WildBosses] Failed to stop interrupted Boss battle ${session.battle.battleId}", e
                )
            } finally {
                if (activeSessions.remove(session.battle.battleId) != null) {
                    clearBossTracking(session.bossEntityUuid)
                    BossBattleResultListener.recoverInterruptedBattle(session.bossEntityUuid)
                }
            }
        }
    }

    private fun clearBossTracking(bossEntityUuid: UUID) {
        BossEnrageManager.stopTracking(bossEntityUuid)
        BossHealthBarManager.end(bossEntityUuid)
        StrayLootWatcher.stopWatching(bossEntityUuid)
        MegaEvolutionManager.clearPendingMegaTrigger(bossEntityUuid)
    }
}
