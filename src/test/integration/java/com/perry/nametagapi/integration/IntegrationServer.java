package com.perry.nametagapi.integration;

import com.mojang.authlib.GameProfile;
import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.api.TextTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.EntityAccessor;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import com.sun.management.ThreadMXBean;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** Run with ./gradlew runIntegrationServer. Captures server packets before serialization. */
public final class IntegrationServer implements ModInitializer {
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath("test", "group");
    private static final Identifier LABEL = Identifier.fromNamespaceAndPath("test", "label");

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                ServerLevel level = server.overworld();
                ContractChecks.run(level);
                PlayerFollowChecks.run(level);
                lifecycle(level);
                dynamicGroup(level);
                replaceTextAndDisplay(level);
                unchangedText(level);
                anchor(level);
                AdditionalChecks.run(level);
                new InspectChecks().run(level);
                benchmark(level, 128);
                benchmark(level, 2048);
                MultiplayerChecks.run(level);
                Files.writeString(Path.of("result.txt"), "PASSED");
                NameTagAPI.LOGGER.info("NAMETAG_INTEGRATION_PASSED");
            } catch (Throwable error) {
                NameTagAPI.LOGGER.error("NAMETAG_INTEGRATION_FAILED", error);
                throw new AssertionError("NameTag integration failed", error);
            } finally {
                server.halt(false);
            }
        });
    }

    private static int logicalTick;

    static int step(ServerLevel level) {
        NameTagRegistry.tick(level.getServer(), ++logicalTick);
        return logicalTick;
    }

    static void clear(Entity host) {
        for (var id : NameTags.tags(host).keySet()) NameTags.detach(host, id);
        step((ServerLevel) host.level());
    }

    private static void lifecycle(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe a = new Probe(level, "ObserverA");
        Probe b = new Probe(level, "ObserverB");
        var block = new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, level);
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var text = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        TextTag label = (_, observer) -> Component.literal(observer == a.player ? "A" : "B");
        NameTags.attach(host, LABEL, label);
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("block", block).part("item", item).part("text", text)
                .height(0.75).priority(5).build());

        a.pair(host);
        b.pair(host);
        step(level);
        for (Probe probe : List.of(a, b)) {
            var slots = NameTags.visible(host, probe.player);
            List<DisplayMember> parts = slots.get(GROUP);
            DisplayMember old = slots.get(LABEL).getFirst();
            check(parts.size() == 3 && parts.get(0).type() == EntityTypes.BLOCK_DISPLAY
                    && parts.get(1).type() == EntityTypes.ITEM_DISPLAY && parts.get(2).type() == EntityTypes.TEXT_DISPLAY,
                    "mixed group members");
            check(parts.getFirst().lift() == parts.getLast().lift()
                    && Math.abs(old.lift() - parts.getFirst().lift() - 0.75) < 1e-6, "group charged height twice");
            check(parts.getFirst().entityId() != block.getId() && !parts.getFirst().uuid().equals(block.getUUID()),
                    "virtual identity reused source");
            check(probe.count(ClientboundAddEntityPacket.class) == 4, "initial spawn count");
            check(value(probe.metadata(old.entityId()), TextDisplayAccessor.text()).getString()
                    .equals(probe == a ? "A" : "B"), "per-observer text");
            probe.reset();
        }
        int oldId = NameTags.visible(host, a.player).get(LABEL).getFirst().entityId();
        NameTags.attach(host, LABEL, Component.literal("new"));
        step(level);
        check(a.packets.size() == 1 && value(a.metadata(oldId), TextDisplayAccessor.text()).getString().equals("new"),
                "text replace should preserve id");
        a.reset();
        b.reset();
        block.getEntityData().set(DisplayAccessor.height(), 1f);
        step(level);
        for (Probe probe : List.of(a, b)) {
            int id = NameTags.visible(host, probe.player).get(GROUP).getFirst().entityId();
            check(probe.packets.size() == 1 && value(probe.metadata(id), DisplayAccessor.height()) == 1f,
                    "shared Display change");
            probe.reset();
        }
        item.setYRot(90f);
        step(level);
        check(a.count(ClientboundMoveEntityPacket.class) == 1 && b.count(ClientboundMoveEntityPacket.class) == 1,
                "rotation packet");
        NameTagRegistry.onStopTracking(host, a.player);
        check(a.removed() == 4 && NameTags.visible(host, a.player).isEmpty(), "unpair cleanup");
        a.reset();
        b.reset();
        block.getEntityData().set(DisplayAccessor.height(), 0f);
        step(level);
        check(a.packets.isEmpty() && b.packets.size() == 1, "hidden observer received change");
        a.pair(host);
        step(level);
        int reappeared = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        check(a.metadata(reappeared).packedItems().stream().noneMatch(v -> v.id() == DisplayAccessor.height().id()),
                "new entity should start with default height on re-pair");
        a.reset();
        NameTags.detach(host, GROUP);
        step(level);
        check(a.removed() == 3 && NameTags.tags(host).size() == 1, "group detach");
        a.reset();
        clear(host);
        check(a.removed() == 1 && NameTags.tags(host).isEmpty(), "holder cleanup");
    }

    private static void dynamicGroup(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe a = new Probe(level, "DynamicA");
        Probe b = new Probe(level, "DynamicB");
        var first = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var second = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        first.getEntityData().set(TextDisplayAccessor.text(), Component.literal("first"));
        second.getEntityData().set(TextDisplayAccessor.text(), Component.literal("second"));
        List<DisplayPart> parts = new ArrayList<>(List.of(new DisplayPart("icon", first)));
        List<DisplayPart> other = List.of(new DisplayPart("icon", second));
        DisplayTag tag = (_, observer) -> observer == a.player ? parts : other;
        NameTags.attach(host, GROUP, tag);

        a.pair(host);
        b.pair(host);
        step(level);
        int icon = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        int otherIcon = NameTags.visible(host, b.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(icon), TextDisplayAccessor.text()).getString().equals("first")
                && value(b.metadata(otherIcon), TextDisplayAccessor.text()).getString().equals("second"),
                "per-observer templates");
        a.reset();
        b.reset();
        parts.addFirst(new DisplayPart("extra", new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level)));
        step(level);
        check(a.count(ClientboundAddEntityPacket.class) == 1 && a.removed() == 0
                && NameTags.visible(host, a.player).get(GROUP).getLast().entityId() == icon, "insert changed old id");
        a.reset();
        parts.set(1, new DisplayPart("icon", new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, level)));
        step(level);
        check(a.count(ClientboundAddEntityPacket.class) == 1 && a.removedOnly(icon)
                && NameTags.visible(host, a.player).get(GROUP).getLast().entityId() != icon, "type change");
        a.reset();
        parts.clear();
        step(level);
        check(a.removed() == 2 && NameTags.visible(host, a.player).isEmpty(), "empty group");
        a.reset();
        first.getEntityData().set(TextDisplayAccessor.text(), Component.literal("again"));
        parts.add(new DisplayPart("icon", first));
        step(level);
        int shown = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(shown), TextDisplayAccessor.text()).getString().equals("again")
                && b.packets.isEmpty(), "reappearance or observer isolation");
        clear(host);
    }

    private static void replaceTextAndDisplay(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "ReplaceText");
        NameTags.attach(host, LABEL, Component.literal("stable"));
        NameTags.attach(host, GROUP, Component.literal("before"));
        probe.pair(host);
        step(level);
        int stable = NameTags.visible(host, probe.player).get(LABEL).getFirst().entityId();
        int old = NameTags.visible(host, probe.player).get(GROUP).getFirst().entityId();
        for (int i = 0; i < 2; i++) {
            probe.reset();
            if (i == 0) NameTags.attach(host, GROUP, new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level));
            else NameTags.attach(host, GROUP, Component.literal("after"));
            step(level);
            var visible = NameTags.visible(host, probe.player);
            int next = visible.get(GROUP).getFirst().entityId();
            check(old != next && visible.get(LABEL).getFirst().entityId() == stable
                    && probe.removedOnly(old) && probe.count(ClientboundAddEntityPacket.class) == 1
                    && probe.count(ClientboundSetPassengersPacket.class) == 1, "equal-size text/display replacement");
            old = next;
        }
        clear(host);
    }

    private static void unchangedText(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "TextLayout");
        class Title implements TextTag {
            boolean visible = true;
            @Override public boolean isVisible(Entity entity, ServerPlayer player) { return visible; }
            @Override public Component content(Entity entity, ServerPlayer player) { return Component.literal("title"); }
        }
        Title title = new Title();
        NameTags.attach(host, GROUP, title);
        NameTags.attach(host, LABEL, Component.literal("fixed"));
        probe.pair(host);
        step(level);
        var before = NameTags.visible(host, probe.player).get(LABEL).getFirst();
        probe.reset();
        step(level);
        check(probe.sends == 0, "steady text sent packets");
        title.visible = false;
        step(level);
        var after = NameTags.visible(host, probe.player).get(LABEL).getFirst();
        check(before.entityId() == after.entityId() && before.lift() > after.lift()
                && probe.metadataCount == 1
                && value(probe.metadata(after.entityId()), DisplayAccessor.translation()).y() == after.lift(),
                "lift-only text update");
        probe.reset();
        NameTags.detach(host, LABEL);
        step(level);
        check(probe.removedOnly(after.entityId()) && NameTags.visible(host, probe.player).isEmpty(),
                "last text removal without an append");
        clear(host);
    }

    private static void anchor(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "Anchor");
        NameTags.attach(host, GROUP, new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level));
        NameTagRegistry.setFollowMode(host, FollowMode.POSITION);

        probe.pair(host);
        step(level);
        int member = NameTags.visible(host, probe.player).get(GROUP).getFirst().entityId();
        var mount = (ClientboundSetPassengersPacket) probe.packets.getLast();
        int anchor = mount.getVehicle();
        checkInvisible(probe.metadata(anchor));
        checkInvisible(probe.metadata(member));
        check(anchor != host.getId() && mount.getPassengers().length == 1 && mount.getPassengers()[0] == member,
                "anchor passenger lost during packet rewriting");
        probe.reset();
        host.setPos(5, 64, 0);
        step(level);
        check(probe.packets.size() == 1 && probe.packets.getFirst() instanceof ClientboundEntityPositionSyncPacket move
                && move.id() == anchor, "move anchor only");
        probe.reset();
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);
        step(level);
        check(probe.removed() == 1 && probe.count(ClientboundAddEntityPacket.class) == 0
                && probe.packets.stream().anyMatch(p -> p instanceof ClientboundSetPassengersPacket packet
                && packet.getVehicle() == host.getId() && packet.getPassengers()[0] == member), "switch follow mode");
        clear(host);
    }

    private static void benchmark(ServerLevel level, int count) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "Benchmark");
        List<Display> group = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            group.add(new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, level));
        }
        NameTags.attach(host, GROUP, group);
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);

        probe.pair(host);
        step(level);
        var members = NameTags.visible(host, probe.player).get(GROUP);
        var memberIds = new HashSet<Integer>();
        for (var member : members) memberIds.add(member.entityId());
        check(memberIds.size() == count, "missing or duplicate group members");
        check(probe.packets.getLast() instanceof ClientboundSetPassengersPacket passengers
                && passengers.getVehicle() == host.getId(), "initial passengers out of order");
        var spawned = new HashSet<Integer>();
        var initialized = new HashSet<Integer>();
        var parents = new HashMap<Integer, Integer>();
        for (var packet : probe.packets) {
            if (packet instanceof ClientboundAddEntityPacket add) {
                check(spawned.add(add.getId()), "duplicate spawn");
            } else if (packet instanceof ClientboundSetEntityDataPacket data) {
                check(spawned.contains(data.id()) && initialized.add(data.id()), "unexpected initial metadata");
                checkInvisible(data);
                if (memberIds.contains(data.id())) {
                    check(data.packedItems().size() == 2 && value(data, DisplayAccessor.translation()) != null,
                            "default display should only send translation and shared flags");
                } else {
                    check(data.packedItems().size() == 1, "branch should only send shared flags");
                }
            } else if (packet instanceof ClientboundSetPassengersPacket mount) {
                check(mount.getPassengers().length <= 64, "unbounded fanout");
                for (int child : mount.getPassengers()) {
                    check(spawned.contains(child) && parents.put(child, mount.getVehicle()) == null, "invalid passenger");
                }
            }
        }
        check(spawned.size() == count + Math.ceilDiv(count, 64) && parents.keySet().equals(spawned), "lost members");
        check(initialized.equals(spawned) && spawned.containsAll(memberIds), "missing member or branch metadata");
        for (int child : spawned) {
            int parent = parents.get(child);
            check(parent == host.getId() || parents.get(parent) == host.getId(), "orphan branch");
        }
        if (count == 2048) {
            check(probe.sends >= 2, "large group not split");
        }
        int sends = probe.sends;
        int index = count / 2;
        int id = members.get(index).entityId();
        SynchedEntityData data = group.get(index).getEntityData();
        probe.reset();
        ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        check(memory.isThreadAllocatedMemoryEnabled(), "thread allocation counters not enabled");
        for (int i = 0; i < 200; i++) {
            data.set(DisplayAccessor.height(), (float) (1 - i % 2));
            step(level);
            probe.reset();
        }
        long bytes = memory.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            step(level);
        }
        long staticNanos = System.nanoTime() - start;
        long staticBytes = memory.getCurrentThreadAllocatedBytes() - bytes;
        check(probe.sends == 0, "static group sent a packet");
        bytes = memory.getCurrentThreadAllocatedBytes();
        start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            data.set(DisplayAccessor.height(), (float) (1 - i % 2));
            step(level);
        }
        long changeNanos = System.nanoTime() - start;
        long changeBytes = memory.getCurrentThreadAllocatedBytes() - bytes;
        check(probe.sends == 100 && probe.packets.size() == 100, "expected one packet per change");
        for (Packet<?> packet : probe.packets) {
            check(packet instanceof ClientboundSetEntityDataPacket update && update.id() == id
                    && update.packedItems().size() == 1, "unrelated member/field resent");
        }
        NameTagAPI.LOGGER.info("NAMETAG_BENCH members={} observers=1 initialSends={} ticks=100 "
                        + "staticPackets=0 staticNs={} staticBytes={} oneChangedPackets=100 oneChangedNs={} oneChangedBytes={}",
                count, sends, staticNanos, staticBytes, changeNanos, changeBytes);
        probe.reset();
        clear(host);
        check(probe.removed() == spawned.size(), "large group cleanup leaked members or branches");
    }

    static void checkInvisible(ClientboundSetEntityDataPacket packet) {
        check((value(packet, EntityAccessor.nametagapi$sharedFlags()) & 0x20) != 0,
                "missing invisible flag for virtual entity " + packet.id());
    }

    @SuppressWarnings("unchecked")
    static <T> T value(ClientboundSetEntityDataPacket packet, EntityDataAccessor<T> key) {
        return (T) packet.packedItems().stream().filter(v -> v.id() == key.id()).findFirst().orElseThrow().value();
    }

    static void check(boolean condition, String reason) {
        if (!condition) {
            throw new AssertionError(reason);
        }
    }

    /** Keep the real server listener and outbound mixin. Only replace the network transport. */
    static final class Probe extends Connection {
        final ServerPlayer player;
        final List<Packet<?>> packets = new ArrayList<>();
        int sends;
        boolean countOnly;
        int packetCount;
        int metadataCount;

        Probe(ServerLevel level, String name) {
            this(level, name, UUID.randomUUID());
        }

        Probe(ServerLevel level, String name, UUID uuid) {
            super(PacketFlow.SERVERBOUND);
            MinecraftServer server = level.getServer();
            var profile = new GameProfile(uuid, name);
            this.player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            this.player.connection = new ServerGamePacketListenerImpl(server, this, this.player,
                    CommonListenerCookie.createInitial(profile, false));
            this.reset();
        }

        void join(ServerLevel level) {
            var chunk = level.getChunkAt(player.blockPosition());
            level.addNewPlayer(player);
            player.setChunkTrackingView(ChunkTrackingView.of(player.chunkPosition(), 2));
            var sender = player.connection.chunkSender;
            sender.markChunkPendingToSend(chunk);
            sender.dropChunk(player, player.chunkPosition());
        }

        // Synthetic relationships isolate tag traffic. Pairing order itself is tested via ServerEntity.
        void pair(Entity host) {
            NameTagRegistry.onStartTracking(host, this.player);
        }

        Runnable beforeSend;
        Runnable afterSend;

        @Override
        public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
            Runnable before = this.beforeSend, after = this.afterSend;
            this.beforeSend = this.afterSend = null;
            if (before != null) before.run();
            this.sends++;
            if (packet instanceof ClientboundBundlePacket bundle) {
                int size = 0;
                for (Packet<?> sub : bundle.subPackets()) {
                    check(!(sub instanceof ClientboundBundlePacket), "nested bundle");
                    this.record(sub);
                    size++;
                }
                check(size <= BundlerInfo.BUNDLE_SIZE_LIMIT, "oversized bundle");
            } else {
                this.record(packet);
            }
            if (after != null) after.run();
        }

        private void record(Packet<?> packet) {
            this.packetCount++;
            if (packet instanceof ClientboundSetEntityDataPacket) this.metadataCount++;
            if (!this.countOnly) this.packets.add(packet);
        }

        long count(Class<?> type) {
            return this.packets.stream().filter(type::isInstance).count();
        }

        ClientboundSetEntityDataPacket metadata(int id) {
            return this.packets.stream().filter(ClientboundSetEntityDataPacket.class::isInstance)
                    .map(ClientboundSetEntityDataPacket.class::cast).filter(p -> p.id() == id).findFirst().orElseThrow();
        }

        boolean removedOnly(int id) {
            return removed() == 1 && packets.stream().anyMatch(packet ->
                    packet instanceof ClientboundRemoveEntitiesPacket remove && remove.entityIds().contains(id));
        }

        int removed() {
            return this.packets.stream().filter(ClientboundRemoveEntitiesPacket.class::isInstance)
                    .map(ClientboundRemoveEntitiesPacket.class::cast).mapToInt(p -> p.entityIds().size()).sum();
        }

        void reset() {
            this.beforeSend = this.afterSend = null;
            this.sends = 0;
            this.packetCount = 0;
            this.metadataCount = 0;
            this.packets.clear();
        }
    }
}
