package com.perry.nametagapi.integration;

import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.api.TextTag;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.ArmorStand;

import java.util.List;

import static com.perry.nametagapi.integration.IntegrationServer.*;

final class MutationChecks {
    private static final Identifier A = Identifier.fromNamespaceAndPath("first", "title");
    private static final Identifier B = Identifier.fromNamespaceAndPath("second", "title");
    private static final Identifier C = Identifier.fromNamespaceAndPath("first", "extra");

    static void run(ServerLevel level) {
        replaceAndReattach(level);
        crossHost(level);
        sharedTemplate(level);
        refreshAndEffects(level);
        lifecycle(level);
        reentrantApplication(level);
    }

    private static int id(Entity host, Probe p, Identifier key) {
        return NameTags.visible(host, p.player).get(key).getFirst().entityId();
    }

    private static void replaceAndReattach(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var first = new Probe(level, "Writer");
        var second = new Probe(level, "Reader");
        int[] calls = {0};
        TextTag result = (ignoredHost, ignoredViewer) -> Component.literal("result");
        NameTags.attach(host, A, (entity, viewer) -> {
            calls[0]++;
            NameTags.attach(entity, A, Component.literal("intermediate"));
            NameTags.attach(entity, A, result);
            NameTags.detach(entity, B);
            NameTags.attach(entity, B, result);
            NameTags.attach(entity, C, result);
            NameTags.detach(entity, C);
            check(NameTags.tags(entity).get(A) != result && !NameTags.tags(entity).containsKey(C),
                    "queued changes leaked into definitions");
            return Component.literal("original");
        });
        NameTags.attach(host, B, Component.literal("retire"));
        first.pair(host);
        second.pair(host);
        step(level);
        check(calls[0] == 2 && NameTags.tags(host).get(A) == result && NameTags.tags(host).size() == 2,
                "callback writes were rejected, repeated or reordered");
        int keep = id(host, first, A);
        int retire = id(host, first, B);
        for (var p : List.of(first, second)) {
            check(value(p.metadata(keep), TextDisplayAccessor.text()).getString().equals("original")
                    && id(host, p, B) == retire && !NameTags.playTotemEffect(host, p.player, B),
                    "mixed generations during settlement");
            p.reset();
        }
        step(level);
        for (var p : List.of(first, second)) {
            check(id(host, p, A) == keep && id(host, p, B) != retire && p.removedOnly(retire)
                    && value(p.metadata(keep), TextDisplayAccessor.text()).getString().equals("result"),
                    "replacement and reattachment lost their distinct identities");
        }
        clear(host);
    }

    // Whichever host runs first, its write must not change the other host's current layout.
    private static void crossHost(ServerLevel level) {
        var left = new ArmorStand(level, 0, 64, 0);
        var right = new ArmorStand(level, 0, 64, 0);
        var p = new Probe(level, "Cross");
        for (var host : List.of(left, right)) {
            NameTags.attach(host, A, (entity, viewer) -> {
                var other = entity == left ? right : left;
                NameTags.detach(other, A);
                NameTags.attach(other, B, Component.literal("replacement"));
                return Component.literal("original");
            });
            p.pair(host);
        }
        step(level);
        for (var host : List.of(left, right)) {
            check(NameTags.visible(host, p.player).containsKey(A) && NameTags.tags(host).containsKey(B),
                    "cross-host result depended on traversal order");
        }
        step(level);
        for (var host : List.of(left, right)) {
            check(NameTags.visible(host, p.player).containsKey(B) && !NameTags.visible(host, p.player).containsKey(A),
                    "cross-host change did not reach next layout");
            clear(host);
        }
    }

    private static void sharedTemplate(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var first = new Probe(level, "First");
        var last = new Probe(level, "Last");
        var template = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        NameTags.attach(host, A, template);
        first.pair(host);
        last.pair(host);
        step(level);
        first.reset();
        last.reset();
        NameTags.attach(host, B, (entity, viewer) -> {
            template.setText(Component.literal(viewer == first.player ? "early" : "final"));
            NameTags.detach(entity, B);
            return Component.empty();
        });
        step(level);
        for (var p : List.of(first, last)) {
            var data = p.metadata(id(host, p, A));
            check(value(data, TextDisplayAccessor.text()).getString().equals("final"),
                    "shared template captured before all callbacks finished");
        }
        clear(host);
    }

    private static void refreshAndEffects(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var other = new ArmorStand(level, 0, 64, 0);
        var p = new Probe(level, "Effects");
        var template = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var text = Component.literal("before");
        template.setText(text);
        int[] calls = {0};
        NameTags.attach(other, B, new TextTag() {
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                return Component.literal("call " + ++calls[0]);
            }
        });
        NameTags.attach(host, B, template);
        p.pair(host);
        p.pair(other);
        step(level);
        p.reset();
        NameTags.attach(host, A, (entity, viewer) -> {
            check(!NameTags.playTotemEffect(host, viewer, A), "effect before first commit");
            check(NameTags.playTotemEffect(host, viewer, B), "effect on committed member was rejected");
            NameTags.invalidateTag(other, B);
            NameTags.invalidateTag(other, B);
            text.append(" updated");
            NameTags.invalidateTemplate(template);
            NameTags.detach(host, A);
            return Component.literal("last");
        });
        p.afterSend = () -> {
            check(!NameTags.playTotemEffect(host, p.player, B), "recursive effect send");
            p.afterSend = () -> {
                check(!NameTags.playTotemEffect(host, p.player, B), "effect during an uncommitted batch");
                NameTags.attach(other, C, Component.literal("from send"));
            };
        };
        step(level);
        check(calls[0] == 1 && NameTags.tags(other).containsKey(C) && !NameTags.visible(other, p.player).containsKey(C)
                && !NameTags.tags(host).containsKey(A) && NameTags.visible(host, p.player).containsKey(A)
                && p.count(ClientboundEntityEventPacket.class) == 1
                && value(p.metadata(id(host, p, B)), TextDisplayAccessor.text()).getString().equals("before updated"),
                "wrong cutoff for tag, template or outgoing write");
        p.reset();
        step(level);
        check(calls[0] == 2 && NameTags.visible(other, p.player).containsKey(C)
                && !NameTags.visible(host, p.player).containsKey(A) && p.count(ClientboundEntityEventPacket.class) == 0,
                "deferred changes missing or effect replayed");
        step(level);
        check(calls[0] == 2, "duplicate interval-zero refresh");
        clear(host);
        clear(other);
    }

    private static void lifecycle(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var p = new Probe(level, "Lifecycle");
        var before = new Probe(level, "Before").player;
        var after = new Probe(level, "After", before.getUUID()).player;
        after.connection = before.connection;
        after.setId(before.getId());
        var disconnected = new Probe(level, "Quit").player;
        var previous = new ArmorStand(level, 0, 64, 0);
        var current = new ArmorStand(level, 0, 64, 0);
        var discarded = new ArmorStand(level, 0, 64, 0);
        var rejected = new ArmorStand(level, 0, 64, 0);
        NameTags.attach(before, A, Component.literal("carried"));
        NameTags.attach(host, A, (ignoredHost, ignoredViewer) -> {
            for (Entity target : List.of(before, previous, disconnected, discarded, rejected)) {
                NameTags.attach(target, B, Component.literal("pending"));
            }
            NameTags.detach(before, A);
            NameTagRegistry.carryOver(before, after);
            NameTagRegistry.transfer(previous, current);
            NameTagRegistry.onDisconnect(disconnected);
            discarded.discard();
            NameTagRegistry.onRejectedSpawn(rejected);
            NameTags.detach(host, A);
            return Component.empty();
        });
        p.pair(host);
        step(level);
        check(NameTags.tags(after).size() == 1 && NameTags.tags(after).containsKey(B)
                && NameTags.tags(current).containsKey(B), "queued change did not follow transfer");
        for (Entity target : List.of(before, previous, disconnected, discarded, rejected)) {
            check(NameTags.tags(target).isEmpty(), "stale write on " + target);
        }
        clear(host);
        clear(after);
        clear(current);
    }

    // First attachment discovers existing trackers. A mod can call back here while draining the queue.
    private static void reentrantApplication(ServerLevel level) {
        var p = new Probe(level, "Apply");
        var host = new ArmorStand(level, 0, 64, 0);
        var marker = new Marker(EntityType.MARKER, level) {
            boolean invoked;

            @Override public boolean broadcastToPlayer(ServerPlayer player) {
                if (!invoked && player == p.player && NameTags.tags(this).containsKey(A)) {
                    invoked = true;
                    NameTags.detach(host, B);
                    NameTags.attach(host, C, Component.literal("nested"));
                }
                return true;
            }
        };
        p.player.setPos(0, 64, 0);
        marker.setPos(0, 64, 0);
        p.join(level);
        try {
            check(level.addFreshEntity(marker), "marker setup");
            long deadline = System.nanoTime() + 5_000_000_000L;
            level.getServer().managedBlock(() -> level.getEntity(marker.getId()) == marker || System.nanoTime() >= deadline);
            NameTags.attach(host, A, (ignoredHost, ignoredViewer) -> {
                NameTags.attach(marker, A, Component.literal("marker"));
                NameTags.attach(host, B, Component.literal("queued"));
                NameTags.detach(host, A);
                return Component.empty();
            });
            p.pair(host);
            step(level);
            check(marker.invoked && NameTags.tags(host).containsKey(B) && !NameTags.tags(host).containsKey(C),
                    "drain recursively consumed a new batch");
            NameTags.detach(host, C);
            check(NameTags.tags(host).isEmpty(), "ordinary write overtook nested changes");
            step(level);
            check(NameTags.visible(marker, p.player).containsKey(A) && NameTags.visible(host, p.player).isEmpty(),
                    "late attachment missed a tracker or stale write replayed");
        } finally {
            clear(host);
            clear(marker);
            marker.discard();
            level.removePlayerImmediately(p.player, Entity.RemovalReason.DISCARDED);
        }
    }
}
