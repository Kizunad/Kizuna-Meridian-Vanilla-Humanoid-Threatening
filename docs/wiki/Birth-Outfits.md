# 出生穿戴

无名生人出生时按身份穿原版盔甲。大多数人什么都不穿，穿的多半只是一件胸甲；全身披挂只给官兵一类身份，而且是少数。

## 什么时候穿、穿给谁

- 身体出生时穿一次（`HumanoidHealthHost` 的自然出生和 `HumanoidSpeciesBirths` 的指定档出生），之后随原版装备存档，读档不重抽、不补发。脱掉的不会再长出来。
- 只往空槽里穿，结构 NBT、命令或别的附属先放上的装备不动。幼年生人不穿。
- 有名字的（`hasCustomName`）和赴约来客（`meridian_humanoid.visitor` 标签）不随机：剧情人物、重要人物照人物卡配固定的一套。要给他们穿，打 `meridian_humanoid.outfit.<身份>` 标签，照标签穿。
- 抽签只看实体 UUID 和身份 ID（`VolumePool.sample`），同一个人每次抽出来一样。

## 身份表

数据包 `data/<命名空间>/meridian_humanoid/outfit/<身份>.json`，身份 ID 取文件名（只能用小写字母、数字、下划线，跨命名空间也不能重名）。一份不对就整批不收：开服直接失败，`/reload` 沿用旧表并记错误日志。

```json
{
  "priority": 10,
  "match": {"species": ["minecraft:villager"], "tiers": ["wandering_qi", "true_qi"]},
  "drop_chance": 0.085,
  "wear": {"least": 0.5, "most": 1.0},
  "looks": [
    {"weight": 560},
    {"weight": 250, "pieces": {"chest": ["minecraft:leather_chestplate"]}},
    {"weight": 8, "pieces": {"head": ["minecraft:leather_helmet", "minecraft:chainmail_helmet"]}}
  ]
}
```

- `match`：`species` 实体 ID，`tiers` 出生档（`mortal`、`wandering_qi`、`true_qi`），`any_tag` 记分板标签任一，`patrol_leader` 是否巡逻队头目。空集合不限；`species` 为空的身份只能靠标签指定。几种身份都认得上时取 `priority` 大的，同级取 ID 排前的。
- `looks`：按 `weight` 抽一种样子；`pieces` 的部位是 `head`、`chest`、`legs`、`feet`，每个部位从候选里挑一件。没有 `pieces` 就是什么都不穿。候选必须是原版就穿在这个部位的装备，否则加载失败。
- `wear`：出生时剩余耐久比例的区间，新旧不一就把下限放低。
- `drop_chance`：穿上的每一件按原版装备掉落几率（`Mob.setDropChance`）死后掉落，原版规则照旧：要被玩家打过才掉，掉出来随机磨损，消失诅咒不掉，抢夺照原版加成。默认 0.085 和原版生物出生自带装备的几率一样。

### 穿整套甲（BS3D 的层）

```json
{
  "match": {},
  "drop_chance": 0,
  "worn_drop": {"chance": 0.12, "least": 0.2, "most": 0.6},
  "wear": {"least": 0.25, "most": 0.7},
  "looks": [{"weight": 1, "worn": [["bs3d_gear:shan_zei_kui"], ["bs3d_gear:tie_pian_hu_xin"]]}]
}
```

- `worn`：穿在 BS3D 层上的一件件东西（Gear 的甲、披风，BS3D 的背包、挂件），每件一个候选列表，照先后穿。护得到哪里、怎么磨、怎么碎由 Gear 算，重量计入移速。背包里不带东西。
- `worn_drop`：被玩家打死时整个人掷一次 `chance`，中了从死时还穿着的甲里掉一件，最多一件；耐久剩 `least` 到 `most`，本来更破的照原样。不写就不掉。背包和挂件不掉。
- 只给用玩家骨架画的人穿（剧情人物、换了皮肤的来敌）。村民和灾厄村民的模型画不出 Gear 的甲，穿了就是看不见却打不动，所以随包的几份 `match` 都留空，要靠标签或 `BirthOutfits.dressAs` 指定。
- `dressAs` 换整套之前，会脱掉出生时随机穿上的原版盔甲；结构、命令先给的不动。

## 随包身份

| 身份 | 认谁 | 穿东西的比例 | 说明 |
| --- | --- | --- | --- |
| `villager` | 凡人村民 | 8% | 皮胸甲为主，偶尔锁链胸甲、单件皮帽或皮靴 |
| `villager_martial` | 游炁、真炁村民 | 44% | 习武的人轻装：皮、锁链胸甲为主，少量铁胸甲 |
| `village_guard` | 带守村、近身守卫职守的村民 | 75% | 铁、锁链胸甲多，偶尔加头盔；3% 全身铁甲 |
| `officer` | 只认标签 | 100% | 官兵、镖头：胸甲为主，20% 全身披挂 |
| `escort` | 只认标签 | 100% | 镖师号衣一套，被玩家打死 8% 掉一件 |
| `outlaw` | 只认标签 | 100% | 山贼拼凑甲一套，旧；12% 掉一件 |
| `soldier` | 只认标签 | 100% | 官兵札甲一套；5% 掉一件 |
| `traveler` | 流浪商人 | 15% | 赶路的人，旧皮胸甲，偶尔皮靴、皮帽 |
| `bandit` | 掠夺者 | 58% | 匪徒杂乱：皮、锁链、铁、金胸甲都有，帽和甲不配套，新旧不一 |
| `bandit_heavy` | 卫道士 | 70% | 锁链、铁胸甲多，偶尔加头盔或单穿护腿 |
| `bandit_captain` | 巡逻队头目（掠夺者、卫道士） | 100% | 胸甲必有，四分之一加头盔，不全身 |
| `sorcerer` | 唤魔者、幻术师 | 15% | 偶尔一件皮、锁链胸甲 |
| `witch` | 女巫 | 6% | 偶尔一件皮胸甲 |

## 剧情人物的固定一套

剧情、江湖人物不随机，由调用方在人物到场时照身份穿：`BirthOutfits.dressAs(mob, "<身份>")`（Story 在 `StorySkins.dress` 里调，身份 ID 是 `story_<人物键>`）。

- 身份表里写成只有一种样子、`match` 留空（`species` 为空，随机出生永远认不上它），`wear` 取 1.0 就是全新。
- 可以反复调：只往空槽穿；穿过一次就在实体上记 `meridian_humanoid.dressed_as` 标签，随实体存档，之后再调什么都不做，盔甲打坏、被扒了都不补。
- 打死后重新到场的是新实体（UUID 可以和原来一样），没有这个记号，会再穿一次。所以掉落几率要按「能不能反复刷」定。
- 同时把 `meridian_humanoid.outfit.<身份>` 标签换成这一个，`/meridian humanoid outfit` 重穿时照它。
- 身份表里没有这个身份就什么都不做（多数剧情人物不穿盔甲）；幼体不穿。GameTest 里照穿，不看测试开关。

## 护甲生效

身体绑定的生人挨打走 Vanilla-Damage 的局部护甲：命中部位归哪一槽就只读那一槽那一件的护甲、韧性和剩余耐久，胸甲管胸、腹、左右上臂，前臂和手不归任何一件管（覆盖表在 `meridian-vanilla-damage.toml`）。原版全局护甲在这条路径上取消，不会重复减伤。

## 画面

村民、流浪商人、掠夺者、卫道士、唤魔者、幻术师、女巫由 PA-Mobs 一直挂着自动层，PA 的 `MobEquipmentRenderer` 给这些原版没有盔甲层的模型补上盔甲，盔甲网格跟玩家骨架走。剧情里换了专属皮肤的人物用 Story 的人形渲染器，那条路现在不画盔甲，接人物卡固定配装时一起补。幼年村民走原版渲染，不穿。

## 调试

`/meridian humanoid outfit <实体> [身份]`：脱掉四件盔甲，再按出生时认的身份（或指定身份）重穿，身份可 Tab 补全。例如 `/meridian humanoid outfit @e[type=villager,distance=..16]`。抽签按 UUID 定，同一个人重穿还是那一身；改了数据包 `/reload` 后用它看新表的效果。

## GameTest 里默认不穿

GameTest 服务端（`-Dfabric-api.gametest`）和客户端测试（`-Dfabric.client.gametest`）里，生成的类人默认不随机穿。出生穿戴按 UUID 抽签，测试里的 UUID 每次不同；要是照常穿，凡是量甲、负重、移速、部位伤害、外观的用例都要看运气。下游仓的 GameTest 也自动适用，不用改。

专测出生穿戴的用例，要在出生前给实体打 `BirthOutfit.GAMETEST_OPT_IN`（`meridian_humanoid.gametest_outfit`）标签，这样才照常穿，例如 `BirthOutfitGameTest`、`BirthOutfitClientTest`。正式游戏和开发服不受影响。
