# 从 NameTagAPI 1.x 迁移到 2.0

**所有调用方都要重新编译，服务端要一起更换 NameTagAPI 和调用方的 JAR。** 本文以 Minecraft 1.21.11 的 HGWar 和 MiniWar 为例。只使用文字名牌的项目完成前两节后，可以直接看[验收与回退](#验收与回退)。使用过 Display 开发版的项目另见 [Display 迁移](#display-迁移)。

## 1. 切换依赖

| Minecraft | NameTagAPI 分支 | 构建 NameTagAPI 的 JDK | 本地 Maven 版本 |
| --- | --- | --- | --- |
| 1.21.11 | `v2/1.21.11` | 21 | `2.0.0+1.21.11` |
| 26.4.1 | `v2/26.4` | 25 | `2.0.0+26.4.1` |

HGWar 通过 JitPack 引用 1.21.11 分支。在 `gradle/libs.versions.toml` 的现有分区中更新对应条目。若已经是下面的值，直接检查 `fabric.mod.json`。

```toml
[versions]
nametagapi = "v2~1.21.11-SNAPSHOT"

[libraries]
nametagapi = { module = "com.github.ChorusStudio:NameTagAPI", version.ref = "nametagapi" }
```

保留 `modImplementation(library("nametagapi"))` 和下游现有的 Loom、映射配置。需要本地联调时，可按 [README 的接入步骤](README.md#接入) 发布并改用 `com.perry:NameTagAPI:2.0.0+1.21.11`。两种来源选一种，避免同时引入两个版本。

在 `hgwar/src/main/resources/fabric.mod.json` 的 `depends` 中替换这一行。原来的范围也会接受 2.x，旧调用方可能通过加载检查，直到首次调用旧方法才报错。

```diff
-    "nametagapi": ">=1.1.0",
+    "nametagapi": ">=2.0.0 <3.0.0",
```

仍需发布 1.1 兼容版时，给该版本声明 `">=1.1.0 <2.0.0"`。同一服务端上还有其他 1.x 调用方时，先完成它们的迁移再切换。

## 2. 迁移文字名牌

每个宿主上的一个 `Identifier` 对应一个名牌槽。沿用原来的 ID，统一按 `宿主、ID、内容` 传参。公共类型都在 `com.perry.nametagapi.api` 包下。

```diff
-NameTags.attach(host, NameTag.simple(text), id)
+NameTags.attach(host, id, text)

-NameTags.attach(host, tag, id)
+NameTags.attach(host, id, tag)
```

固定文字直接传 `Component`。逐玩家生成文字可以写成 `NameTags.attach(host, id) { _, viewer -> viewer.displayName }`，此例中每位观察者看到自己的名字。需要控制隐身、样式或更新频率时实现 `TextTag`，例如下面这行宿主名字只对能看到宿主的玩家显示。

```kotlin
val tag = object : TextTag {
    override fun content(host: Entity, viewer: ServerPlayer): Component = host.displayName
    override fun isVisible(host: Entity, viewer: ServerPlayer) = !host.isInvisibleTo(viewer)
    override fun seeThroughStatus(viewer: ServerPlayer) = SeeThroughStatus.VANILLA
    override fun updateIntervalTicks(viewer: ServerPlayer) = 5
}
NameTags.attach(host, id, tag)
```

`isVisible` 默认返回 `true`。队伍、隐身和权限由调用方判断。`VANILLA` 控制宿主潜行时的穿墙显示。上例每 5 tick 更新文字，每轮仍检查可见性与样式。`content` 必须返回有效的 `Component`，返回 `Component.empty()` 依然占行。

### HGWar 和 MiniWar 共用的代码

以下 Kotlin 文件路径相对 `hgwar/src/main/kotlin/me/noryea/hgwar/`。

在 `hud/PlayerNametags.kt` 里修改导入、集合类型和挂载参数。`Tag` 用来存放不同种类的定义，具体文字类实现 `TextTag`。现有回调的参数名和业务逻辑可以保留。

```diff
-import com.perry.nametagapi.api.NameTag
 import com.perry.nametagapi.api.NameTags
 import com.perry.nametagapi.api.SeeThroughStatus
+import com.perry.nametagapi.api.Tag
+import com.perry.nametagapi.api.TextTag

-    extraTags: Map<Identifier, NameTag> = emptyMap(),
+    extraTags: Map<Identifier, Tag> = emptyMap(),

-        tags.forEach { [id, tag] -> NameTags.attach(player, tag, id) }
+        tags.forEach { [id, tag] -> NameTags.attach(player, id, tag) }

-    private class HealthIndicatorNameTag : NameTag {
+    private class HealthIndicatorNameTag : TextTag {

-    private class DisplayNameTag(private val showTeamPrefix: Boolean) : NameTag {
+    private class DisplayNameTag(private val showTeamPrefix: Boolean) : TextTag {

-    private class InvisibleNameTag : NameTag {
+    private class InvisibleNameTag : TextTag {
```

保留 `removePlayer` 中的 `tags.keys.forEach { NameTags.detach(player, it) }` 以及 `cleanAll`。只摘除自己登记的 ID，遍历 `NameTags.tags(player)` 全部删除会误删其他模组的标签。

| 文件或名牌 | 迁移时要保留或核对的行为 |
| --- | --- |
| `hp_name_tag` | 按观察者的偏好切换数字、血条和关闭。宿主是旁观者或对观察者隐身时隐藏。 |
| `display_name_tag` | 保留队伍前缀开关、5 tick 间隔和优先级 10。优先级越高越靠近头部。 |
| `invisible_name_tag` | 可先保留空行占位。`lineHeight = 0.0` 仍为上方下一槽预留至少 0.05 格。单独检查两种玩法的原版名字可见性。 |
| `game/active/hud/Nametags.kt` | 将 `NameTag` 导入和 `SnowBlockNameTag` 的接口改为 `TextTag`。现有条件只检查雪块模式和旁观状态。若隐身时也要隐藏雪块数，需额外检查 `!observee.isInvisibleTo(observer)`。 |
| `mini/active/MiniWarHudLogic.kt` | 继续复用 `PlayerNametags` 的加入、离开和清理逻辑，无需再挂一套名牌。 |

## 3. 替换图腾效果发包

在 `game/active/HGWarDeathLogic.kt` 中，保留给本人发送的原版事件。把给其他玩家查找 `ofHolder`、取第一个 Display、改写包字段的代码替换为按自有 ID 播放。这样即使其他模组也挂了标签，效果也只会落在本局的名字或血量上。

保留 `NameTags` 的导入，补上以下两项。

```kotlin
import me.noryea.hgwar.HGWarModReference
import net.fabricmc.fabric.api.networking.v1.PlayerLookup
```

下面的片段包含原有的本人事件，替换时只保留一次。后面的图腾消耗成功返回值 `return true` 保持不变。

```kotlin
player.connection.send(ClientboundEntityEventPacket(player, EntityEvent.PROTECTED_FROM_DEATH))
val name = HGWarModReference.idOf("display_name_tag")
val hp = HGWarModReference.idOf("hp_name_tag")
for (observer in PlayerLookup.tracking(player)) {
    if (observer === player || player.isInvisibleTo(observer)) continue
    if (!NameTags.playTotemEffect(player, observer, name)) {
        NameTags.playTotemEffect(player, observer, hp)
    }
}
```

`PlayerLookup.tracking` 给出正在追踪宿主的候选玩家。发送前仍要检查当前权限，`playTotemEffect` 使用上次已提交的显示结果，不会重新执行 `isVisible`。返回 `true` 表示已提交发送。尚未首发、目标已隐藏或摘除等情况会返回 `false`。两行都不可用就跳过该观察者，不补播，也不影响图腾生效。

删除这里不再使用的 `PolymerCommonUtils`、`ClientboundEntityEventPacketAccessor` 导入及旧的 `@Suppress("DEPRECATION")`。确认没有其他引用后，同步删除以下两处，避免启动时加载不存在的 Mixin。

- `hgwar/src/main/java/me/noryea/hgwar/mixin/accessor/ClientboundEntityEventPacketAccessor.java`
- `hgwar/src/main/resources/hgwar.mixins.json` 中的 `"accessor.ClientboundEntityEventPacketAccessor"` 条目

## 4. 替换查询和刷新逻辑

在宿主所属的服务端线程调用 API。定义通常在调用时更新，显示在 tick 末提交。刚执行 `attach` 就查询 `visible`，可能仍得到空结果。结算回调中的挂载、摘除和按槽刷新会排队到本轮结束后应用。只想对一名玩家隐藏时用 `isVisible`。

| 旧调用或目的 | 2.0 写法 |
| --- | --- |
| `NameTags.of(host)` | `NameTags.tags(host)` 返回已应用定义的只读快照。 |
| `displays(host, viewer)`、`displayGroups(host, viewer)` | `NameTags.visible(host, viewer)[id]` 取得上次提交的成员列表。当前无该槽时 Kotlin 查表得到 `null`。虚拟实体 ID 可能在重新显示后变化。 |
| `ofHolder(host)`、手动驱动同步 | 由框架负责追踪与同步。需要枚举候选观察者时可参考上面的玩家图腾示例。 |
| `invalidate(host)` | 对需要刷新的自有 ID 调用 `NameTags.invalidateTag(host, id)`。适用于文字重新求值和动态组重选成员，对固定组无效。 |
| `clear(host)` | 逐个 `NameTags.detach(host, id)` 清理自有槽。 |
| `setFollowMode` | 删除调用，跟随方式由框架选择。 |

替换文字可直接以同一 ID 再次 `attach`，保留排列位置。重复传同一个定义实例不会强制刷新。原地修改固定文字后要调用 `invalidateTag`，复杂嵌套对象的处理见 [Component 的修改边界](README.md#哪些文字可以原地修改)。

## Display 迁移

使用过 `DisplayTag.builder()` 的项目改用 `DisplayGroup.builder()`。固定组为每个成员指定稳定且唯一的 key。下面的 `icon` 和 `title` 是已有的 Display 模板，无需加入世界。

```kotlin
val group = DisplayGroup.builder()
    .part("icon", icon)
    .part("title", title)
    .visibleWhen { entity, viewer -> !entity.isInvisibleTo(viewer) }
    .build()
NameTags.attach(host, id, group)
```

- 文字和单个 Display 的默认 key 是 `"main"`。上例播放图标效果时，在权限检查通过后调用 `NameTags.playTotemEffect(host, viewer, id, "icon")`。直接传 Display 列表时，key 为各模板的 UUID 字符串。
- 按观察者选择不同成员时实现 `DisplayTag.parts(host, viewer)`，返回 `List<DisplayPart>`。详见[组合与逐玩家成员](README.md#组合-display-与逐玩家成员)。
- 普通 Display setter 触发原版数据通知后会自动同步。原地修改模板中的物品数量、文字或变换向量时调用 `NameTags.invalidateTemplate(template)`，所有共享该模板的活跃绑定都会收到更新。

## 验收与回退

先在 `hg-war` 根目录编译，再构建服务端模组。

```powershell
.\gradlew.bat :hgwar:compileKotlin :hgwar:compileJava
.\gradlew.bat :hgwar:build
```

在测试服移除旧版 JAR，换上匹配 Minecraft 版本的 NameTagAPI 2.0 和重新构建的调用方。NameTagAPI 只需安装在服务端。用两名玩家分别作为宿主与观察者，逐项检查。

- [ ] HGWar 和 MiniWar 各进一局。名字、队伍前缀和血量顺序正确，观察者切换数字、血条、关闭时没有残留行。
- [ ] 切换隐身、潜行与旁观，分别检查原版名字、文字名牌和雪块数。恢复可见后内容正确。
- [ ] 触发图腾。本人收到一次原版效果，可见的观察者收到一次名牌效果。隐身时观察者收不到。临时隐藏名字且保留血量时，效果落在血量行。
- [ ] 离开追踪范围后返回，再测试重生和跨维度。名牌恢复且没有重复。断线重进时由加入逻辑重新挂载。
- [ ] 退局和结束整局后，本局名牌消失，同一玩家身上其他模组的名牌仍保留。

回退时一并恢复旧版调用方、对应的 1.x 依赖和服务端 JAR。只更换其中一方可能引发 `NoClassDefFoundError` 或 `NoSuchMethodError`。
