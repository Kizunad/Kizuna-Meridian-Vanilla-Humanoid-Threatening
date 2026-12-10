# 脱困

开脉的类人被困住时自己想办法出来：下船、绕路、拆挡路的方块。凡人档不脱困。
设计和取舍见会话仓 `handoff/i5-c4-c8-work/ESCAPE-RESTRAINT-TASK.md` 的第 5 条。

## 谁会脱困

- 只看「急」的：有对手或攻击目标，或 `urgency.recent_hurt_ticks` 内挨过打。往谁那里去就按谁算。
- 身体按已提交的读，不建身；没身体或凡人档的不脱困。
- 村民、行商有目标或挨打时一样会拆（用户 12-10 定）。
- 被别的附属捆住的生物带实体标签 `meridian.restrained`（囚禁附属的手铐、拴绳），整个跳过，不下船、不绕、不拆。
  别的附属按这个标签约定，本附属不依赖它们。

## 怎么脱困

1. 坐在 `#meridian_humanoid:escapable_vehicles` 里的载具上（船、带箱船、竹筏、矿车）就下来。
2. 每 `urgency.check_interval_ticks` 看一次，按实体编号错开。两次之间水平位移小于 `stuck.distance`，
   原版导航又说走不通（没有路、路到不了目标、或判了卡住），记一次失败；连续 `stuck.checks` 次才算卡住。
   离目标不到 `stuck.close_enough` 格不算。判过「没卡住」或「拆不了」的，`stuck.cache_ticks` 内不再判。
   不自己寻路，只用原版导航的信号。
3. 卡住先绕：朝目标方向左右各偏 `detour.angle_degrees`、远 `detour.distance` 格各取一点，让原版导航各试一次，能走通就走。
4. 绕不过就拆：从脚下朝目标拉直线，最多看 `dig.max_probe_blocks` 格，找第一列挡路的（按身高），这一列最多拆
   `dig.max_blocks_per_column` 块。
   - 几下拆完 = ceil(硬度 × `dig.watts_per_hardness` ÷ 双臂爆发)；手里是合适的工具时爆发乘 `dig.tool_multiplier`。
     默认下凡人双臂约 1300 W：石头 5 下、木板和圆石 6 下、铁块 15 下。
   - 每 `dig.swing_ticks` 挥一次手，方块裂纹往前走；拆完照原版掉落。
   - 不拆：拆不动的（基岩这类）、`#meridian_humanoid:escape_protected`（默认黑曜石、哭泣黑曜石、下界合金块、末地传送门框架、
     强化深板岩、重生锚）、带方块实体的（箱子、熔炉等）、流体。一列里有一块不能拆，整列都不拆。
   - 目标没了、又挨了打、被捆住、走开了、或者方块已经没了，就收手，裂纹清掉。

## 限制

- 和平难度、`mobGriefing` 关掉时不拆，照样下船、照样绕。
- 每只拆完一列歇 `limits.per_mob_cooldown_ticks`（同一列里的两块接着拆）。
- 全服每 tick 最多开始 `limits.global_budget_per_tick` 次拆块，超出的等下一个检查节拍。

## 配置

- 文件 `config/meridian-humanoid-escape.toml`，首次启动从随包默认导出；旧文件缺新版的键时按默认补上并写回，服主改过的值不动。
- 拼错的键、越界的值拒绝启动。
- 两张标签可用数据包改：`meridian_humanoid:escape_protected`（方块）、`meridian_humanoid:escapable_vehicles`（实体类型）。

## 性能

`HumanoidEscapePerfGameTest`（`-PreproMode=escape-perf`，不在整仓里跑）：100 只开脉类人，一半有目标，30% 地面是障碍，
脱困开关各三段、每段 200 tick。12-10 两轮（机器同时还在跑别的构建，绝对值看负载，看开关差）：

| 轮 | 关 mean / p95 (ms) | 开 mean / p95 (ms) | 开着的检查次数 | 开始拆 | 拆掉 |
|---|---|---|---|---|---|
| 1 | 824 / 3242 | 907 / 3712 | 1590 | 17 | 34 |
| 2 | 270 / 1050 | 250 / 1033 | 1160 | 17 | 34 |

两轮开关之差都在机器负载的抖动之内（一轮开着慢 10%，一轮开着快 7%）。
