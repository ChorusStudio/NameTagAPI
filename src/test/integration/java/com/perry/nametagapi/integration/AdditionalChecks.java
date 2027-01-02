package com.perry.nametagapi.integration;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.perry.nametagapi.api.TextTag;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import io.netty.buffer.Unpooled;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseContext;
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
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;

final class AdditionalChecks {
    static void run(ServerLevel level) {
        commandPermissions(level);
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
        targetedTracking(level);
        DeliveryChecks.failedSend(level);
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
            NameTags.attach(before, label, Component.literal("waiting"));
            NameTags.attach(before, icon, new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
            NameTagRegistry.setFollowMode(before, FollowMode.POSITION);
            var original = NameTags.tags(before);
            viewer.pair(before);
            step(level);
            viewer.reset();
            if (credits) {
                before.showEndCredits();
            } else {
                before.setHealth(0);
                before.deathTime = 19;
                before.baseTick();
            }
            check(before.isRemoved(), "vanilla removal before respawn");
            step(level);
            step(level);
            check(original.equals(NameTags.tags(before)), "lost tags while waiting for " + (credits ? "credits" : "respawn"));
            check(viewer.removed() == 3 && NameTags.visible(before, viewer.player).isEmpty(), "waiting viewer cleanup");
            check(registeredIds.equals(baseline), "waiting player retained virtual IDs");
            after.connection = before.connection;
            // COPY_FROM 发生在新玩家复用旧数字 ID 之前。用其中一种情况覆盖这个窗口。
            if (credits) NameTags.attach(after, label, original.get(label));
            after.setId(before.getId());
            online.put(after.getUUID(), after);
            NameTagRegistry.carryOver(before, after);
            after.connection.player = after;
            NameTagRegistry.onDisconnect(before);
            check(NameTags.tags(before).isEmpty() && original.equals(NameTags.tags(after)), "delayed carry-over");
            viewer.reset();
            viewer.pair(after);
            step(level);
            check(viewer.count(ClientboundAddEntityPacket.class) == 3, "lost follow mode on respawn");
            if (credits) {
                after.setRemoved(Entity.RemovalReason.KILLED);
                step(level);
                check(NameTags.tags(after).equals(original), "second wait lost tags");
                NameTags.detach(after, label);
                NameTags.detach(after, icon);
                check(NameTags.tags(after).isEmpty() && registeredIds.equals(baseline), "empty waiting host");
            }
            NameTagRegistry.onDisconnect(after);
            check(NameTags.tags(after).isEmpty() && registeredIds.equals(baseline), "disconnect retained host or IDs");
        } finally {
            online.remove(before.getUUID());
            clear(before);
            clear(after);
        }
    }

    private static void commandPermissions(ServerLevel level) {
        var source = level.getServer().createCommandSourceStack();
        var player = source.withPermission(LevelBasedPermissionSet.ALL);
        var op = source.withPermission(LevelBasedPermissionSet.GAMEMASTER);
        for (String command : new String[]{"inspect Steve", "add Steve hello", "demo", "demo off",
                "demo1 Steve", "demo2 Steve", "demo3 Steve", "demo4 Steve", "group Steve", "dynamic Steve",
                "batch Steve 1", "follow Steve auto", "clear Steve"}) {
            check(!canRun(player, command), "unprivileged command " + command);
            check(canRun(op, command), "missing gamemaster fallback " + command);
        }
    }

    static boolean canRun(CommandSourceStack source, String command) {
        try {
            source.getServer().getCommands().parseBox().parse("nametagapi " + command, ParseContext.of(source)).unpack();
            return true;
        } catch (CommandSyntaxException denied) {
            return false;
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
        check(NameTags.tags(host).size() == 3, "demo commands");
        var probe = new Probe(level, "Pairing");
        var tracker = new ServerEntity(level, host, UpdateInterval.NEVER, false, null);
        tracker.addPairing(probe.player);
        check(probe.packets.getFirst() instanceof ClientboundAddEntityPacket first && first.getId() == host.getId(),
                "host must spawn first");
        check(probe.count(ClientboundAddEntityPacket.class) == 1 && NameTags.visible(host, probe.player).isEmpty(),
                "pairing included uncommitted tags");
        step(level);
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
        check(probe.removed() == 13 && NameTags.visible(host, probe.player).isEmpty(), "real unpair");
        check(probe.packets.getLast() instanceof net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket remove
                && remove.entityIds().size() == 1 && remove.entityIds().contains(host.getId()), "host removed before tags");
        probe.reset();
        probe.afterSend = () -> tracker.removePairing(probe.player);
        tracker.addPairing(probe.player);
        step(level);
        check(probe.count(ClientboundAddEntityPacket.class) == 1 && probe.removed() == 1
                && NameTags.visible(host, probe.player).isEmpty(), "pairing resurrected a stopped viewer");
        probe.reset();
        tracker.addPairing(probe.player);
        tracker.removePairing(probe.player);
        tracker.addPairing(probe.player);
        tracker.addPairing(probe.player);
        step(level);
        check(probe.count(ClientboundAddEntityPacket.class) == 15 && probe.removed() == 1,
                "same-tick re-pair did not produce exactly one tag batch");
        tracker.removePairing(probe.player);
        commands.performPrefixedCommand(source, "nametagapi clear @s");
        step(level);
        check(NameTags.tags(host).isEmpty(), "clear command");
    }

    private static void specialHosts(ServerLevel level) {
        var probe = new Probe(level, "SpecialHosts");
        var icon = Identifier.fromNamespaceAndPath("test", "icon");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        for (var type : java.util.List.of(EntityTypes.OAK_BOAT, EntityTypes.OMINOUS_ITEM_SPAWNER)) {
            Entity host = type.create(level, EntitySpawnReason.COMMAND);
            NameTags.attach(host, icon, template);
            probe.reset();
            probe.pair(host);
            step(level);
            check(probe.count(ClientboundAddEntityPacket.class) == 2
                    && probe.packets.getLast() instanceof ClientboundSetPassengersPacket mount
                    && mount.getVehicle() != host.getId() && mount.getPassengers().length == 1, "auto follow " + type);
            host.discard();
            step(level);
            check(probe.removed() == 2 && NameTags.tags(host).isEmpty(), "removed host " + type);
        }
    }

    private static void migration(ServerLevel level) {
        var before = new Probe(level, "Before").player;
        var after = new Probe(level, "After", before.getUUID()).player;
        after.connection = before.connection;
        after.setId(before.getId());
        var label = Identifier.fromNamespaceAndPath("test", "legacy");
        var icon = Identifier.fromNamespaceAndPath("test", "icon");
        NameTags.attach(before, label, Component.literal("legacy"));
        NameTags.attach(before, icon, new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        var original = NameTags.tags(before);
        NameTagRegistry.carryOver(before, after);
        clear(before);
        check(NameTags.tags(before).isEmpty() && NameTags.tags(after).equals(original), "respawn reused id");
        clear(after);
        Entity first = new ArmorStand(level, 0, 64, 0);
        Entity second = new ArmorStand(level.getServer().getLevel(Level.NETHER), 0, 64, 0);
        original.forEach((id, tag) -> NameTags.attach(first, id, tag));
        NameTagRegistry.transfer(first, second);
        check(NameTags.tags(first).isEmpty() && NameTags.tags(second).equals(original), "dimension transfer");
        second.setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        step(level);
        check(NameTags.tags(second).isEmpty(), "chunk unload");
        NameTags.attach(first, label, original.get(label));
        first.setRemoved(Entity.RemovalReason.KILLED);
        step(level);
        check(NameTags.tags(first).isEmpty(), "non-player death");
    }

    private static void sharedTemplate(ServerLevel level) {
        var probe = new Probe(level, "SharedTemplate");
        var id = Identifier.fromNamespaceAndPath("test", "shared");
        var first = new ArmorStand(level, 0, 64, 0);
        var second = new ArmorStand(level, 2, 64, 0);
        var title = Component.literal("old");
        var display = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        display.setText(title);
        NameTags.attach(first, id, display);
        NameTags.attach(second, id, display);
        probe.pair(first);
        step(level);
        int old = NameTags.visible(first, probe.player).get(id).getFirst().entityId();
        title.append(" updated");
        NameTags.invalidateTemplate(display);
        probe.pair(second);
        step(level);
        int current = NameTags.visible(second, probe.player).get(id).getFirst().entityId();
        check(old != current && IntegrationServer.value(probe.metadata(current), TextDisplayAccessor.text())
                .getString().equals("old updated"), "explicit refresh must update all users of a template");
        clear(first);
        clear(second);
    }

    private static void branches(ServerLevel level) {
        var probe = new Probe(level, "Branches");
        var id = Identifier.fromNamespaceAndPath("test", "boundary");
        var host = new ArmorStand(level, 0, 64, 0);
        var members = new java.util.ArrayList<Display>();
        for (int i = 0; i < 64; i++) members.add(new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        NameTags.attach(host, id, members);

        probe.pair(host);
        step(level);
        var old = NameTags.visible(host, probe.player).get(id);
        probe.reset();
        members.add(new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        NameTags.attach(host, id, members);
        step(level);
        check(probe.count(ClientboundAddEntityPacket.class) == 3 && probe.removed() == 0
                && probe.packets.getLast() instanceof ClientboundSetPassengersPacket mount
                && mount.getPassengers().length == 2, "64 to 65");
        probe.reset();
        members.removeLast();
        NameTags.attach(host, id, members);
        step(level);
        check(probe.removed() == 3 && NameTags.visible(host, probe.player).get(id).equals(old), "65 to 64");
        probe.reset();
        NameTags.attach(host, id, members.reversed());
        step(level);
        check(probe.packets.isEmpty() && NameTags.visible(host, probe.player).get(id).equals(old.reversed()),
                "reordering should not remount passengers");
        clear(host);
    }

    private static void legacyVisibility(ServerLevel level) {
        var probe = new Probe(level, "Legacy");
        var host = new ArmorStand(level, 0, 64, 0);
        var id = Identifier.fromNamespaceAndPath("test", "visible");
        class Label implements TextTag {
            boolean visible = true;
            int calls;

            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
            @Override public boolean isVisible(Entity entity, ServerPlayer viewer) { return visible; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                return Component.literal("label " + ++calls);
            }
        }
        var label = new Label();
        NameTags.attach(host, id, label);
        probe.pair(host);
        step(level);

        probe.reset();
        NameTags.attach(host, id, label);
        step(level);
        check(probe.packets.isEmpty() && label.calls == 1, "interval=0 or identical attach");
        label.visible = false;
        step(level);
        check(probe.removed() == 1 && label.calls == 1, "hidden text was evaluated");
        probe.reset();
        label.visible = true;
        step(level);
        int entityId = NameTags.visible(host, probe.player).get(id).getFirst().entityId();
        check(label.calls == 2 && IntegrationServer.value(probe.metadata(entityId), TextDisplayAccessor.text())
                .getString().equals("label 2"), "hidden text was not refreshed");
        clear(host);
    }

    private static void realPassenger(ServerLevel level) {
        var probe = new Probe(level, "Passenger");
        var boat = EntityTypes.OAK_BOAT.create(level, EntitySpawnReason.COMMAND);
        var rider = new ArmorStand(level, 0, 64, 0);
        check(rider.startRiding(boat, true, false), "rider setup");
        NameTags.attach(boat, Identifier.fromNamespaceAndPath("test", "boat"), Component.literal("boat"));
        probe.pair(boat);
        step(level);
        var vanilla = new ClientboundSetPassengersPacket(boat);
        check(NameTagRegistry.rewrite(probe.player, vanilla) == vanilla, "automatic follow changed boat seats");
        NameTagRegistry.setFollowMode(boat, FollowMode.PASSENGER);

        step(level);
        var merged = (ClientboundSetPassengersPacket) NameTagRegistry.rewrite(probe.player, vanilla);
        check(merged.getPassengers().length == 2 && merged.getPassengers()[0] == rider.getId()
                && merged.getPassengers()[1] == NameTags.visible(boat, probe.player).values().iterator().next().getFirst().entityId()
                && NameTagRegistry.rewrite(probe.player, merged) == merged, "merge order and idempotence");
        clear(boat);
        check(boat.getPassengers().size() == 1 && boat.getFirstPassenger() == rider, "changed real passengers");
        rider.stopRiding();
    }

    // 同一个区块内，普通实体只有在配对后才能被观察，首次挂载要能找到已有追踪者。
    private static void attachAfterPairing(ServerLevel level, Probe probe) {
        var host = new ArmorStand(level, 0, 64, 0);
        try {
            check(NameTagRegistry.trackedPlayers(host).isEmpty(), "untracked host inherited chunk viewers");
            check(level.addFreshEntity(host), "tracked host setup");
            NameTags.attach(host, Identifier.fromNamespaceAndPath("test", "late"), Component.literal("late"));

            check(NameTagRegistry.trackedPlayers(host).contains(probe.player), "late attach missed existing viewer");
            step(level);
            check(NameTags.visible(host, probe.player).size() == 1, "late attach did not sync");
        } finally {
            clear(host);
            host.discard();
        }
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
            var id = Identifier.fromNamespaceAndPath("test", "marker");
            NameTags.attach(marker, id, Component.literal("marker"));
            check(NameTags.visible(marker, probe.player).isEmpty(), "marker visible before tracking");
            probe.reset();
            probe.player.setChunkTrackingView(ChunkTrackingView.of(marker.chunkPosition(), 2));
            // 原版还会排除正在等待下发的区块。显式模拟入队和出队，使测试不依赖加载时序。
            var sender = probe.player.connection.chunkSender;
            sender.markChunkPendingToSend(chunk);
            step(level);
            check(probe.count(ClientboundAddEntityPacket.class) == 0, "marker visible before chunk delivery");
            sender.dropChunk(probe.player, marker.chunkPosition());
            check(level.getChunkSource().chunkMap.getPlayers(marker.chunkPosition(), false).contains(probe.player),
                    "vanilla chunk tracking did not start");
            step(level);
            check(probe.count(ClientboundAddEntityPacket.class) == 2, "marker tracking did not start");
            check(NameTags.playTotemEffect(marker, probe.player, id), "tracked marker rejected effect");
            attachAfterPairing(level, probe);
            probe.reset();
            probe.player.setChunkTrackingView(ChunkTrackingView.EMPTY);
            check(NameTags.visible(marker, probe.player).isEmpty(), "stale marker snapshot after untracking");
            check(!NameTags.playTotemEffect(marker, probe.player, id) && probe.sends == 0,
                    "effect sent after marker tracking stopped");
            step(level);
            check(probe.removed() == 2, "marker tracking did not stop");
        } finally {
            clear(marker);
            marker.discard();
            level.removePlayerImmediately(probe.player, Entity.RemovalReason.DISCARDED);
        }
    }

    private static void targetedTracking(ServerLevel level) {
        var id = Identifier.fromNamespaceAndPath("test", "targeted");
        var viewers = new ArrayList<Probe>();
        var marker = new Marker(EntityTypes.MARKER, level) {
            int checks;
            ServerPlayer excluded;

            @Override public boolean broadcastToPlayer(ServerPlayer player) {
                checks++;
                return player != excluded;
            }
        };
        marker.setPos(0, 64, 0);
        var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, level);
        dragon.setPos(0, 64, 0);
        var part = dragon.getSubEntities()[0];
        try {
            for (int i = 0; i < 8; ++i) {
                var p = new Probe(level, "Target" + i);
                p.player.setPos(0, 64, 0);
                p.join(level);
                viewers.add(p);
            }
            check(level.addFreshEntity(marker) && level.addFreshEntity(dragon), "tracking host setup");
            NameTags.attach(marker, id, Component.literal("marker"));
            NameTags.attach(part, id, Component.literal("part"));
            step(level);
            marker.checks = 0;
            for (var p : viewers) {
                check(NameTags.playTotemEffect(marker, p.player, id), "missing tracked effect");
            }
            check(marker.checks == viewers.size(), "effect scanned unrelated viewers: " + marker.checks);
            marker.checks = 0;
            for (var p : viewers) {
                check(NameTags.visible(marker, p.player).containsKey(id), "missing tracked snapshot");
            }
            check(marker.checks == viewers.size(), "snapshot scanned unrelated viewers: " + marker.checks);
            var first = viewers.getFirst();
            var other = viewers.getLast();
            first.reset();
            marker.excluded = first.player;
            check(NameTags.visible(marker, first.player).isEmpty() && !NameTags.playTotemEffect(marker, first.player, id)
                    && NameTags.visible(marker, other.player).containsKey(id), "per-player broadcast restriction ignored");
            marker.excluded = null;
            var chunk = level.getChunkAt(marker.blockPosition());
            first.player.connection.chunkSender.markChunkPendingToSend(chunk);
            check(NameTags.visible(marker, first.player).isEmpty() && !NameTags.playTotemEffect(marker, first.player, id)
                    && first.sends == 0, "pending chunk still allowed snapshot or effect");
            first.player.connection.chunkSender.dropChunk(first.player, marker.chunkPosition());
            check(NameTags.visible(part, first.player).containsKey(id) && NameTags.playTotemEffect(part, first.player, id),
                    "dragon part did not inherit tracking");
            first.player.setChunkTrackingView(ChunkTrackingView.EMPTY);
            level.getChunkSource().chunkMap.move(first.player);
            check(!NameTagRegistry.trackedPlayers(dragon).contains(first.player)
                    && NameTags.visible(part, first.player).isEmpty() && !NameTags.playTotemEffect(part, first.player, id)
                    && NameTags.visible(part, other.player).containsKey(id), "part retained stopped parent tracking");
            step(level);
            check(NameTags.visible(part, first.player).isEmpty(), "part reappeared without parent tracking");
        } finally {
            clear(part);
            clear(marker);
            dragon.discard();
            marker.discard();
            for (var p : viewers) level.removePlayerImmediately(p.player, Entity.RemovalReason.DISCARDED);
        }
    }
}
