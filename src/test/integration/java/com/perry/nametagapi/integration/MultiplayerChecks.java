package com.perry.nametagapi.integration;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.api.TextTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.DisplaySource;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import com.sun.management.ThreadMXBean;
import net.fabricmc.fabric.impl.networking.PacketListenerExtensions;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;
import static com.perry.nametagapi.integration.IntegrationServer.value;

/** Server thread only. Count outgoing logical packets without retaining or encoding them. */
final class MultiplayerChecks {
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath("test", "shared_group");
    private static final int MEMBERS = 2048;
    private static final int TICKS = 200;
    private static final int BATCH = 64;
    private static final Float HIGH = 1f, LOW = 0f;
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    private final Display[] displays = new Display[MEMBERS];
    private final Probe[] viewers;
    private final Entity host;
    private final ServerLevel level;
    private boolean raised;

    static void run(ServerLevel level) {
        var single = new MultiplayerChecks(level, 1).benchmark();
        var multi = new MultiplayerChecks(level, 16).benchmark();
        // Diagnostic only. A JVM may ignore explicit GC, so correctness assertions use registry counts.
        System.gc();
        NameTagAPI.LOGGER.info("NAMETAG_GC singleRemaining={} multiRemaining={} sampled={}",
                single.stream().filter(ref -> !ref.refersTo(null)).count(),
                multi.stream().filter(ref -> !ref.refersTo(null)).count(), single.size() + multi.size());
        sharedLayout(level);
        joiningBetweenUpdates(level);
        churn(level);
        reselectTemplate(level, false);
        mutableDefaults(level);
        reselectTemplate(level, true);
        reassertTree(level, 65);
        reassertTree(level, 4097);
        rejectedHost(level);
        teleportHost(level);
    }

    private MultiplayerChecks(ServerLevel level, int observers) {
        this.host = new ArmorStand(level, 0, 64, 0);
        this.viewers = new Probe[observers];
        for (int i = 0; i < observers; i++) {
            this.viewers[i] = new Probe(level, "Viewer" + i);
            this.viewers[i].countOnly = true;
        }
        for (int i = 0; i < MEMBERS; i++) {
            this.displays[i] = new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, level);
        }
        NameTags.attach(this.host, GROUP, List.of(this.displays));
        this.level = level;
    }

    private List<WeakReference<?>> benchmark() {
        measure("pair", 1, MEMBERS, () -> {
            for (Probe probe : this.viewers) probe.pair(this.host);
            step(this.level);
        });
        check(listenerCount() == MEMBERS, "fixed group duplicated subscriptions per observer");
        for (int changed : new int[]{0, 1, BATCH, MEMBERS}) {
            update(100, changed);
            measure("update", TICKS, changed, () -> update(TICKS, changed));
        }
        if (this.viewers.length > 1) alternatingLayouts();
        cleanup();
        releasePlayerCaches();
        List<WeakReference<?>> references = new ArrayList<>();
        references.add(new WeakReference<>(this.host));
        for (Probe viewer : this.viewers) references.add(new WeakReference<>(viewer.player));
        for (Display display : this.displays) references.add(new WeakReference<>(display));
        return references;
    }

    // Probe constructs ServerPlayers without logging in. Reproduce the parts of PlayerList.remove
    // that release vanilla references, without saving mock players into the integration world.
    private void releasePlayerCaches() {
        try {
            var players = ((ServerLevel) this.host.level()).getServer().getPlayerList();
            for (Probe probe : this.viewers) {
                // The mock transport never closes a Netty channel. End Fabric's channel registration
                // without firing a second disconnect event that could hide missing TextTag cleanup.
                ((PacketListenerExtensions) probe.player.connection).getAddon().endSession();
                probe.player.getAdvancements().clearTriggers();
            }
            for (String name : List.of("advancements", "stats")) {
                var field = PlayerList.class.getDeclaredField(name);
                field.setAccessible(true);
                var map = (Map<?, ?>) field.get(players);
                for (Probe probe : this.viewers) map.remove(probe.player.getUUID());
            }
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private void update(int ticks, int changed) {
        for (int i = 0; i < ticks; i++) {
            Float height = (i & 1) == 0 ? HIGH : LOW;
            for (int j = 0; j < changed; j++) {
                this.displays[changed == MEMBERS ? j : j * (MEMBERS / BATCH)].getEntityData().set(DisplayAccessor.height(), height);
            }
            step(this.level);
        }
    }

    private void alternatingLayouts() {
        // Adjacent viewers use different lifts, as when only teammates see a lower label.
        var raised = new HashSet<ServerPlayer>();
        for (int i = 0; i < this.viewers.length; i += 2) raised.add(this.viewers[i].player);
        var spacer = Identifier.fromNamespaceAndPath("test", "team");
        NameTags.attach(this.host, spacer, new TextTag() {
            @Override public Component content(Entity host, ServerPlayer viewer) { return Component.empty(); }
            @Override public int priority(ServerPlayer viewer) { return 1; }
            @Override public boolean isVisible(Entity host, ServerPlayer viewer) { return raised.contains(viewer); }
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
        });
        step(this.level);
        var high = new Vector3f(0, 1, 0);
        var low = new Vector3f();
        Runnable animate = () -> {
            this.raised = !this.raised;
            var next = this.raised ? high : low;
            for (Display display : this.displays) display.getEntityData().set(DisplayAccessor.translation(), next);
            step(this.level);
        };
        for (int i = 0; i < 100; i++) animate.run();
        measure("twoLifts", TICKS, MEMBERS, () -> {
            for (int i = 0; i < TICKS; i++) animate.run();
        });
        // Inspect the actual bundles after the timed count-only loop, including both heights.
        for (Probe probe : this.viewers) probe.countOnly = false;
        animate.run();
        for (Probe probe : this.viewers) {
            var member = NameTags.visible(this.host, probe.player).get(GROUP).getFirst();
            float local = this.displays[0].getEntityData().get(DisplayAccessor.translation()).y();
            float y = value(probe.metadata(member.entityId()), DisplayAccessor.translation()).y();
            check(y == local + member.lift(), "bundle leaked another observer's lift");
            probe.reset();
            probe.countOnly = true;
        }
        NameTags.detach(this.host, spacer);
        step(this.level);
    }

    private void measure(String phase, int ticks, int changed, Runnable work) {
        for (Probe probe : this.viewers) probe.reset();
        long bytes = MEMORY.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        work.run();
        long elapsed = System.nanoTime() - start;
        bytes = MEMORY.getCurrentThreadAllocatedBytes() - bytes;
        int packets = 0;
        // The 2048-member fixture also spawns one layer of invisible passenger branches.
        int expectedMetadata = changed * ticks + (phase.equals("pair") ? Math.ceilDiv(MEMBERS, 64) : 0);
        for (Probe probe : this.viewers) {
            check(probe.packets.isEmpty() && probe.metadataCount == expectedMetadata, "unexpected metadata count");
            if (!phase.equals("pair")) check(probe.packetCount == probe.metadataCount, "unrelated packets");
            packets += probe.packetCount;
        }
        NameTagAPI.LOGGER.info("NAMETAG_MULTI members={} observers={} phase={} ticks={} changed={} packets={} ns={} bytes={} listeners={}",
                MEMBERS, this.viewers.length, phase, ticks, changed, packets, elapsed, bytes, listenerCount());
    }

    /** Count distinct callbacks outside the timed section. */
    private int listenerCount() {
        return listenerCount(this.displays);
    }

    private static int listenerCount(Display... displays) {
        try {
            Field field = DisplaySource.class.getDeclaredField("listeners");
            field.setAccessible(true);
            int count = 0;
            for (Display display : displays) {
                var listeners = (Map<?, ?>) field.get(DisplaySource.of(display));
                if (listeners != null) count += listeners.size();
            }
            return count;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("cannot inspect DisplaySource subscriptions", error);
        }
    }

    private void cleanup() {
        int left = this.viewers.length / 2;
        for (int i = 0; i < left; i++) {
            Probe probe = this.viewers[i];
            probe.reset();
            if (i % 2 == 0) NameTagRegistry.onStopTracking(this.host, probe.player);
            else NameTagRegistry.onDisconnect(probe.player);
            check((probe.sends == 0) == (i % 2 != 0), "unpair/disconnect packet mismatch");
            check(NameTags.visible(this.host, probe.player).isEmpty(), "stale observer");
        }
        for (Probe probe : this.viewers) probe.reset();
        update(1, 1);
        for (int i = 0; i < this.viewers.length; i++) {
            check(this.viewers[i].packetCount == (i < left ? 0 : 1), "delivery after partial teardown");
        }
        clear(this.host);
        check(listenerCount() == 0, "listeners retained after clear");
        check(NameTags.tags(this.host).isEmpty(), "host retained after clear");
        for (Probe probe : this.viewers) {
            check(NameTags.visible(this.host, probe.player).isEmpty(),
                    "observer retained after clear");
        }
        // Mutating a released source must not wake the registry or reach old viewers.
        for (Probe viewer : this.viewers) viewer.reset();
        for (Display display : this.displays) display.getEntityData().set(DisplayAccessor.height(), 2f);
        step(this.level);
        for (Probe viewer : this.viewers) check(viewer.sends == 0, "delivery after clear");
    }

    private static void sharedLayout(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var display = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        Probe a = new Probe(level, "Higher");
        Probe b = new Probe(level, "Lower");
        NameTags.attach(host, Identifier.fromNamespaceAndPath("test", "spacer"), new TextTag() {
            @Override public Component content(Entity entity, ServerPlayer player) { return Component.literal("space"); }
            @Override public boolean isVisible(Entity entity, ServerPlayer player) { return player == a.player; }
            @Override public double lineHeight(ServerPlayer player) { return 1; }
        });
        NameTags.attach(host, GROUP, display);

        a.pair(host);
        b.pair(host);
        step(level);
        a.reset();
        b.reset();
        display.getEntityData().set(DisplayAccessor.translation(), new Vector3f(1, 2, 3));
        step(level);
        int high = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        int low = NameTags.visible(host, b.player).get(GROUP).getFirst().entityId();
        float delta = value(a.metadata(high), DisplayAccessor.translation()).y()
                - value(b.metadata(low), DisplayAccessor.translation()).y();
        check(Math.abs(delta - 1f) < 1e-5, "observer-specific lift leaked across templates");
        var replacement = new Probe(level, "Lower", b.player.getUUID());
        replacement.pair(host);
        check(NameTags.visible(host, b.player).isEmpty(), "old connection sees new mount");
        NameTagRegistry.onDisconnect(b.player);
        NameTagRegistry.onStopTracking(host, b.player);
        step(level);
        check(NameTags.visible(host, b.player).isEmpty() && !NameTags.visible(host, replacement.player).isEmpty()
                && !NameTags.visible(host, a.player).isEmpty(), "old session evicted new observer");
        clear(host);
    }

    /** A stays paired while B and C join after different writes within the same server tick. */
    private static void joiningBetweenUpdates(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var first = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var second = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var untouched = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var a = new Probe(level, "Early");
        var b = new Probe(level, "Middle");
        var c = new Probe(level, "Late");
        var group = DisplayGroup.builder().part("a", first).part("b", second).part("c", untouched).build();
        NameTags.attach(host, GROUP, group);

        a.pair(host);
        step(level);
        var old = NameTags.visible(host, a.player).get(GROUP);
        a.reset();
        first.getEntityData().set(DisplayAccessor.height(), 1f);
        b.pair(host);
        first.getEntityData().set(DisplayAccessor.height(), 2f);
        second.getEntityData().set(DisplayAccessor.height(), 3f);
        c.pair(host);
        check(b.sends == 0 && c.sends == 0, "early pairing send");
        step(level);
        var probes = List.of(a, b, c);
        for (var probe : probes) {
            var members = NameTags.visible(host, probe.player).get(GROUP);
            check(probe.metadataCount == (probe == a ? 2 : 3)
                    && probe.count(ClientboundAddEntityPacket.class) == (probe == a ? 0 : 3)
                    && value(probe.metadata(members.get(0).entityId()), DisplayAccessor.height()) == 2f
                    && value(probe.metadata(members.get(1).entityId()), DisplayAccessor.height()) == 3f,
                    "pairing drained a pending update or resent unrelated members");
            if (probe == a) check(probe.packetCount == 2 && a.metadata(members.getFirst().entityId()).packedItems().size() == 1,
                    "early viewer got extra fields or rotation");
            probe.reset();
        }
        step(level);
        for (var probe : probes) check(probe.sends == 0, "late observer received duplicate updates");
        // Switching sources of the same type must reset the old non-default height without respawning.
        var fresh = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("a", fresh).part("b", second).part("c", untouched).build());
        step(level);
        for (var probe : List.of(a, b, c)) {
            check(probe.packets.size() == 2 && probe.packets.getLast() instanceof ClientboundMoveEntityPacket
                    && value(probe.metadata(old.getFirst().entityId()), DisplayAccessor.height()) == 0f,
                    "source replacement did not reset defaults");
            probe.reset();
        }
        NameTags.attach(host, GROUP, (DisplayTag) (ignored, observer) -> group.parts());
        step(level);
        for (var probe : List.of(a, b, c)) {
            check(probe.packets.size() == 2 && probe.packets.getLast() instanceof ClientboundMoveEntityPacket
                    && NameTags.visible(host, probe.player).get(GROUP).equals(old),
                    "fixed to per-player transition");
            probe.reset();
        }
        NameTags.attach(host, GROUP, group);
        step(level);
        check(a.packets.isEmpty() && b.packets.isEmpty() && c.packets.isEmpty(), "rejoining shared group");
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("a", fresh).build());
        var intermediate = new Probe(level, "TempGroup");
        intermediate.pair(host);
        NameTags.attach(host, GROUP, Component.literal("transient"));
        NameTags.attach(host, GROUP, group);
        var late = new Probe(level, "BackToFirst");
        late.pair(host);
        step(level);
        check(listenerCount(first, second, untouched, fresh) == 3, "duplicate state after same-tick replacement");
        for (var probe : List.of(a, b, c, intermediate, late)) {
            check(NameTags.visible(host, probe.player).get(GROUP).equals(old), "same-tick replacement changed ids");
            probe.reset();
        }
        second.getEntityData().set(DisplayAccessor.height(), 4f);
        var beforeReplace = new Probe(level, "BeforeReplace");
        beforeReplace.pair(host);
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("a", first).part("b", second).part("c", untouched).build());
        step(level);
        for (var probe : List.of(a, b, c, intermediate, late)) {
            check(probe.packets.size() == 1 && value(probe.metadata(old.get(1).entityId()), DisplayAccessor.height()) == 4f,
                    "replacing a group after another pairing restarted unrelated members");
        }
        clear(host);
    }

    private static void reselectTemplate(ServerLevel level, boolean initiallyHidden) {
        var host = new ArmorStand(level, 0, 64, 0);
        var other = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var text = Component.literal("original");
        template.getEntityData().set(TextDisplayAccessor.text(), text);
        List<DisplayPart> selected = new ArrayList<>();
        NameTags.attach(host, GROUP, new DisplayTag() {
            @Override public boolean isVisible(Entity entity, ServerPlayer observer) {
                return !initiallyHidden || !selected.isEmpty();
            }
            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer observer) { return selected; }
            @Override public int updateIntervalTicks(ServerPlayer observer) { return 0; }
        });
        NameTags.attach(other, GROUP, template);
        var a = new Probe(level, "Selecting");
        var b = new Probe(level, "Existing");
        a.pair(host);
        b.pair(other);
        step(level);
        b.reset();
        for (int i = 0; i < 11; ++i) step(level);
        selected.add(new DisplayPart("now_visible", template));
        NameTags.invalidateTag(host, GROUP);
        step(level);
        int id = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        int otherId = NameTags.visible(other, b.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(id), TextDisplayAccessor.text()).getString().equals("original") && b.sends == 0,
                "reselection invalidated another host");
        a.reset();
        text.append(" edited");
        NameTags.invalidateTemplate(template);
        NameTags.invalidateTemplate(template);
        step(level);
        check(value(a.metadata(id), TextDisplayAccessor.text()).getString().equals("original edited")
                && value(b.metadata(otherId), TextDisplayAccessor.text()).getString().equals("original edited")
                && a.metadataCount == 1 && b.metadataCount == 1, "template refresh missed a subscriber");
        a.reset();
        b.reset();
        selected.clear();
        NameTags.invalidateTag(host, GROUP);
        step(level);
        check(a.removed() == 1 && b.sends == 0, "empty or hidden dynamic group");
        clear(host);
        clear(other);
    }

    private static void mutableDefaults(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var a = new Probe(level, "BeforeEdit");
        var b = new Probe(level, "AfterEdit");
        NameTags.attach(host, GROUP, template);
        a.pair(host);
        step(level);
        a.reset();
        var text = (MutableComponent) template.getEntityData().get(TextDisplayAccessor.text());
        var tooltip = Component.literal("first");
        text.append("edited").withStyle(style -> style.withHoverEvent(new HoverEvent.ShowText(tooltip)));
        NameTags.invalidateTemplate(template);
        step(level);
        b.pair(host);
        step(level);
        int id = NameTags.visible(host, a.player).get(GROUP).getFirst().entityId();
        for (var probe : List.of(a, b)) {
            var packet = probe.metadata(id);
            check(packet.packedItems().stream().anyMatch(v -> v.id() == TextDisplayAccessor.text().id())
                    && value(packet, TextDisplayAccessor.text()).getString().equals("edited"),
                    "late pairing skipped in-place edit of default text");
        }
        tooltip.append(" changed");
        var sent = value(a.metadata(id), TextDisplayAccessor.text());
        check(sent.getStyle().getHoverEvent() instanceof HoverEvent.ShowText hover
                && hover.value().getString().equals("first"), "queued hover text changed after send");
        clear(host);
    }

    private static void reassertTree(ServerLevel level, int count) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Reassert");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayGroup.builder();
        for (int i = 0; i < count; i++) group.part("member" + i, template);
        NameTags.attach(host, GROUP, group.build());
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);

        probe.pair(host);
        step(level);
        // Forget every mount. The reassertion alone must reconnect every leaf to the host.
        probe.reset();
        int previous = NameTagConfig.REASSERT_INTERVAL_TICKS;
        try {
            NameTagConfig.REASSERT_INTERVAL_TICKS = 1;
            step(level);
        } finally {
            NameTagConfig.REASSERT_INTERVAL_TICKS = previous;
        }
        var parent = new HashMap<Integer, Integer>();
        for (var packet : probe.packets) {
            var mount = (ClientboundSetPassengersPacket) packet;
            for (int child : mount.getPassengers()) {
                check(parent.put(child, mount.getVehicle()) == null, "duplicate child after reassert");
            }
        }
        var members = NameTags.visible(host, probe.player).get(GROUP);
        check(members.size() == count, "missing leaf ids");
        for (var member : members) {
            int node = member.entityId();
            for (int i = 0; i < 3 && parent.containsKey(node); i++) node = parent.get(node);
            check(node == host.getId(), "reassert left a detached passenger subtree");
        }
        clear(host);
    }

    private static void rejectedHost(ServerLevel level) {
        var existing = new ArmorStand(level, 0, 64, 0);
        var rejected = new ArmorStand(level, 0, 64, 0);
        rejected.setUUID(existing.getUUID());
        check(level.addFreshEntity(existing), "duplicate UUID fixture");
        try {
            NameTags.attach(existing, GROUP, Component.literal("existing"));
            NameTags.attach(rejected, GROUP, Component.literal("rejected"));
            check(!level.addFreshEntity(existing), "expected duplicate registration");
            check(!level.addFreshEntity(rejected), "expected rejection");
            var passenger = new ArmorStand(level, 0, 64, 0);
            check(passenger.startRiding(rejected, true, false), "rejected passenger setup");
            NameTags.attach(passenger, GROUP, Component.literal("passenger"));
            check(!level.tryAddFreshEntityWithPassengers(rejected) && NameTags.tags(passenger).isEmpty(),
                    "rejected passenger retained its tags");
            passenger.stopRiding();
            step(level);
            check(NameTags.tags(rejected).isEmpty() && NameTags.tags(existing).containsKey(GROUP),
                    "failed spawn retained a holder or cleared a live host");
        } finally {
            clear(rejected);
            clear(existing);
            existing.discard();
        }
    }

    private static void teleportHost(ServerLevel level) {
        var nether = level.getServer().getLevel(Level.NETHER);
        var destination = new TeleportTransition(nether, new Vec3(0, 64, 0), Vec3.ZERO, 0, 0, entity -> {});
        for (boolean collision : new boolean[]{false, true}) {
            var host = new ArmorStand(level, 0, 64, 0);
            var conflict = new ArmorStand(nether, 0, 64, 0);
            conflict.setUUID(host.getUUID());
            if (collision) check(nether.addFreshEntity(conflict), "teleport collision setup");
            check(level.addFreshEntity(host), "teleport setup");
            NameTags.attach(host, GROUP, Component.literal("travel"));
            var result = host.teleport(destination);
            step(level);
            check(NameTags.tags(host).isEmpty(), "old world retained host");
            check(result != null && NameTags.tags(result).containsKey(GROUP) != collision, "teleport admission");
            clear(result);
            if (collision) conflict.discard();
            else result.discard();
        }
    }

    /** Repeated tracking churn must return to the initial id and subscription counts. */
    private static void churn(ServerLevel level) {
        Set<?> registered;
        try {
            var ids = NameTagRegistry.class.getDeclaredField("FAKE_IDS");
            ids.setAccessible(true);
            registered = (Set<?>) ids.get(null);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
        var baseline = Set.copyOf(registered);
        var host = new ArmorStand(level, 0, 64, 0);
        var probes = List.of(new Probe(level, "Left"), new Probe(level, "Right"));
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var builder = DisplayGroup.builder();
        for (int i = 0; i < 129; i++) builder.part("piece" + i, template);
        var group = builder.build();
        NameTags.attach(host, GROUP, Component.literal("legacy"));
        NameTagRegistry.setFollowMode(host, FollowMode.POSITION);
        var extra = Identifier.fromNamespaceAndPath("test", "extra");
        NameTags.attach(host, extra, Component.literal("extra"));
        for (var probe : probes) probe.pair(host);
        step(level);
        NameTags.attach(host, GROUP, group);
        NameTags.detach(host, extra);
        for (var probe : probes) {
            var before = NameTags.visible(host, probe.player).get(GROUP);
            check(before.size() == 1 && registered.contains(before.getFirst().entityId()), "removed visible text too early");
        }
        step(level);
        for (int cycle = 0; cycle < 12; cycle++) {
            for (var probe : probes) {
                NameTagRegistry.onStopTracking(host, probe.player);
                probe.reset();
            }
            check(registered.equals(baseline), "orphan id after text replacement and last observer leaving");
            template.getEntityData().set(DisplayAccessor.height(), 2f + cycle);
            check(listenerCount(template) == 0, "old group remained subscribed");
            for (var probe : probes) probe.pair(host);
            step(level);
        }
        clear(host);
        check(registered.equals(baseline), "retained ids after churn");
    }
}
