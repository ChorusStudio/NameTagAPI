package com.perry.nametagapi;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.math.Transformation;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.api.FollowMode;
import com.perry.nametagapi.api.NameTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.api.SeeThroughStatus;
import com.perry.nametagapi.impl.NameTagPackets;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.mixin.ClientboundEntityEventPacketAccessor;
import io.netty.util.internal.shaded.org.jctools.util.UnsafeAccess;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.ComponentArgument;
import net.minecraft.commands.arguments.EntityArgument;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 调试命令，删掉不影响其它文件。
 */
public final class NameTagCommands {
    private NameTagCommands() {
    }

    /**
     * 调试命令用的 identifier 一律挂在本 mod 命名空间的 {@code command/} 下。
     */
    private static Identifier commandId(String path) {
        return Identifier.fromNamespaceAndPath(NameTagAPI.MOD_ID, "command/" + path);
    }

    public static void register() {
        NameTagDemo.register();
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
                register(dispatcher, buildContext));
    }

    private static void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext) {
        dispatcher.register(Commands.literal("nametagapi")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("add")
                        .then(Commands.argument("targets", EntityArgument.entities())
                                .then(Commands.argument("text", ComponentArgument.textComponent(buildContext)).executes(context -> {
                                    Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                                    for (Entity entity : targets) {
                                        Component text = ComponentArgument.getResolvedComponent(context, "text", entity);
                                        // 固定 id：重复 add 是「替换这一条」；要叠加多条用 demo（各自不同 id）
                                        NameTags.attach(entity, NameTag.simple(text), commandId("add"));
                                    }
                                    return targets.size();
                                }))))
                .then(NameTagDemo.command())
                .then(Commands.literal("demo1")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets =
                                    EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[1] 第一行"), 0.275D, SeeThroughStatus.ALWAYS, null, (byte) 255), commandId("demo1/1"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[2] 潜行时不穿墙"), 0.275D, SeeThroughStatus.VANILLA, null, (byte) 255), commandId("demo1/2"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[3] 自定义背景, 永远不穿墙"), 0.4D, SeeThroughStatus.NEVER, 0x8000FF00, (byte) 255), commandId("demo1/3"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[4] 半透明文本"), 0.4D, SeeThroughStatus.NEVER, 0x8000FF00, (byte) 127), commandId("demo1/4"));
                            }
                            return targets.size();
                        })))
                .then(Commands.literal("demo2")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[1] 第一行\n以及第二行在同一个textdisplay"), 0.6D, SeeThroughStatus.ALWAYS, null, (byte) 255), commandId("demo2/1"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[2] 第三行\n以及第四行\n还有第五行在同一个textdisplay"), 0.9D, SeeThroughStatus.ALWAYS, null, (byte) 255), commandId("demo2/2"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[3] 6\n7\n8\n9\n10\n11行堆叠起来！"), 1.5D, SeeThroughStatus.ALWAYS, null, (byte) 255), commandId("demo2/3"));
                            }
                            return targets.size();
                        })))
                .then(Commands.literal("demo3")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                // 刻意乱序 attach：视觉顺序应完全由 priority 决定
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[p=0] 中间"), 0.275D, SeeThroughStatus.ALWAYS, null, (byte) 255, 0), commandId("demo3/1"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[p=10] 最低（最贴近头部）"), 0.275D, SeeThroughStatus.ALWAYS, null, (byte) 255, 10), commandId("demo3/2"));
                                NameTags.attach(entity, new TextNameTag(
                                        Component.literal("[p=-10] 最高"), 0.275D, SeeThroughStatus.ALWAYS, null, (byte) 255, -10), commandId("demo3/3"));
                            }
                            return targets.size();
                        })))
                .then(Commands.literal("demo4")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            ServerPlayer player = context.getSource().getPlayerOrException();
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
                            for (Entity entity : targets) {
                                // map 保持渲染顺序：firstEntry 就是最下面那条
                                // （下面用 Netty 内部的 UnsafeAccess 绕过构造器，纯调试 hack）
                                var first = NameTagRegistry.displays(entity, player).firstEntry();
                                if (first == null) {
                                    continue;
                                }
                                try {
                                    int clientEntityId = first.getValue().entityId();
                                    var packet = (ClientboundEntityEventPacket) UnsafeAccess.UNSAFE.allocateInstance(ClientboundEntityEventPacket.class);
                                    ((ClientboundEntityEventPacketAccessor) packet).setEntityId(clientEntityId);
                                    ((ClientboundEntityEventPacketAccessor) packet).setEventId(EntityEvent.PROTECTED_FROM_DEATH);
                                    packets.add(packet);
                                } catch (InstantiationException ignored) {

                                }
                            }
                            NameTagPackets.send(player, packets);
                            return 0;
                        })))
                .then(Commands.literal("group")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                NameTags.attach(entity, badge(entity), commandId("group"));
                            }
                            return targets.size();
                        })))
                .then(Commands.literal("dynamic")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                NameTags.attach(entity, new AlternatingIcon(entity), commandId("dynamic"));
                            }
                            return targets.size();
                        })))
                .then(Commands.literal("batch")
                        .then(Commands.argument("target", EntityArgument.entity())
                                .then(Commands.argument("count", IntegerArgumentType.integer(1, 256)).executes(context -> {
                                    Entity target = EntityArgument.getEntity(context, "target");
                                    int count = IntegerArgumentType.getInteger(context, "count");
                                    NameTags.attach(target, mosaic(target, count), commandId("batch"));
                                    return count;
                                }))))
                .then(followCommand())
                .then(Commands.literal("clear")
                        .then(Commands.argument("targets", EntityArgument.entities()).executes(context -> {
                            Collection<? extends Entity> targets = EntityArgument.getEntities(context, "targets");
                            for (Entity entity : targets) {
                                NameTags.clear(entity);
                            }
                            return targets.size();
                        }))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> followCommand() {
        var targets = Commands.argument("targets", EntityArgument.entities());
        for (FollowMode mode : FollowMode.values()) {
            targets.then(Commands.literal(mode.name().toLowerCase(Locale.ROOT)).executes(context -> {
                Collection<? extends Entity> entities = EntityArgument.getEntities(context, "targets");
                for (Entity entity : entities) {
                    NameTags.setFollowMode(entity, mode);
                }
                return entities.size();
            }));
        }
        return Commands.literal("follow").then(targets);
    }

    private static DisplayGroup badge(Entity host) {
        var title = new Display.TextDisplay(EntityType.TEXT_DISPLAY, host.level());
        title.setText(Component.literal("收藏家"));
        title.setBillboardConstraints(Display.BillboardConstraints.CENTER);
        return DisplayTag.builder()
                .part("title", title)
                .part("gem", icon(host, Items.AMETHYST_SHARD, -0.65F))
                .part("cube", cube(host, Blocks.AMETHYST_BLOCK, 0.55F, 0.02F, 0.2F))
                .priority(10).height(0.35D).build();
    }

    /** 只创建两个模板。每秒按观察者轮换同一 key 的内容，不需要额外的定时任务。 */
    private record AlternatingIcon(List<DisplayPart> diamond, List<DisplayPart> emerald) implements DisplayTag {
        AlternatingIcon(Entity host) {
            this(List.of(new DisplayPart("icon", icon(host, Items.DIAMOND, 0))),
                    List.of(new DisplayPart("icon", icon(host, Items.EMERALD, 0))));
        }

        @Override
        public List<DisplayPart> parts(Entity observee, ServerPlayer observer) {
            return observer.tickCount / 20 % 2 == 0 ? this.diamond : this.emerald;
        }

        @Override
        public int updateIntervalTicks(ServerPlayer observer) {
            return 20;
        }
    }

    /** 静态组，只在执行命令时创建成员。 */
    private static DisplayGroup mosaic(Entity host, int count) {
        int columns = (int) Math.ceil(Math.sqrt(count));
        int rows = Math.ceilDiv(count, columns);
        var group = DisplayTag.builder().height(rows * 0.12D + 0.05D);
        for (int i = 0; i < count; i++) {
            int x = i % columns;
            int y = i / columns;
            Block block = (x + y) % 2 == 0 ? Blocks.SEA_LANTERN : Blocks.AMETHYST_BLOCK;
            group.part("tile_" + i, cube(host, block, (x - columns * 0.5F) * 0.12F, y * 0.12F, 0.11F));
        }
        return group.build();
    }

    private static Display.ItemDisplay icon(Entity host, Item item, float x) {
        var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, host.level());
        icon.setItemStack(new ItemStack(item));
        icon.setItemTransform(ItemDisplayContext.GUI);
        position(icon, x, 0.12F, 0.25F);
        return icon;
    }

    private static Display.BlockDisplay cube(Entity host, Block block, float x, float y, float size) {
        var cube = new Display.BlockDisplay(EntityType.BLOCK_DISPLAY, host.level());
        cube.setBlockState(block.defaultBlockState());
        position(cube, x, y, size);
        return cube;
    }

    private static void position(Display display, float x, float y, float size) {
        display.setBillboardConstraints(Display.BillboardConstraints.CENTER);
        display.setTransformation(new Transformation(new Vector3f(x, y, 0), null, new Vector3f(size), null));
    }

    /**
     * 逐玩家样式的示例实现。
     */
    private record TextNameTag(Component text, double height, SeeThroughStatus seeThrough, Integer background,
                               byte opacity, int priority) implements NameTag {
        /**
         * 不带优先级的便捷构造（默认 0）。
         */
        TextNameTag(Component text, double height, SeeThroughStatus seeThrough, Integer background, byte opacity) {
            this(text, height, seeThrough, background, opacity, 0);
        }

        @Override
        public Component content(Entity observee, ServerPlayer observer) {
            return this.text;
        }

        @Override
        public int priority(ServerPlayer observer) {
            return this.priority;
        }

        @Override
        public byte textOpacity(ServerPlayer observer) {
            return this.opacity;
        }

        @Override
        public double lineHeight(ServerPlayer observer) {
            return this.height;
        }

        @Override
        public SeeThroughStatus seeThroughStatus(ServerPlayer observer) {
            return this.seeThrough;
        }

        @Override
        public Integer backgroundColor(ServerPlayer observer) {
            return this.background;
        }
    }
}
