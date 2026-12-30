package com.perry.nametagapi.integration;

import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.UUID;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;
import static com.perry.nametagapi.integration.IntegrationServer.value;

final class DemoChecks {
    private static final Identifier BADGE = Identifier.fromNamespaceAndPath("nametagapi", "command/demo/badge");
    private static final Identifier DETAIL = Identifier.fromNamespaceAndPath("nametagapi", "command/demo/detail");

    @SuppressWarnings("unchecked")
    static void run(ServerLevel level) {
        var server = level.getServer();
        var owner = new Probe(level, "DemoOwner");
        var guest = new Probe(level, "DemoGuest");
        owner.player.setPos(5, 64, 5);
        owner.player.setYRot(0);
        guest.player.setPos(4, 64, 5);
        var source = server.createCommandSourceStack().withEntity(owner.player);
        var commands = server.getCommands();
        Map<UUID, ServerPlayer> online;
        try {
            var field = PlayerList.class.getDeclaredField("playersByUUID");
            field.setAccessible(true);
            online = (Map<UUID, ServerPlayer>) field.get(server.getPlayerList());
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
        online.put(owner.player.getUUID(), owner.player);
        owner.join(level);
        guest.join(level);
        try {
            commands.performPrefixedCommand(source, "nametagapi demo");
            var host = preview(level);
            check(!host.shouldBeSaved() && Math.abs(host.getZ() - 8.5) < 0.01, "temporary preview position");

            owner.reset();
            guest.reset();
            step(level);
            var badge = NameTags.visible(host, owner.player).get(BADGE);
            check(badge.size() == 16 && owner.count(ClientboundAddEntityPacket.class) == 17, "demo base members");
            check(value(owner.metadata(badge.getFirst().entityId()), TextDisplayAccessor.text()).getString()
                    .equals("星辉守卫"), "demo title");
            owner.reset();
            guest.reset();
            owner.player.setShiftKeyDown(true);
            step(level);
            var detail = NameTags.visible(host, owner.player).get(DETAIL);
            check(detail.size() == 2 && owner.count(ClientboundAddEntityPacket.class) == 2
                    && guest.packets.isEmpty(), "demo crouch leaked to other viewers");

            for (int tick = 1; tick <= 12; tick++) {
                owner.reset();
                guest.reset();
                ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(server);
                step(level);
                int changes = tick % 4 == 0 ? 1 : 0;
                int crystals = tick == 12 ? 2 : 0;
                check(owner.packetCount == 2 * changes + crystals && guest.packetCount == changes + crystals
                        && owner.packetCount == owner.metadataCount && guest.packetCount == guest.metadataCount,
                        "demo should only change the affected metadata at tick " + tick);
            }
            check(value(owner.metadata(detail.getLast().entityId()), TextDisplayAccessor.text()).getString()
                    .equals("能量 9 / 12"), "demo energy");
            check(NameTags.visible(host, owner.player).get(BADGE).equals(badge), "unstable badge identities");
            owner.player.setShiftKeyDown(false);
            step(level);
            check(owner.removed() == 2 && guest.removed() == 0, "demo detail cleanup");
            commands.performPrefixedCommand(source, "nametagapi demo");
            step(level);
            check(host.isRemoved() && owner.removed() == 19 && guest.removed() == 17, "demo replacement leaked members");
            var replacement = preview(level);
            var travel = new TeleportTransition(server.getLevel(Level.NETHER), replacement.position(),
                    Vec3.ZERO, 0, 0, entity -> {});
            var transferred = replacement.teleport(travel);
            if (transferred != null) {
                clear(transferred);
                transferred.discard();
                throw new AssertionError("cross-dimension teleport created a persistent preview");
            }
            commands.performPrefixedCommand(source, "nametagapi demo off");
            step(level);
            check(replacement.isRemoved() && NameTags.tags(replacement).isEmpty(), "demo off");
            commands.performPrefixedCommand(source, "nametagapi demo");
            var timed = preview(level);
            for (int i = 1; i < 2400; i++) {
                ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(server);
            }
            check(!timed.isRemoved(), "demo expired too soon");
            ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(server);
            step(level);
            check(timed.isRemoved() && NameTags.tags(timed).isEmpty(), "demo timeout");
            commands.performPrefixedCommand(source, "nametagapi demo");
            var last = preview(level);
            online.remove(owner.player.getUUID());
            ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(server);
            step(level);
            check(last.isRemoved() && NameTags.tags(last).isEmpty(), "demo owner disconnect");
        } finally {
            online.remove(owner.player.getUUID());
            commands.performPrefixedCommand(source, "nametagapi demo off");
            level.removePlayerImmediately(guest.player, Entity.RemovalReason.DISCARDED);
            level.removePlayerImmediately(owner.player, Entity.RemovalReason.DISCARDED);
        }
    }

    private static Marker preview(ServerLevel level) {
        var markers = level.getEntities(EntityTypes.MARKER, marker -> NameTags.tags(marker).containsKey(BADGE));
        check(markers.size() == 1, "expected exactly one demo host");
        return markers.getFirst();
    }
}
