package com.perry.nametagapi.integration;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.DisplayAccessor;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;
import static com.perry.nametagapi.integration.IntegrationServer.value;

/** Trigger nested sends at the connection boundary and replay packets in transport order. */
final class DeliveryChecks {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("test", "delivery");

    static void run(ServerLevel level) {
        nestedPassenger(level);
        interrupt(level, false);
        interrupt(level, true);
        sharedUpdates(level);
    }

    private static void nestedPassenger(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var rider = new ArmorStand(level, 0, 64, 0);
        check(rider.startRiding(host, true, false), "nested passenger setup");
        var probe = new Probe(level, "Nested");
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        NameTags.attach(host, ID, template);
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);
        probe.pair(host);
        Runnable vanilla = () -> {
            check(NameTags.visible(host, probe.player).isEmpty(), "premature snapshot in nested send");
            probe.player.connection.send(new ClientboundSetPassengersPacket(host));
            var packet = (ClientboundSetPassengersPacket) probe.packets.getLast();
            check(Arrays.equals(packet.getPassengers(), new int[]{rider.getId()}), "premature passenger publication");
        };
        probe.beforeSend = vanilla;
        probe.afterSend = vanilla;
        step(level);
        int member = NameTags.visible(host, probe.player).get(ID).getFirst().entityId();
        int[] expected = {rider.getId(), member};
        check(probe.count(ClientboundSetPassengersPacket.class) >= 4
                        && probe.packets.getLast() instanceof ClientboundSetPassengersPacket last
                        && last.getVehicle() == host.getId() && Arrays.equals(last.getPassengers(), expected),
                "ordinary nested packet displaced final mount");
        probe.reset();
        int previous = NameTagConfig.REASSERT_INTERVAL_TICKS;
        try {
            NameTagConfig.REASSERT_INTERVAL_TICKS = 1;
            probe.afterSend = () -> NameTagRegistry.onStopTracking(host, probe.player);
            step(level);
        } finally {
            NameTagConfig.REASSERT_INTERVAL_TICKS = previous;
        }
        check(probe.removed() == 1 && NameTags.visible(host, probe.player).isEmpty(), "reassert resurrected viewer");
        probe.reset();
        probe.player.connection.send(new ClientboundSetPassengersPacket(host));
        var mount = (ClientboundSetPassengersPacket) probe.packets.getLast();
        check(Arrays.equals(mount.getPassengers(), new int[]{rider.getId()}), "stale published passengers");
        rider.stopRiding();
        clear(host);
    }

    private static void interrupt(ServerLevel level, boolean middle) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Interrupt");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayGroup.builder();
        int count = BundlerInfo.BUNDLE_SIZE_LIMIT + 64;
        for (int i = 0; i < count; i++) group.part("part" + i, template);
        NameTags.attach(host, ID, group.build());
        NameTagRegistry.setFollowMode(host, FollowMode.POSITION);
        probe.pair(host);
        Runnable stop = () -> {
            check(NameTags.visible(host, probe.player).isEmpty(), "partial bundle became visible");
            NameTagRegistry.onStopTracking(host, probe.player);
        };
        probe.afterSend = middle ? () -> probe.afterSend = stop : stop;
        step(level);
        var ids = new HashSet<Integer>();
        int generated = 0;
        for (var packet : probe.packets) {
            if (packet instanceof ClientboundAddEntityPacket add) {
                check(ids.add(add.getId()), "repeated add");
                generated++;
            } else if (packet instanceof ClientboundRemoveEntitiesPacket remove) {
                for (int id : remove.entityIds()) check(ids.remove(id), "unspawned identity removed");
            }
        }
        check(generated > 0 && generated < count && ids.isEmpty() && NameTags.visible(host, probe.player).isEmpty(),
                "stopped bundle continued or leaked virtual entities");
        probe.reset();
        step(level);
        check(probe.sends == 0, "stale work after stop");
        clear(host);
    }

    private static void sharedUpdates(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level) {
            int reads;

            @Override public float getYRot() {
                reads++;
                return super.getYRot();
            }
        };
        var probe = new Probe(level, "Capture");
        NameTags.attach(host, ID, DisplayGroup.builder().part("one", template).part("two", template).build());
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);
        probe.pair(host);
        step(level);
        var members = NameTags.visible(host, probe.player).get(ID);
        probe.reset();
        template.reads = 0;
        template.getEntityData().set(DisplayAccessor.height(), 2f);
        // A nested vanilla bundle must still pick up the committed passengers during a metadata-only send.
        probe.afterSend = () -> probe.player.connection.send(
                new ClientboundBundlePacket(List.of(new ClientboundSetPassengersPacket(host))));
        step(level);
        check(template.reads == 1 && probe.metadataCount == 2, "shared update did not capture once");
        check(probe.packets.getLast() instanceof ClientboundSetPassengersPacket mount
                && Arrays.equals(mount.getPassengers(), new int[]{members.getFirst().entityId(), members.getLast().entityId()}),
                "metadata bundle suppressed nested passenger merge");
        clear(host);
    }

    static void failedSend(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var probes = List.of(new Probe(level, "Sent"), new Probe(level, "Failed"), new Probe(level, "Skipped"));
        for (var probe : probes) {
            probe.player.setPos(0, 64, 0);
            probe.join(level);
        }
        try {
            check(level.addFreshEntity(host), "failed-send host setup");
            check(NameTagRegistry.trackedPlayers(host).size() == probes.size(), "missing recovery viewers");
            NameTags.attach(host, ID, template);
            recover(level, host, template, probes);
        } finally {
            clear(host);
            host.discard();
            for (var probe : probes) level.removePlayerImmediately(probe.player, Entity.RemovalReason.DISCARDED);
        }
    }

    private static void recover(ServerLevel level, ArmorStand host, Display template, List<Probe> probes) {
        step(level);
        var failure = new IllegalStateException("simulated connection failure");
        int[] sends = {0};
        for (var probe : probes) {
            probe.reset();
            probe.afterSend = () -> {
                if (++sends[0] == 2) {
                    NameTags.detach(host, ID);
                    throw failure;
                }
            };
        }
        template.getEntityData().set(DisplayAccessor.height(), 2f);
        try {
            step(level);
            throw new AssertionError("send exception swallowed");
        } catch (RuntimeException error) {
            Throwable cause = error;
            while (cause != null && cause != failure) cause = cause.getCause();
            check(cause == failure && sends[0] == 2, "original failure lost or send continued");
        }
        for (var probe : probes) {
            probe.reset();
            check(NameTags.visible(host, probe.player).isEmpty()
                    && !NameTags.playTotemEffect(host, probe.player, ID, "main"), "uncertain state still exposed");
        }
        step(level);
        check(NameTags.tags(host).containsKey(ID), "failed round replayed a queued detach");
        for (var probe : probes) {
            int id = NameTags.visible(host, probe.player).get(ID).getFirst().entityId();
            check(probe.removed() == 1 && probe.count(ClientboundAddEntityPacket.class) == 1
                    && probe.packets.getFirst() instanceof ClientboundRemoveEntitiesPacket
                    && value(probe.metadata(id), DisplayAccessor.height()) == 2f, "failed delivery did not rebuild");
            probe.reset();
        }
        step(level);
        for (var probe : probes) check(probe.sends == 0, "residual traffic after recovery");
    }
}
