package com.perry.nametagapi.integration;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.api.FollowMode;
import com.perry.nametagapi.api.NameTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.DisplaySource;
import com.perry.nametagapi.impl.NameTagHolder;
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
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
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
    private final NameTagHolder holder;
    private int tick;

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
        NameTags.attach(this.host, List.of(this.displays), GROUP);
        this.holder = NameTagRegistry.ofHolder(this.host);
    }

    private List<WeakReference<?>> benchmark() {
        measure("pair", 1, MEMBERS, () -> {
            for (Probe probe : this.viewers) probe.pair(this.host);
            this.holder.tick(++this.tick);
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
        references.add(new WeakReference<>(this.holder));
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
                // without firing a second disconnect event that could hide missing NameTag cleanup.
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
            this.holder.tick(++this.tick);
        }
    }

    private void alternatingLayouts() {
        // Adjacent viewers use different lifts, as when only teammates see a lower label.
        var raised = new HashSet<ServerPlayer>();
        for (int i = 0; i < this.viewers.length; i += 2) raised.add(this.viewers[i].player);
        var spacer = Identifier.fromNamespaceAndPath("test", "team");
        NameTags.attach(this.host, new NameTag() {
            @Override public Component content(Entity host, ServerPlayer viewer) { return Component.empty(); }
            @Override public int priority(ServerPlayer viewer) { return 1; }
            @Override public boolean isVisible(Entity host, ServerPlayer viewer) { return raised.contains(viewer); }
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
        }, spacer);
        this.holder.tick(++this.tick);
        var high = new Vector3f(0, 1, 0);
        var low = new Vector3f();
        Runnable animate = () -> {
            var next = (this.tick & 1) == 0 ? high : low;
            for (Display display : this.displays) display.getEntityData().set(DisplayAccessor.translation(), next);
            this.holder.tick(++this.tick);
        };
        for (int i = 0; i < 100; i++) animate.run();
        measure("twoLifts", TICKS, MEMBERS, () -> {
            for (int i = 0; i < TICKS; i++) animate.run();
        });
        // Inspect the actual bundles after the timed count-only loop, including the alternate cache hit.
        for (Probe probe : this.viewers) probe.countOnly = false;
        animate.run();
        for (Probe probe : this.viewers) {
            var member = this.holder.displayGroupsFor(probe.player).get(GROUP).getFirst();
            float local = this.displays[0].getEntityData().get(DisplayAccessor.translation()).y();
            float y = value(probe.metadata(member.entityId()), DisplayAccessor.translation()).y();
            check(y == local + member.lift(), "cached bundle leaked another observer's lift");
            probe.reset();
            probe.countOnly = true;
        }
        NameTags.detach(this.host, spacer);
        this.holder.tick(++this.tick);
    }

    private void measure(String phase, int ticks, int changed, Runnable work) {
        for (Probe probe : this.viewers) probe.reset();
        long bytes = MEMORY.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        work.run();
        long elapsed = System.nanoTime() - start;
        bytes = MEMORY.getCurrentThreadAllocatedBytes() - bytes;
        int packets = 0;
        for (Probe probe : this.viewers) {
            check(probe.packets.isEmpty() && probe.metadataCount == changed * ticks, "unexpected metadata count");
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
            check(!this.holder.observers().contains(probe.player) && this.holder.visibleIds(probe.player).length == 0
                    && this.holder.displayGroupsFor(probe.player).isEmpty(), "stale observer");
        }
        for (Probe probe : this.viewers) probe.reset();
        update(1, 1);
        for (int i = 0; i < this.viewers.length; i++) {
            check(this.viewers[i].packetCount == (i < left ? 0 : 1), "delivery after partial teardown");
        }
        NameTags.clear(this.host);
        check(listenerCount() == 0, "listeners retained after clear");
        check(NameTagRegistry.ofHolder(this.host) == null && this.holder.isEmpty() && this.holder.observers().isEmpty(),
                "holder retained after clear");
        for (Probe probe : this.viewers) {
            check(this.holder.visibleIds(probe.player).length == 0 && this.holder.displayGroupsFor(probe.player).isEmpty(),
                    "observer retained after clear");
        }
        // Unsubscribed sources ignore metadata changes. No GC timing or private field names involved.
        for (Display display : this.displays) {
            DisplaySource source = DisplaySource.of(display);
            long before = source.revision();
            display.getEntityData().set(DisplayAccessor.height(), 2f);
            check(source.revision() == before, "subscription retained after clear");
        }
    }

    private static void sharedLayout(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var display = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        Probe a = new Probe(level, "Higher");
        Probe b = new Probe(level, "Lower");
        NameTags.attach(host, new NameTag() {
            @Override public Component content(Entity entity, ServerPlayer player) { return Component.literal("space"); }
            @Override public boolean isVisible(Entity entity, ServerPlayer player) { return player == a.player; }
            @Override public double lineHeight(ServerPlayer player) { return 1; }
        }, Identifier.fromNamespaceAndPath("test", "spacer"));
        NameTags.attach(host, display, GROUP);
        NameTagHolder holder = NameTagRegistry.ofHolder(host);
        a.pair(host);
        b.pair(host);
        a.reset();
        b.reset();
        display.getEntityData().set(DisplayAccessor.translation(), new Vector3f(1, 2, 3));
        holder.tick(1);
        int high = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
        int low = NameTags.displayGroups(host, b.player).get(GROUP).getFirst().entityId();
        float delta = value(a.metadata(high), DisplayAccessor.translation()).y()
                - value(b.metadata(low), DisplayAccessor.translation()).y();
        check(Math.abs(delta - 1f) < 1e-5, "observer-specific lift leaked across templates");
        var replacement = new Probe(level, "Lower", b.player.getUUID());
        replacement.pair(host);
        check(holder.visibleIds(b.player).length == 0, "old connection sees new mount");
        NameTagRegistry.onDisconnect(b.player);
        NameTagRegistry.onStopTracking(host, b.player);
        check(!holder.observers().contains(b.player) && holder.observers().contains(replacement.player)
                && holder.observers().size() == 2, "old session evicted new observer");
        NameTags.clear(host);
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
        var group = DisplayTag.builder().part("a", first).part("b", second).part("c", untouched).build();
        NameTags.attach(host, group, GROUP);
        var holder = NameTagRegistry.ofHolder(host);
        a.pair(host);
        var old = NameTags.displayGroups(host, a.player).get(GROUP);
        a.reset();
        first.getEntityData().set(DisplayAccessor.height(), 1f);
        b.pair(host);
        b.reset();
        first.getEntityData().set(DisplayAccessor.height(), 2f);
        second.getEntityData().set(DisplayAccessor.height(), 3f);
        c.pair(host);
        c.reset();
        holder.tick(1);
        for (var early : List.of(a, b)) {
            check(early.count(ClientboundSetEntityDataPacket.class) == 2
                    && early.count(ClientboundAddEntityPacket.class) == 0
                    && value(early.metadata(old.get(0).entityId()), DisplayAccessor.height()) == 2f
                    && value(early.metadata(old.get(1).entityId()), DisplayAccessor.height()) == 3f,
                    "pairing drained a pending update or resent unrelated members");
            early.reset();
        }
        check(c.packets.isEmpty(), "late observer received duplicate updates");
        // Switching sources of the same type must reset the old non-default height without respawning.
        var fresh = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        NameTags.attach(host, DisplayTag.builder().part("a", fresh).part("b", second).part("c", untouched).build(), GROUP);
        holder.tick(2);
        for (var probe : List.of(a, b, c)) {
            check(probe.packets.size() == 1
                    && value(probe.metadata(old.getFirst().entityId()), DisplayAccessor.height()) == 0f,
                    "source replacement did not reset defaults");
            probe.reset();
        }
        NameTags.attach(host, (DisplayTag) (ignored, observer) -> group.parts(), GROUP);
        holder.tick(3);
        for (var probe : List.of(a, b, c)) {
            check(probe.packets.size() == 1 && NameTags.displayGroups(host, probe.player).get(GROUP).equals(old),
                    "fixed to per-player transition");
            probe.reset();
        }
        NameTags.attach(host, group, GROUP);
        holder.tick(4);
        check(a.packets.isEmpty() && b.packets.isEmpty() && c.packets.isEmpty(), "rejoining shared group");
        NameTags.attach(host, DisplayTag.builder().part("a", fresh).build(), GROUP);
        var intermediate = new Probe(level, "TempGroup");
        intermediate.pair(host);
        NameTags.attach(host, NameTag.simple(Component.literal("transient")), GROUP);
        NameTags.attach(host, group, GROUP);
        var late = new Probe(level, "BackToFirst");
        late.pair(host);
        holder.tick(5);
        check(listenerCount(first, second, untouched, fresh) == 3, "duplicate state after same-tick replacement");
        for (var probe : List.of(a, b, c, intermediate, late)) {
            check(NameTags.displayGroups(host, probe.player).get(GROUP).equals(old), "same-tick replacement changed ids");
            probe.reset();
        }
        second.getEntityData().set(DisplayAccessor.height(), 4f);
        var beforeReplace = new Probe(level, "BeforeReplace");
        beforeReplace.pair(host);
        NameTags.attach(host, DisplayTag.builder().part("a", first).part("b", second).part("c", untouched).build(), GROUP);
        holder.tick(6);
        for (var probe : List.of(a, b, c, intermediate, late)) {
            check(probe.packets.size() == 1 && value(probe.metadata(old.get(1).entityId()), DisplayAccessor.height()) == 4f,
                    "replacing a group after another pairing restarted unrelated members");
        }
        NameTags.clear(host);
    }

    private static void reselectTemplate(ServerLevel level, boolean initiallyHidden) {
        var host = new ArmorStand(level, 0, 64, 0);
        var other = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var text = Component.literal("original");
        template.getEntityData().set(TextDisplayAccessor.text(), text);
        List<DisplayPart> selected = new ArrayList<>();
        NameTags.attach(host, new DisplayTag() {
            @Override public boolean isVisible(Entity entity, ServerPlayer observer) {
                return !initiallyHidden || !selected.isEmpty();
            }
            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer observer) { return selected; }
            @Override public int updateIntervalTicks(ServerPlayer observer) { return initiallyHidden ? 0 : 1; }
        }, GROUP);
        NameTags.attach(other, template, GROUP);
        var a = new Probe(level, "Selecting");
        var b = new Probe(level, "Existing");
        a.pair(host);
        b.pair(other);
        b.reset();
        text.append(" edited");
        selected.add(new DisplayPart("now_visible", template));
        NameTags.invalidate(host, GROUP);
        NameTagRegistry.ofHolder(host).tick(1);
        NameTagRegistry.ofHolder(other).tick(1);
        int id = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
        int otherId = NameTags.displayGroups(other, b.player).get(GROUP).getFirst().entityId();
        check(value(a.metadata(id), TextDisplayAccessor.text()).getString().equals("original edited")
                && value(b.metadata(otherId), TextDisplayAccessor.text()).getString().equals("original edited"),
                "reselected template reused stale metadata, initiallyHidden=" + initiallyHidden);
        if (!initiallyHidden) {
            a.reset();
            b.reset();
            selected.clear();
            NameTagRegistry.ofHolder(host).tick(2);
            text.append(" again");
            NameTags.invalidate(host, GROUP);
            NameTagRegistry.ofHolder(host).tick(3);
            selected.add(new DisplayPart("later", template));
            NameTagRegistry.ofHolder(host).tick(4);
            int late = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
            check(value(a.metadata(late), TextDisplayAccessor.text()).getString().equals("original edited again"),
                    "refresh lost while the group was empty");
        }
        NameTags.clear(host);
        NameTags.clear(other);
    }

    private static void mutableDefaults(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var a = new Probe(level, "BeforeEdit");
        var b = new Probe(level, "AfterEdit");
        NameTags.attach(host, template, GROUP);
        a.pair(host);
        a.reset();
        var text = (MutableComponent) template.getEntityData().get(TextDisplayAccessor.text());
        var tooltip = Component.literal("first");
        text.append("edited").withStyle(style -> style.withHoverEvent(new HoverEvent.ShowText(tooltip)));
        NameTags.invalidate(host, GROUP);
        NameTagRegistry.ofHolder(host).tick(1);
        b.pair(host);
        int id = NameTags.displayGroups(host, a.player).get(GROUP).getFirst().entityId();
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
        NameTags.clear(host);
    }

    private static void reassertTree(ServerLevel level, int count) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Reassert");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayTag.builder();
        for (int i = 0; i < count; i++) group.part("member" + i, template);
        NameTags.attach(host, group.build(), GROUP);
        NameTags.setFollowMode(host, FollowMode.PASSENGER);
        var holder = NameTagRegistry.ofHolder(host);
        probe.pair(host);
        holder.tick(1);
        // Forget every mount. The reassertion alone must reconnect every leaf to the host.
        probe.reset();
        holder.resendPassengers(probe.player);
        var parent = new HashMap<Integer, Integer>();
        for (var packet : probe.packets) {
            var mount = (ClientboundSetPassengersPacket) packet;
            for (int child : mount.getPassengers()) {
                check(parent.put(child, mount.getVehicle()) == null, "duplicate child after reassert");
            }
        }
        check(holder.visibleIds(probe.player).length == count, "missing leaf ids");
        for (int child : holder.visibleIds(probe.player)) {
            int node = child;
            for (int i = 0; i < 3 && parent.containsKey(node); i++) node = parent.get(node);
            check(node == host.getId(), "reassert left a detached passenger subtree");
        }
        NameTags.clear(host);
    }

    private static void rejectedHost(ServerLevel level) {
        var existing = new ArmorStand(level, 0, 64, 0);
        var rejected = new ArmorStand(level, 0, 64, 0);
        rejected.setUUID(existing.getUUID());
        check(level.addFreshEntity(existing), "duplicate UUID fixture");
        try {
            NameTags.attach(existing, NameTag.simple(Component.literal("existing")), GROUP);
            NameTags.attach(rejected, NameTag.simple(Component.literal("rejected")), GROUP);
            check(!level.addFreshEntity(existing), "expected duplicate registration");
            check(!level.addFreshEntity(rejected), "expected rejection");
            var passenger = new ArmorStand(level, 0, 64, 0);
            check(passenger.startRiding(rejected, true, false), "rejected passenger setup");
            NameTags.attach(passenger, NameTag.simple(Component.literal("passenger")), GROUP);
            check(!level.tryAddFreshEntityWithPassengers(rejected) && NameTags.of(passenger).isEmpty(),
                    "rejected passenger retained its tags");
            passenger.stopRiding();
            NameTagRegistry.tick(level.getServer());
            check(NameTagRegistry.ofHolder(rejected) == null && NameTags.of(existing).containsKey(GROUP),
                    "failed spawn retained a holder or cleared a live host");
        } finally {
            NameTags.clear(rejected);
            NameTags.clear(existing);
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
            NameTags.attach(host, NameTag.simple(Component.literal("travel")), GROUP);
            var result = host.teleport(destination);
            NameTagRegistry.tick(level.getServer());
            check(NameTags.of(host).isEmpty(), "old world retained host");
            check(result != null && NameTags.of(result).containsKey(GROUP) != collision, "teleport admission");
            NameTags.clear(result);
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
        var source = DisplaySource.of(template);
        var builder = DisplayTag.builder();
        for (int i = 0; i < 129; i++) builder.part("piece" + i, template);
        var group = builder.build();
        NameTags.attach(host, NameTag.simple(Component.literal("legacy")), GROUP);
        NameTags.setFollowMode(host, FollowMode.POSITION);
        var extra = Identifier.fromNamespaceAndPath("test", "extra");
        NameTags.attach(host, NameTag.simple(Component.literal("extra")), extra);
        for (var probe : probes) probe.pair(host);
        NameTags.attach(host, group, GROUP);
        NameTags.detach(host, extra);
        for (var probe : probes) {
            var before = NameTags.displayGroups(host, probe.player).get(GROUP);
            check(before.size() == 1 && registered.contains(before.getFirst().entityId()), "removed visible text too early");
        }
        NameTagRegistry.tick(level.getServer());
        for (int cycle = 0; cycle < 12; cycle++) {
            for (var probe : probes) {
                NameTagRegistry.onStopTracking(host, probe.player);
                probe.reset();
            }
            check(registered.equals(baseline), "orphan id after text replacement and last observer leaving");
            long version = source.revision();
            template.getEntityData().set(DisplayAccessor.height(), 2f + cycle);
            check(source.revision() == version, "old group remained subscribed");
            for (var probe : probes) probe.pair(host);
        }
        NameTags.clear(host);
        check(registered.equals(baseline), "retained ids after churn");
    }
}
