package com.perry.nametagapi.api;

import net.minecraft.world.phys.Vec3;

import java.util.Objects;

/**
 * 玩家身上一个 Display 的坐标系。调用方负责模板朝向，建议使用 FIXED 和零实体角，局部旋转写入变换。
 * pivot 为槽内轴心（格），null 表示使用模式默认值。跟随会重启该 Display 的变换插值。
 */
public record PlayerFollow(Mode mode, Vec3 pivot) {
    public enum Mode { NONE, HEAD_YAW, HEAD, BODY_YAW, BODY }

    /** 保留原始变换和 Billboard，叠加槽高度。 */
    public static final PlayerFollow NONE = new PlayerFollow(Mode.NONE, null);
    /** 在槽内跟随视线水平角。 */
    public static final PlayerFollow HEAD_YAW = new PlayerFollow(Mode.HEAD_YAW, null);
    /** 在槽内跟随视线水平角和俯仰角。默认绕标准玩家首槽的颈部参考点旋转。 */
    public static final PlayerFollow HEAD = new PlayerFollow(Mode.HEAD, null);
    /** 在槽内跟随服务端 yBodyRot。 */
    public static final PlayerFollow BODY_YAW = new PlayerFollow(Mode.BODY_YAW, null);
    /** 以躯干顶面中心为原点，随玩家缩放和倾斜，忽略槽高度。 */
    public static final PlayerFollow BODY = new PlayerFollow(Mode.BODY, null);

    public PlayerFollow {
        Objects.requireNonNull(mode, "mode");
        if (pivot != null) {
            if (mode == Mode.NONE || mode == Mode.BODY) {
                throw new IllegalStateException(mode + " 不支持自定义轴心");
            }
            if (!Float.isFinite((float) pivot.x) || !Float.isFinite((float) pivot.y)
                    || !Float.isFinite((float) pivot.z)) {
                throw new IllegalArgumentException("轴心坐标必须为有限 float");
            }
        }
    }

    /** 返回使用指定轴心的新值。轴心与模板平移使用相同坐标系，不含槽高度。 */
    public PlayerFollow around(Vec3 pivot) {
        return new PlayerFollow(mode, Objects.requireNonNull(pivot, "pivot"));
    }
}
