package com.perry.nametagapi;

import com.perry.nametagapi.impl.NameTagRegistry;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class NameTagAPI implements ModInitializer {
    public static final String MOD_ID = "nametagapi";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(NameTagRegistry::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> NameTagRegistry.clearAll());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            // 重生会复用连接，排队前先固定本次断开所对应的玩家实例。
            var player = handler.getPlayer();
            server.execute(() -> NameTagRegistry.onDisconnect(player));
        });
        // 玩家重生通常复用数字 id，普通实体跨维度则可能连实例和 id 都更换。
        ServerPlayerEvents.AFTER_RESPAWN.register(
                (oldPlayer, newPlayer, alive) -> NameTagRegistry.carryOver(oldPlayer, newPlayer));
        ServerEntityWorldChangeEvents.AFTER_ENTITY_CHANGE_WORLD.register(
                (oldEntity, newEntity, origin, destination) -> NameTagRegistry.afterLevelChange(oldEntity, newEntity));
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register(
                (player, origin, destination) -> NameTagRegistry.transfer(player, player));
        NameTagCommands.register();
    }
}
