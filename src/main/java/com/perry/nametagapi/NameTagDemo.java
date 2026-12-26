package com.perry.nametagapi;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.math.Transformation;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.api.NameTags;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 自定义标签示例。只有临时 Marker 加入世界，所有 Display 都是调用方持有的模板。 */
final class NameTagDemo {
    private static final Identifier BADGE = Identifier.fromNamespaceAndPath(NameTagAPI.MOD_ID, "command/demo/badge");
    private static final Identifier DETAIL = Identifier.fromNamespaceAndPath(NameTagAPI.MOD_ID, "command/demo/detail");
    private static final Map<UUID, NameTagDemo> ACTIVE = new HashMap<>();
    private static final int LIFETIME = 20 * 120;
    private static final int SEGMENTS = 12;

    private final Marker host;
    private final Display.BlockDisplay[] bar = new Display.BlockDisplay[SEGMENTS];
    private final Display.ItemDisplay left;
    private final Display.ItemDisplay right;
    private final Display.TextDisplay readout;
    private int age;
    private int energy = SEGMENTS;
    private int step = -1;

    static void register() {
        ServerTickEvents.START_SERVER_TICK.register(NameTagDemo::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ACTIVE.values().forEach(NameTagDemo::close);
            ACTIVE.clear();
        });
    }

    static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("demo")
                .executes(context -> show(context.getSource(), context.getSource().getPlayerOrException()))
                .then(Commands.literal("off").executes(context -> {
                    var source = context.getSource();
                    boolean removed = stop(source.getPlayerOrException().getUUID());
                    source.sendSuccess(() -> Component.literal(removed ? "已关闭标签预览" : "没有正在显示的预览"), false);
                    return removed ? 1 : 0;
                }));
    }

    private static int show(CommandSourceStack source, ServerPlayer owner) {
        ServerLevel level = owner.level();
        var marker = new Marker(EntityTypes.MARKER, level) {
            @Override public boolean shouldBeSaved() { return false; }

            // 跨维度传送会重建为普通、可存档的 Marker，使预览失去清理时所需的实例。
            @Override public Entity teleport(TeleportTransition transition) {
                return transition.newLevel() == this.level() ? super.teleport(transition) : null;
            }
        };
        Vec3 ahead = Vec3.directionFromRotation(0, owner.getYRot()).scale(3.5);
        marker.setPos(owner.getEyePosition().add(ahead).add(0, -0.55, 0));
        if (!level.addFreshEntity(marker)) {
            source.sendFailure(Component.literal("无法创建标签预览，请换个位置再试"));
            return 0;
        }
        stop(owner.getUUID());
        ACTIVE.put(owner.getUUID(), new NameTagDemo(marker));
        source.sendSuccess(() -> Component.literal("前方已显示星辉守卫。按住潜行查看能量，/nametagapi demo off 关闭。两分钟后自动结束。"), false);
        return 1;
    }

    private NameTagDemo(Marker host) {
        this.host = host;
        // 一个固定槽内混排 16 个 Display。方块以角点为原点，物品以中心为原点。
        var title = text(Component.literal("星辉守卫").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD),
                0, 0.22F, 1.12F);
        this.left = icon(Items.AMETHYST_SHARD, -0.86F, 0.36F, 0.34F);
        this.right = icon(Items.AMETHYST_SHARD, 0.86F, 0.36F, 0.34F);
        this.left.setTransformationInterpolationDuration(12);
        this.right.setTransformationInterpolationDuration(12);
        var badge = DisplayTag.builder().priority(10).height(0.62)
                .part("title", title).part("left", this.left).part("right", this.right)
                .part("frame", tile(Blocks.CONCRETE.black(), -0.93F, 0, -0.04F, 1.86F, 0.16F));
        for (int i = 0; i < SEGMENTS; i++) {
            this.bar[i] = tile(color(i), -0.89F + 0.15F * i, 0.03F, 0, 0.13F, 0.10F);
            badge.part("cell_" + i, this.bar[i]);
        }
        NameTags.attach(host, badge.build(), BADGE);

        // 第二个槽逐观察者选择内容。复用模板和列表，未潜行的观察者不占用这行高度。
        this.readout = text(energyText(), 0.15F, 0, 0.82F);
        var details = List.of(new DisplayPart("eye", icon(Items.ENDER_EYE, -0.62F, 0.10F, 0.22F)),
                new DisplayPart("value", this.readout));
        DisplayTag detail = (entity, viewer) -> viewer.isShiftKeyDown() ? details : List.of();
        NameTags.attach(host, detail, DETAIL);
    }

    private static void tick(MinecraftServer server) {
        if (ACTIVE.isEmpty()) return;
        var iterator = ACTIVE.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var demo = entry.getValue();
            var owner = server.getPlayerList().getPlayer(entry.getKey());
            if (owner == null || owner.level() != demo.host.level() || demo.host.isRemoved() || ++demo.age >= LIFETIME) {
                iterator.remove();
                demo.close();
            } else if (demo.age % 4 == 0) {
                demo.animate();
            }
        }
    }

    private void animate() {
        // 每步只改一个格子和读数，API 自动同步 setter 的变化，无需重新 attach。
        if (this.energy == 0) this.step = 1;
        if (this.energy == SEGMENTS) this.step = -1;
        int index = this.step < 0 ? this.energy - 1 : this.energy;
        this.energy += this.step;
        this.bar[index].setBlockState((this.step < 0 ? Blocks.CONCRETE.gray() : color(index)).defaultBlockState());
        this.readout.setText(energyText());
        if (this.age % 12 == 0) {
            float y = this.age % 24 == 0 ? 0.31F : 0.43F;
            moveCrystal(this.left, -0.86F, y);
            moveCrystal(this.right, 0.86F, y);
        }
    }

    private static void moveCrystal(Display.ItemDisplay item, float x, float y) {
        item.setTransformationInterpolationDelay(0);
        item.setTransformation(new Transformation(new Vector3f(x, y, 0), null, new Vector3f(0.34F), null));
    }

    private Component energyText() {
        return Component.literal("能量 " + this.energy + " / " + SEGMENTS).withStyle(ChatFormatting.GOLD);
    }

    private static Block color(int index) {
        return index < 4 ? Blocks.CONCRETE.purple() : index < 8 ? Blocks.CONCRETE.lightBlue() : Blocks.CONCRETE.cyan();
    }

    private Display.TextDisplay text(Component value, float x, float y, float scale) {
        var text = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, this.host.level());
        text.setText(value);
        text.setFlags(Display.TextDisplay.FLAG_SHADOW);
        text.setBackgroundColor(0);
        place(text, x, y, 0, new Vector3f(scale));
        return text;
    }

    private Display.ItemDisplay icon(Item item, float x, float y, float scale) {
        var icon = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, this.host.level());
        icon.setItemStack(new ItemStack(item));
        icon.setItemTransform(ItemDisplayContext.GUI);
        place(icon, x, y, 0, new Vector3f(scale));
        return icon;
    }

    private Display.BlockDisplay tile(Block block, float x, float y, float z, float width, float height) {
        var tile = new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, this.host.level());
        tile.setBlockState(block.defaultBlockState());
        place(tile, x, y, z, new Vector3f(width, height, 0.025F));
        return tile;
    }

    private static void place(Display display, float x, float y, float z, Vector3f scale) {
        display.setBillboardConstraints(Display.BillboardConstraints.CENTER);
        display.setBrightnessOverride(Brightness.FULL_BRIGHT);
        display.setTransformation(new Transformation(new Vector3f(x, y, z), null, scale, null));
    }

    private static boolean stop(UUID owner) {
        NameTagDemo demo = ACTIVE.remove(owner);
        if (demo == null) return false;
        demo.close();
        return true;
    }

    private void close() {
        NameTags.detach(this.host, DETAIL);
        NameTags.detach(this.host, BADGE);
        if (!this.host.isRemoved()) this.host.discard();
    }
}
