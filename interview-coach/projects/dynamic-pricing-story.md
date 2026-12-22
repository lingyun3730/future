# 项目 Story：Dynamic Pricing（FX Revenue Optimization Phase I）

## 一、一句话版本

之前所有 currency pair 用统一的 rate markup（约 4%），FX revenue 基本固定。我负责落地 Dynamic Pricing 项目的第一阶段：用 tier-based rates 按 currency pair 做差异化 markup，并通过 A/B testing 找每个 pair 的最优 markup；实验能力下沉到 FXCenter client library，业务方只需升级 library 即可，对业务透明。项目由我和另一位同事两位工程师端到端完成（公司 super engineer 计划）。

## 二、背景与目标

- 现状：所有 currency pair 采用相同 markup（约 4%），收入固定，但不同 pair、不同场景（如 item category）的最优 markup 不一定是同一个值
- 假设：细粒度控制 markup 可以提升 FX revenue
- Phase I 范围：按 currency pair 维度，基于 A/B testing 测试最优 markup
- 组织背景：公司推行 super engineer，由 1–2 个工程师端到端负责整个项目，本项目由我和另一位同事共同完成

## 三、方案要点（已确认）

1. Rate 生成：FXCenter 的 business rates 由数据库中生效的 rules 驱动。fxbatch 拉取 source rates 后调用 FXCenter API，按 rules 推导 business rates。
   - Tier-based rates 通过插入不同 rules 实现：rate name 在原 name 后加 tier#1、tier#2 后缀，对应不同 markup（如 4.5%、5%）
2. 客户端集成：FXCenter client library 中定义 EP（内部实验平台）所需的 feature flag key；PM 在 EP 平台创建 experiment 并配置流量百分比；test group 用 tier-based rates，control group 用默认 4% rates
3. 透明接入：tier-based rates 也缓存在客户端本地；rate 查询时在本地评估，从本地缓存取对应 rate；library 按 experiment 信息自行拼接 rate name 后缀。业务方只需要升级 library，不感知 tier 和实验逻辑
4. 可归因：订单中记录 tier 和 rate id；曝光与数据分析由 EP 平台和 analysis team 完成

## 四、实验设计、指标与结果（已确认）

- 分桶单位：buyer（买家），同一买家粘性落到同一组
- 实验范围：PM 按 entity 创建 experiment（约一个 listing currency 一个 entity，限定 from currency 即 buyer currency）；共覆盖 5 个 listing currency × 6 个 payment currency = 30 个 currency pairs
- 实验流程：先做 4.5% vs 4%（control）；采集约一个月数据；期间 PM 把 test group 流量加到 50%
- 指标：
  - 主要指标：total revenue 是否上升（按 entity 分）
  - Guardrail：buyer FX adoption rate，观察加 markup 后买家是否减少使用 Buyer FX
- 结论：
  - 有的 entity 在 5% 时 revenue 下降、4.5% 时仍上升 → 定为 4.5%
  - 有的 entity 在 5% 时 revenue 仍上升 → 定为 5%

## 五、60 秒口述版本（含结果）

“Dynamic Pricing 的背景是之前所有 currency pair 统一 markup 约 4%，revenue 固定。不同币种对和场景的最优 markup 可能不同，所以 Phase I 我先做基于 currency pair 的差异化 markup。实现上 FXCenter 的 business rates 由数据库里的 rules 驱动，tier-based rates 就是加几条不同 markup 的 rule，rate name 加 tier#1/tier#2 后缀，和默认 rates 一起被客户端预加载缓存。实验能力做在 client library 里：定义 EP 的 feature flag key，PM 在 EP 平台上按 entity（listing currency）建实验，buyer 维度分桶，control 走默认 4%，test 走 4.5% 或 5% 的 tier rates，业务方只需升级 library 就透明参与。订单里记录 tier 和 rate id，曝光和分析由 EP 和 analysis team 完成。我们用一个月的数据看两个指标：total revenue 要涨，同时 buyer FX adoption rate 不能明显下降。最终覆盖 5 个 listing currency × 6 个 payment currency 共 30 个 pairs，发现有些 entity 5% 时收入反而降、4.5% 时涨就定 4.5%，另一些 5% 还能涨就定 5%。整个项目是我和另一位同事两人端到端完成的。”

## 六、面试深挖问题清单

已答（能直接说）：
1. 分桶单位？→ buyer 维度，同一买家粘性
2. 实验配置从哪来？→ EP 平台，PM 配置 experiment 和流量百分比；library 预定义 feature flag key
3. Control 组用什么？→ 默认 4% rates
4. 评估时机？→ 本地缓存里取 tier rates，查询时本地评估，无远程调用；library 按 experiment 信息拼 rate name 后缀
5. 曝光和归因？→ EP 平台上报/分析，analysis team 做；订单记录 tier 和 rate id
6. 实验规模和结果？→ 5 listing × 6 payment = 30 个 currency pairs，一个月数据，test 50% 流量；部分 entity 定 4.5%，部分定 5%
7. 为什么对业务透明？→ 实验逻辑封装在 library，业务只需升级

待补（还没答，面试前要准备）：
1. 实验结果的具体提升数字：revenue 提升百分比、样本量
2. Tier rates 的质量校验：是否沿用原有完整性和波动校验？markup 叠加后波动阈值是否冲突？
3. 客户端缓存/完整性校验如何适配多 tier（数据量增加多少）
4. library 兼容旧版本 client 的策略；1000 左右 client 实例的升级、灰度、回滚节奏
5. 同一 buyer 跨多个 listing currency 实验，分组是否独立/正交？会不会干扰分析？
6. adoption rate 的精确口径，怎么判断变化统计显著
7. 5% 时 revenue 下降的归因解释（adoption 降了还是客单/转化变了）
8. 合规/风险：不同国家 markup 展示要求、实验公平性
9. Phase II（如按 item category）如果做怎么设计

## 七、可能的追问与回答方向

1. 为什么 buyer 分桶？→ 同一买家体验一致；跨设备/币种按 buyer 一致
2. 为什么 5% 会降收入？→ 可能 adoption 下降幅度超过 markup 提升幅度，说明需求有弹性，所以 4.5% 是最优；用数据说话
3. 为什么用 rules 加 tier 而不是改代码？→ 配置驱动、发版风险低、新增 tier 成本低
4. 如果被问“这是业务决策还是技术项目” → 强调技术贡献：多 tier rate 生成规则、library 内嵌实验评估与本地缓存路由、tier/rate id 可追溯、透明接入、两人 E2E 交付
