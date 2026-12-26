package com.perry.nametagapi.integration;

import com.perry.nametagapi.api.NameTag;
import com.perry.nametagapi.api.FollowMode;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.perry.nametagapi.integration.IntegrationServer.check;

final class AdditionalChecks {
    static void run(ServerLevel level) {
        commandsAndPairing(level);
        specialHosts(level);
        migration(level);
        delayedRespawn(level, false);
        delayedRespawn(level, true);
        sharedTemplate(level);
        branches(level);
        legacyVisibility(level);
        realPassenger(level);
        markerTracking(level);
        DemoChecks.run(level);
    }

    // 只模拟 PlayerList 的在线会话索引，死亡清理和末地字幕使用原版行为。
    @SuppressWarnings("unchecked")
    private static void delayedRespawn(ServerLevel level, boolean credits) {
        var server = level.getServer();
        Map<UUID, ServerPlayer> online;
        Set<?> registeredIds;
        try {
            var field = PlayerList.class.getDeclaredField("playersByUUID");
            field.setAccessible(true);
            online = (Map<UUID, ServerPlayer>) field.get(server.getPlayerList());
            var ids = NameTagRegistry.class.getDeclaredField("FAKE_IDS");
            ids.setAccessible(true);
            registeredIds = (Set<?>) ids.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        var baseline = Set.copyOf(registeredIds);
        var before = new Probe(level, "BeforeWait").player;
        var after = new Probe(level, "AfterWait", before.getUUID()).player;
        var viewer = new Probe(level, "WaitViewer");
        var label = Identifier.fromNamespaceAndPath("test", "delayed");
        var icon = Identifier.fromNamespaceAndPath("test", "delayed_icon");
        online.put(before.getUUID(), before);
        try {
            NameTags.attach(before, NameTag.simple(Component.literal("waiting")), label);
            NameTags.attach(before, new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level), icon);
            NameTags.setFollowMode(before, FollowMode.POSITION);
            var original = NameTags.of(before);
            viewer.pair(before);
            viewer.reset();
            if (credits) {
                before.showEndCredits();
            } else {
                before.setHealth(0);
                before.deathTime = 19;
                before.baseTick();
            }
            check(before.isRemoved(), "vanilla removal before respawn");
            NameTagRegistry.tick(server);
            NameTagRegistry.tick(server);
            check(original.equals(NameTags.of(before)), "lost tags while waiting for " + (credits ? "credits" : "respawn"));
            check(viewer.removed() == 3 && NameTags.displayGroups(before, viewer.player).isEmpty(), "waiting viewer cleanup");
            check(registeredIds.equals(baseline), "waiting player retained virtual IDs");
            after.connection = before.connection;
            // COPY_FROM 发生在新玩家复用旧数字 ID 之前。用其中一种情况覆盖这个窗口。
            if (credits) NameTags.attach(after, original.get(label), label);
            after.setId(before.getId());
            online.put(after.getUUID(), after);
            NameTagRegistry.carryOver(before, after);
            after.connection.player = after;
            NameTagRegistry.onDisconnect(before);
            check(NameTags.of(before).isEmpty() && original.equals(NameTags.of(after)), "delayed carry-over");
            viewer.reset();
            viewer.pair(after);
            check(viewer.count(ClientboundAddEntityPacket.class) == 3, "lost follow mode on respawn");
            if (credits) {
                after.setRemoved(Entity.RemovalReason.KILLED);
                NameTagRegistry.tick(server);
                check(NameTags.of(after).equals(original), "second wait lost tags");
            }
            NameTagRegistry.onDisconnect(after);
            check(NameTags.of(after).isEmpty() && registeredIds.equals(baseline), "disconnect retained host or IDs");
        } finally {
            online.remove(before.getUUID());
            NameTags.clear(before);
            NameTags.clear(after);
        }
    }

    // 使用真实的 ServerEntity 和命令分发器，覆盖 Mixin 挂点和 26.4.1 的参数校验。
    private static void commandsAndPairing(ServerLevel level) {
        var server = level.getServer();
        var host = new ArmorStand(level, 0, 64, 0);
        var source = server.createCommandSourceStack().withEntity(host);
        var commands = server.getCommands();
        commands.performPrefixedCommand(source, "nametagapi group @s");
        commands.performPrefixedCommand(source, "nametagapi batch @s 8");
        commands.performPrefixedCommand(source, "nametagapi dynamic @s");
        check(NameTags.of(host).size() == 3, "demo commands");
        var probe = new Probe(level, "Pairing");
        var tracker = new ServerEntity(level, host, UpdateInterval.NEVER, false, null);
        tracker.addPairing(probe.player);
        check(probe.packets.getFirst() instanceof ClientboundAddEntityPacket first && first.getId() == host.getId(),
                "host must spawn first");
        check(probe.count(ClientboundAddEntityPacket.class) == 13, "demo spawn count");
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            for (var packet : probe.packets) {
                if (packet instanceof ClientboundSetEntityDataPacket metadata) {
                    ClientboundSetEntityDataPacket.STREAM_CODEC.encode(buf, metadata);
                    var decoded = ClientboundSetEntityDataPacket.STREAM_CODEC.decode(buf);
                    check(decoded.id() == metadata.id() && decoded.packedItems().size() == metadata.packedItems().size()
                            && !buf.isReadable(), "metadata codec round trip");
                    buf.clear();
                }
            }
        } finally {
            buf.release();
        }
        probe.reset();
        tracker.removePairing(probe.player);
        check(probe.removed() == 13 && NameTags.displayGroups(host, probe.player).isEmpty(), "real unpair");
        commands.performPrefixedCommand(source, "nametagapi clear @s");
        check(NameTags.of(host).isEmpty(), "clear command");
    }

    private static void specialHosts(ServerLevel level) {
        var probe = new Probe(level, "SpecialHosts");
        var icon = Identifier.fromNamespaceAndPath("test", "icon");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        for (var type : java.util.List.of(EntityTypes.OAK_BOAT, EntityTypes.OMINOUS_ITEM_SPAWNER, EntityTypes.MARKER)) {
            Entity host = type.create(level, EntitySpawnReason.COMMAND);
            NameTags.attach(host, template, icon);
            probe.reset();
            probe.pair(host);
            check(probe.count(ClientboundAddEntityPacket.class) == 2
                    && probe.packets.getLast() instanceof ClientboundSetPassengersPacket mount
                    && mount.getVehicle() != host.getId() && mount.getPassengers().length == 1, "auto follow " + type);
            host.discard();
            NameTagRegistry.tick(level.getServer());
            check(probe.removed() == 2 && NameTags.of(host).isEmpty(), "removed host " + type);
        }
    }

    private static void migration(ServerLevel level) {
        var before = new Probe(level, "Before").player;
        var after = new Probe(level, "After").player;
        after.setId(before.getId());
        var label = Identifier.fromNamespaceAndPath("test", "legacy");
        var icon = Identifier.fromNamespaceAndPath("test", "icon");
        NameTags.attach(before, NameTag.simple(Component.literal("legacy")), label);
        NameTags.attach(before, new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level), icon);
        var original = NameTags.of(before);
        NameTagRegistry.carryOver(before, after);
        NameTags.clear(before);
        check(NameTags.of(before).isEmpty() && NameTags.of(after).equals(original), "respawn reused id");
        NameTags.clear(after);
        Entity first = new ArmorStand(level, 0, 64, 0);
        Entity second = new ArmorStand(level.getServer().getLevel(Level.NETHER), 0, 64, 0);
        original.forEach((id, tag) -> NameTags.attach(first, tag, id));
        NameTagRegistry.transfer(first, second);
        check(NameTags.of(first).isEmpty() && NameTags.of(second).equals(original), "dimension transfer");
        second.setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        NameTagRegistry.tick(level.getServer());
        check(NameTags.of(second).isEmpty(), "chunk unload");
        NameTags.attach(first, original.get(label), label);
        first.setRemoved(Entity.RemovalReason.KILLED);
        NameTagRegistry.tick(level.getServer());
        check(NameTags.of(first).isEmpty(), "non-player death");
    }

    private static void sharedTemplate(ServerLevel level) {
        var probe = new Probe(level, "SharedTemplate");
        var id = Identifier.fromNamespaceAndPath("test", "shared");
        var first = new ArmorStand(level, 0, 64, 0);
        var second = new ArmorStand(level, 2, 64, 0);
        var title = Component.literal("old");
        var display = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        display.setText(title);
        NameTags.attach(first, display, id);
        NameTags.attach(second, display, id);
        probe.pair(first);
        int old = NameTags.displayGroups(first, probe.player).get(id).getFirst().entityId();
        title.append(" updated");
        NameTags.invalidate(second, id);
        probe.pair(second);
        int current = NameTags.displayGroups(second, probe.player).get(id).getFirst().entityId();
        check(old != current && IntegrationServer.value(probe.metadata(current), TextDisplayAccessor.text())
                .getString().equals("old updated"), "inactive host must invalidate shared snapshot");
        NameTags.clear(first);
        NameTags.clear(second);
    }

    private static void branches(ServerLevel level) {
        var probe = new Probe(level, "Branches");
        var id = Identifier.fromNamespaceAndPath("test", "boundary");
        var host = new ArmorStand(level, 0, 64, 0);
        var members = new java.util.ArrayList<Display>();
        for (int i = 0; i < 64; i++) members.add(new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        NameTags.attach(host, members, id);
        var holder = NameTagRegistry.ofHolder(host);
        probe.pair(host);
        var old = NameTags.displayGroups(host, probe.player).get(id);
        probe.reset();
        members.add(new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        NameTags.attach(host, members, id);
        holder.tick(1);
        check(probe.count(ClientboundAddEntityPacket.class) == 3 && probe.removed() == 0
                && probe.packets.getLast() instanceof ClientboundSetPassengersPacket mount
                && mount.getPassengers().length == 2, "64 to 65");
        probe.reset();
        members.removeLast();
        NameTags.attach(host, members, id);
        holder.tick(2);
        check(probe.removed() == 3 && NameTags.displayGroups(host, probe.player).get(id).equals(old), "65 to 64");
        probe.reset();
        NameTags.attach(host, members.reversed(), id);
        holder.tick(3);
        check(probe.packets.isEmpty() && NameTags.displayGroups(host, probe.player).get(id).equals(old.reversed()),
                "reordering should not remount passengers");
        NameTags.clear(host);
    }

    private static void legacyVisibility(ServerLevel level) {
        var probe = new Probe(level, "Legacy");
        var host = new ArmorStand(level, 0, 64, 0);
        var id = Identifier.fromNamespaceAndPath("test", "visible");
        class Label implements NameTag {
            boolean visible = true;
            int calls;

            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
            @Override public boolean isVisible(Entity entity, ServerPlayer viewer) { return visible; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                return Component.literal("label " + ++calls);
            }
        }
        var label = new Label();
        NameTags.attach(host, label, id);
        probe.pair(host);
        var holder = NameTagRegistry.ofHolder(host);
        int entityId = holder.visibleIds(probe.player)[0];
        probe.reset();
        NameTags.attach(host, label, id);
        holder.tick(1);
        check(probe.packets.isEmpty() && label.calls == 1, "interval=0 or identical attach");
        label.visible = false;
        holder.tick(2);
        check(probe.removed() == 1 && label.calls == 1, "hidden text was evaluated");
        probe.reset();
        label.visible = true;
        holder.tick(3);
        check(label.calls == 2 && IntegrationServer.value(probe.metadata(entityId), TextDisplayAccessor.text())
                .getString().equals("label 2"), "hidden text was not refreshed");
        NameTags.clear(host);
    }

    private static void realPassenger(ServerLevel level) {
        var probe = new Probe(level, "Passenger");
        var boat = EntityTypes.OAK_BOAT.create(level, EntitySpawnReason.COMMAND);
        var rider = new ArmorStand(level, 0, 64, 0);
        check(rider.startRiding(boat, true, false), "rider setup");
        NameTags.attach(boat, NameTag.simple(Component.literal("boat")), Identifier.fromNamespaceAndPath("test", "boat"));
        probe.pair(boat);
        var vanilla = new ClientboundSetPassengersPacket(boat);
        check(NameTagRegistry.rewrite(probe.player, vanilla) == vanilla, "automatic follow changed boat seats");
        NameTags.setFollowMode(boat, FollowMode.PASSENGER);
        var holder = NameTagRegistry.ofHolder(boat);
        holder.tick(1);
        var merged = (ClientboundSetPassengersPacket) NameTagRegistry.rewrite(probe.player, vanilla);
        check(merged.getPassengers().length == 2 && merged.getPassengers()[0] == rider.getId()
                && merged.getPassengers()[1] == holder.visibleIds(probe.player)[0]
                && NameTagRegistry.rewrite(probe.player, merged) == merged, "merge order and idempotence");
        NameTags.clear(boat);
        check(boat.getPassengers().size() == 1 && boat.getFirstPassenger() == rider, "changed real passengers");
        rider.stopRiding();
    }

    // Marker 不会触发 ServerEntity 配对事件。让观察者进入和离开其区块追踪范围。
    private static void markerTracking(ServerLevel level) {
        var probe = new Probe(level, "TrackMarker");
        var marker = new Marker(EntityTypes.MARKER, level);
        marker.setPos(0, 64, 0);
        probe.player.setPos(0, 64, 0);
        var chunk = level.getChunkAt(marker.blockPosition());
        level.addNewPlayer(probe.player);
        try {
            check(level.addFreshEntity(marker), "marker setup");
            // 加载区块和实体进入可追踪索引可能隔着一个主线程任务。
            long deadline = System.nanoTime() + 5_000_000_000L;
            level.getServer().managedBlock(() -> level.getEntity(marker.getId()) == marker || System.nanoTime() >= deadline);
            check(level.getEntity(marker.getId()) == marker, "marker chunk never entered tracking state");
            probe.player.setChunkTrackingView(ChunkTrackingView.EMPTY);
            NameTags.attach(marker, NameTag.simple(Component.literal("marker")),
                    Identifier.fromNamespaceAndPath("test", "marker"));
            check(NameTags.displayGroups(marker, probe.player).isEmpty(), "marker visible before tracking");
            probe.reset();
            probe.player.setChunkTrackingView(ChunkTrackingView.of(marker.chunkPosition(), 2));
            // 原版还会排除正在等待下发的区块。显式模拟入队和出队，使测试不依赖加载时序。
            var sender = probe.player.connection.chunkSender;
            sender.markChunkPendingToSend(chunk);
            NameTagRegistry.tick(level.getServer());
            check(probe.count(ClientboundAddEntityPacket.class) == 0, "marker visible before chunk delivery");
            sender.dropChunk(probe.player, marker.chunkPosition());
            check(level.getChunkSource().chunkMap.getPlayers(marker.chunkPosition(), false).contains(probe.player),
                    "vanilla chunk tracking did not start");
            NameTagRegistry.tick(level.getServer());
            check(probe.count(ClientboundAddEntityPacket.class) == 2, "marker tracking did not start");
            probe.player.setChunkTrackingView(ChunkTrackingView.EMPTY);
            NameTagRegistry.tick(level.getServer());
            check(probe.removed() == 2, "marker tracking did not stop");
        } finally {
            NameTags.clear(marker);
            marker.discard();
            level.removePlayerImmediately(probe.player, Entity.RemovalReason.DISCARDED);
        }
    }
}
