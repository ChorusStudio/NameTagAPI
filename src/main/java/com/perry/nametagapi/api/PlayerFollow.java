package com.perry.nametagapi.api;

import net.minecraft.world.phys.Vec3;

import java.util.Objects;

/**
 * 玩家身上一个 Display 的坐标系。调用方负责模板朝向，建议使用 FIXED 和零实体角，局部旋转写入变换。
 *
 * <p>同一观察者持续看见同一虚拟实体且模板未更换时，若跟随姿态和最终变换都改变，
 * 且模板的变换插值时长大于零，框架会发送一次延迟为零的插值启动通知。
 * 模板同轮变化也适用，调用方同轮显式设置的延迟优先。框架保留模板的插值时长。
 *
 * <p>首次显示、隐藏后恢复、更换模板或退出跟随时不自动启动插值。
 * 仅修改模板或槽高度也不会触发自动启动。原版 Display 的变换、阴影和部分文字属性
 * 共享插值进度，后续跟随更新可能重启文字淡出等动画。
 *
 * <p>成员首次采样立即执行，此后在服务器 tick 数能被间隔整除时采样。
 * 间隔内沿用上次姿态，新观察者也使用固定组的共享姿态。模板和布局变化仍可立即同步。
 * {@link #BODY} 的倾斜、比例和挂点偏移也随姿态一起采样。
 *
 * @param mode 跟随模式
 * @param pivot 槽内轴心（格），{@code null} 表示使用模式默认值
 * @param intervalTicks 姿态采样间隔，必须为正数，{@link #NONE} 仅允许 1
 */
public record PlayerFollow(Mode mode, Vec3 pivot, int intervalTicks) {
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

    /** 默认每 tick 采样。 */
    public PlayerFollow(Mode mode, Vec3 pivot) {
        this(mode, pivot, 1);
    }

    public PlayerFollow {
        Objects.requireNonNull(mode, "mode");
        if (intervalTicks < 1) throw new IllegalArgumentException("intervalTicks 必须为正数");
        if (mode == Mode.NONE && intervalTicks != 1) throw new IllegalArgumentException("NONE 不支持设置跟随间隔");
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
        return new PlayerFollow(mode, Objects.requireNonNull(pivot, "pivot"), intervalTicks);
    }

    /** 返回每隔指定 tick 数采样姿态的新值。保留轴心，不修改模板的插值时长。 */
    public PlayerFollow every(int ticks) {
        return new PlayerFollow(mode, pivot, ticks);
    }
}
