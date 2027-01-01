package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一个「服务端并不存在」的 TextDisplay。
 * <p>
 * 直接向世界申请实体 id，不为每条文本构造完整的 Minecraft 实体。
 */
public final class VirtualTextDisplay {
    static final int TEXT = 1;
    static final int FLAGS = 1 << 1;
    static final int BACKGROUND = 1 << 2;
    static final int OPACITY = 1 << 3;
    static final int LIFT = 1 << 4;
    private static final int BILLBOARD = 1 << 5;
    static final int ALL = TEXT | FLAGS | BACKGROUND | OPACITY | LIFT | BILLBOARD;

    public final int id;
    public final UUID uuid;

    public VirtualTextDisplay(ServerLevel level) {
        this.id = level.getNextEntityId();
        this.uuid = UUID.randomUUID();
    }

    /**
     * 逐玩家构造数据包：样式可以因人而异，所以不能用实体自身的
     * packDirty()/getNonDefaultValues()（那只能给出「一份」值）。
     */
    public ClientboundSetEntityDataPacket dataPacket(
            Component text,
            float lift,
            byte flags,
            int background,
            byte textOpacity,
            int changes
    ) {
        List<DataValue<?>> values = new ArrayList<>(changes == ALL ? 8 : 2);
        if ((changes & TEXT) != 0) values.add(DataValue.create(TextDisplayAccessor.text(), text));
        if ((changes & FLAGS) != 0) values.add(DataValue.create(TextDisplayAccessor.styleFlags(), flags));
        if ((changes & BACKGROUND) != 0) values.add(DataValue.create(TextDisplayAccessor.backgroundColor(), background));
        if ((changes & BILLBOARD) != 0) {
            values.add(DataValue.create(
                    DisplayAccessor.billboardRenderConstraints(), NameTagConfig.BILLBOARD));
        }
        if ((changes & LIFT) != 0) {
            // 裁剪盒高度与文字平移一起更新。
            values.add(DataValue.create(DisplayAccessor.height(), lift));
            values.add(DataValue.create(
                    DisplayAccessor.translation(), new Vector3f(0.0F, lift, 0.0F)));
        }
        if ((changes & OPACITY) != 0) values.add(DataValue.create(TextDisplayAccessor.textOpacity(), textOpacity));
        if (changes == ALL) {
            values.add(NameTagPackets.invisibleFlags((byte) 0));
        }
        return new ClientboundSetEntityDataPacket(this.id, values);
    }

    public static byte styleFlags(boolean seeThrough) {
        return seeThrough ? Display.TextDisplay.FLAG_SEE_THROUGH : (byte) 0;
    }

    public static int backgroundOrDefault(Integer custom) {
        return custom != null ? custom : Display.TextDisplay.INITIAL_BACKGROUND;
    }
}
