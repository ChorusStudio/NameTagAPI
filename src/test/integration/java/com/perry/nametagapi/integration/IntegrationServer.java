package com.perry.nametagapi.integration;

import com.mojang.authlib.GameProfile;
import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.api.FollowMode;
import com.perry.nametagapi.api.NameTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.DisplaySource;
import com.perry.nametagapi.impl.NameTagHolder;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import com.sun.management.ThreadMXBean;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import org.joml.Vector3f;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** Run with ./gradlew runIntegrationServer. Captures server packets before serialization. */
@SuppressWarnings("deprecation")
public final class IntegrationServer implements ModInitializer {
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath("test", "group");
    private static final Identifier LABEL = Identifier.fromNamespaceAndPath("test", "label");

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                ServerLevel level = server.overworld();
                source(level);
                lifecycle(level);
                dynamicGroup(level);
                anchor(level);
                AdditionalChecks.run(level);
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

    @SuppressWarnings("unchecked")
    private static void source(ServerLevel level) throws ReflectiveOperationException {
        var text = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var data = text.getEntityData();
        var local = new Vector3f(1, 2, 3);
        data.set(DisplayAccessor.translation(), local);
        data.set(DisplayAccessor.height(), 4f);
        MutableComponent title = Component.literal("A");
        data.set(TextDisplayAccessor.text(), title);

        DisplaySource source = DisplaySource.of(text);
        check(source == DisplaySource.of(text), "same Display must share a source");
        int[] changes = {0};
        Runnable listener = () -> changes[0]++;
        source.subscribe(listener);
        source.subscribe(listener);
        source.unsubscribe(listener);
        long initial = source.revision();
        var full = source.packet(1, 0.5f, -1, true);
        var other = source.packet(2, 1f, -1, true);
        check(value(full, DisplayAccessor.translation()).equals(new Vector3f(1, 2.5f, 3)), "first lift");
        check(value(other, DisplayAccessor.translation()).equals(new Vector3f(1, 3, 3)), "second lift");
        check(local.equals(new Vector3f(1, 2, 3)) && data.isDirty(), "source mutated or dirty consumed");
        check(source.packet(1, 0.5f, initial, false) == null, "unchanged state");
        check(source.packet(1, 1f, initial, true).packedItems().size() == 1, "lift-only diff");

        data.set(DisplayAccessor.height(), 0f);
        check(changes[0] == 1, "listener reference count");
        var reset = source.packet(1, 0.5f, initial, false);
        check(reset.packedItems().size() == 1 && value(reset, DisplayAccessor.height()) == 0f,
                "reset to vanilla default");
        check(source.packet(2, 1f, initial, false).id() == 2, "observer lost pending diff");
        long updated = source.revision();
        Field field = Display.class.getDeclaredField("DATA_TRANSFORMATION_INTERPOLATION_START_DELTA_TICKS_ID");
        field.setAccessible(true);
        var start = (EntityDataAccessor<Integer>) field.get(null);
        data.set(start, data.get(start), true);
        var restart = source.packet(1, 0.5f, updated, false);
        check(restart.packedItems().size() == 1 && value(restart, start).equals(data.get(start)),
                "forced same-value interpolation restart");
        check(source.packet(3, 0.5f, initial, false).packedItems().size() == 2, "missed revision");
        updated = source.revision();
        text.setYRot(90f);
        text.setXRot(45f);
        check(changes[0] == 4 && source.revision() == updated, "rotation-only notification");
        title.append("B");
        source.invalidate();
        var forced = source.packet(1, 0.5f, updated, false);
        check(value(forced, TextDisplayAccessor.text()).getString().equals("AB"), "invalidate in-place text");
        check(value(full, TextDisplayAccessor.text()).getString().equals("A"), "old packet mutated");
        check(forced.packedItems().size() == full.packedItems().size(), "incomplete invalidate");
        source.unsubscribe(listener);
        text.setXRot(0f);
        check(changes[0] == 5, "unsubscribed listener retained");
    }

    private static void lifecycle(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe a = new Probe(level, "ObserverA");
        Probe b = new Probe(level, "ObserverB");
        var block = new Display.BlockDisplay(EntityType.BLOCK_DISPLAY, level);
        var item = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        var text = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        NameTag label = (ignored, observer) -> Component.literal(observer == a.player ? "A" : "B");
        NameTags.attach(host, label, LABEL);
        NameTags.attach(host, DisplayTag.builder().part("block", block).part("item", item).part("text", text)
                .height(0.75).priority(5).build(), GROUP);
        NameTagHolder holder = NameTags.ofHolder(host);
        a.pair(host);
        b.pair(host);
        holder.tick(1);
        for (Probe probe : List.of(a, b)) {
            var slots = NameTags.displayGroups(host, probe.player);
            List<DisplayMember> parts = slots.get(GROUP);
            DisplayMember old = slots.get(LABEL).getFirst();
            check(parts.size() == 3 && parts.get(0).type() == EntityType.BLOCK_DISPLAY
                    && parts.get(1).type() == EntityType.ITEM_DISPLAY && parts.get(2).type() == EntityType.TEXT_DISPLAY,
                    "mixed group members");
            check(parts.getFirst().lift() == parts.getLast().lift()
                    && Math.abs(old.lift() - parts.getFirst().lift() - 0.75) < 1e-6, "group charged height twice");
            check(parts.getFirst().entityId() != block.getId() && !parts.getFirst().uuid().equals(block.getUUID()),
                    "virtual identity reused source");
            check(probe.count(ClientboundAddEntityPacket.class) == 4, "initial spawn count");
            check(value(probe.metadata(old.entityId()), TextDisplayAccessor.text()).getString()
                    .equals(probe == a ? "A" : "B"), "legacy per-observer text");
            check(NameTags.displays(host, probe.player).get(LABEL).entityId() == old.entityId(), "legacy snapshot");
            probe.reset();
        }
        int oldId = NameTags.displayGroups(host, a.player).get(LABEL).getFirst().entityId();
        NameTags.attach(host, NameTag.simple(Component.literal("new")), LABEL);
        holder.tick(2);
        check(a.packets.size() == 1 && value(a.metadata(oldId), TextDisplayAccessor.text()).getString().equals("new"),
                "legacy replace should preserve id");
        a.reset();
        b.reset();
        block.getEntityData().set(DisplayAccessor.height(), 1f);
        holder.tick(3);
        for (Probe probe : List.of(a, b)) {
            int id = NameTags.displayGroups(host, probe.player).get(GROUP).getFirst().entityId();
            check(probe.packets.size() == 1 && value(probe.metadata(id), DisplayAccessor.height()) == 1f,
                    "shared Display change");
            probe.reset();
        }
        item.setYRot(90f);
        holder.tick(4);
        check(a.count(ClientboundMoveEntityPacket.class) == 1 && b.count(ClientboundMoveEntityPacket.class) == 1,
                "rotation packet");
        NameTagRegistry.onStopTracking(host, a.player);
        check(a.removed() == 4 && NameTags.displayGroups(host, a.player).isEmpty(), "unpair cleanup");
        a.reset();
        b.reset();
        block.getEntityData().set(DisplayAccessor.height(), 0f);
        holder.tick(5);
        check(a.packets.isEmpty() && b.packets.size() == 1, "hidden observer received change");
        a.pair(host);
        holder.tick(6);
        int reappeared = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
        check(a.metadata(reappeared).packedItems().stream().noneMatch(v -> v.id() == DisplayAccessor.height().id()),
                "new entity should start with default height on re-pair");
        a.reset();
        NameTags.detach(host, GROUP);
        holder.tick(7);
        check(a.removed() == 3 && NameTags.of(host).size() == 1, "group detach");
        a.reset();
        NameTags.clear(host);
        check(a.removed() == 1 && NameTags.ofHolder(host) == null, "holder cleanup");
    }

    private static void dynamicGroup(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe a = new Probe(level, "DynamicA");
        Probe b = new Probe(level, "DynamicB");
        var first = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var second = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        first.getEntityData().set(TextDisplayAccessor.text(), Component.literal("first"));
        second.getEntityData().set(TextDisplayAccessor.text(), Component.literal("second"));
        List<DisplayPart> parts = new ArrayList<>(List.of(new DisplayPart("icon", first)));
        List<DisplayPart> other = List.of(new DisplayPart("icon", second));
        DisplayTag tag = (ignored, observer) -> observer == a.player ? parts : other;
        NameTags.attach(host, tag, GROUP);
        NameTagHolder holder = NameTags.ofHolder(host);
        a.pair(host);
        b.pair(host);
        int icon = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
        int otherIcon = NameTags.displayGroups(host, b.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(icon), TextDisplayAccessor.text()).getString().equals("first")
                && value(b.metadata(otherIcon), TextDisplayAccessor.text()).getString().equals("second"),
                "per-observer templates");
        a.reset();
        b.reset();
        parts.addFirst(new DisplayPart("extra", new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level)));
        holder.tick(1);
        check(a.count(ClientboundAddEntityPacket.class) == 1 && a.removed() == 0
                && NameTags.displayGroups(host, a.player).get(GROUP).getLast().entityId() == icon, "insert changed old id");
        a.reset();
        parts.set(1, new DisplayPart("icon", new Display.BlockDisplay(EntityType.BLOCK_DISPLAY, level)));
        holder.tick(2);
        check(a.count(ClientboundAddEntityPacket.class) == 1 && a.removed() == 1
                && NameTags.displayGroups(host, a.player).get(GROUP).getLast().entityId() != icon, "type change");
        a.reset();
        parts.clear();
        holder.tick(3);
        check(a.removed() == 2 && NameTags.displayGroups(host, a.player).isEmpty(), "empty group");
        a.reset();
        first.getEntityData().set(TextDisplayAccessor.text(), Component.literal("again"));
        parts.add(new DisplayPart("icon", first));
        holder.tick(4);
        int shown = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(shown), TextDisplayAccessor.text()).getString().equals("again")
                && b.packets.isEmpty(), "reappearance or observer isolation");
        NameTags.clear(host);
    }

    private static void anchor(ServerLevel level) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "Anchor");
        NameTags.attach(host, new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level), GROUP);
        NameTags.setFollowMode(host, FollowMode.POSITION);
        NameTagHolder holder = NameTags.ofHolder(host);
        probe.pair(host);
        int member = NameTags.displayGroups(host, probe.player).get(GROUP).getFirst().entityId();
        var mount = (ClientboundSetPassengersPacket) probe.packets.getLast();
        int anchor = mount.getVehicle();
        check(anchor != host.getId() && mount.getPassengers().length == 1 && mount.getPassengers()[0] == member,
                "anchor passenger lost during packet rewriting");
        probe.reset();
        host.setPos(5, 64, 0);
        holder.tick(1);
        check(probe.packets.size() == 1 && probe.packets.getFirst() instanceof ClientboundEntityPositionSyncPacket move
                && move.id() == anchor, "move anchor only");
        probe.reset();
        NameTags.setFollowMode(host, FollowMode.PASSENGER);
        holder.tick(2);
        check(probe.removed() == 1 && probe.count(ClientboundAddEntityPacket.class) == 0
                && probe.packets.stream().anyMatch(p -> p instanceof ClientboundSetPassengersPacket packet
                && packet.getVehicle() == host.getId() && packet.getPassengers()[0] == member), "switch follow mode");
        NameTags.clear(host);
    }

    private static void benchmark(ServerLevel level, int count) {
        Entity host = new ArmorStand(level, 0, 64, 0);
        Probe probe = new Probe(level, "Benchmark");
        List<Display> group = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            group.add(new Display.BlockDisplay(EntityType.BLOCK_DISPLAY, level));
        }
        NameTags.attach(host, group, GROUP);
        NameTags.setFollowMode(host, FollowMode.PASSENGER);
        NameTagHolder holder = NameTags.ofHolder(host);
        probe.pair(host);
        holder.tick(1);
        check(probe.count(ClientboundSetEntityDataPacket.class) == count, "missing initial group packets");
        check(probe.packets.stream().filter(ClientboundSetEntityDataPacket.class::isInstance)
                .map(ClientboundSetEntityDataPacket.class::cast).allMatch(p -> p.packedItems().size() == 1),
                "default display should only send translation on spawn");
        check(probe.packets.getLast() instanceof ClientboundSetPassengersPacket passengers
                && passengers.getVehicle() == host.getId(), "initial passengers out of order");
        var spawned = new HashSet<Integer>();
        var parents = new HashMap<Integer, Integer>();
        for (var packet : probe.packets) {
            if (packet instanceof ClientboundAddEntityPacket add) {
                check(spawned.add(add.getId()), "duplicate spawn");
            } else if (packet instanceof ClientboundSetPassengersPacket mount) {
                check(mount.getPassengers().length <= 64, "unbounded fanout");
                for (int child : mount.getPassengers()) {
                    check(spawned.contains(child) && parents.put(child, mount.getVehicle()) == null, "invalid passenger");
                }
            }
        }
        check(spawned.size() == count + Math.ceilDiv(count, 64) && parents.keySet().equals(spawned), "lost members");
        for (int child : spawned) {
            int parent = parents.get(child);
            check(parent == host.getId() || parents.get(parent) == host.getId(), "orphan branch");
        }
        if (count == 2048) {
            check(probe.sends >= 2, "large group not split");
        }
        int sends = probe.sends;
        int index = count / 2;
        int id = NameTags.displayGroups(host, probe.player).get(GROUP).get(index).entityId();
        SynchedEntityData data = group.get(index).getEntityData();
        probe.reset();
        ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        check(memory.isThreadAllocatedMemoryEnabled(), "thread allocation counters not enabled");
        for (int i = 0; i < 200; i++) {
            data.set(DisplayAccessor.height(), (float) (1 - i % 2));
            holder.tick(i + 2);
            probe.reset();
        }
        long bytes = memory.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            holder.tick(i + 202);
        }
        long staticNanos = System.nanoTime() - start;
        long staticBytes = memory.getCurrentThreadAllocatedBytes() - bytes;
        check(probe.sends == 0, "static group sent a packet");
        bytes = memory.getCurrentThreadAllocatedBytes();
        start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            data.set(DisplayAccessor.height(), (float) (1 - i % 2));
            holder.tick(i + 302);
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
        NameTags.clear(host);
        check(probe.removed() == spawned.size(), "large group cleanup leaked members or branches");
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

        void pair(Entity host) {
            List<Packet<? super ClientGamePacketListener>> initial = new ArrayList<>();
            NameTagRegistry.onPairingData(host, this.player, initial::add);
            if (!initial.isEmpty()) {
                this.player.connection.send(new ClientboundBundlePacket(initial));
            }
        }

        @Override
        public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
            this.sends++;
            if (packet instanceof ClientboundBundlePacket bundle) {
                if (this.countOnly && bundle.subPackets() instanceof List<?> batch) {
                    check(batch.size() <= BundlerInfo.BUNDLE_SIZE_LIMIT, "oversized bundle");
                    for (int i = 0; i < batch.size(); i++) this.record((Packet<?>) batch.get(i));
                    return;
                }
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

        int removed() {
            return this.packets.stream().filter(ClientboundRemoveEntitiesPacket.class::isInstance)
                    .map(ClientboundRemoveEntitiesPacket.class::cast).mapToInt(p -> p.getEntityIds().size()).sum();
        }

        void reset() {
            this.sends = 0;
            this.packetCount = 0;
            this.metadataCount = 0;
            this.packets.clear();
        }
    }
}
