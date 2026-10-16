# 模块级需求追溯索引

本索引将 V0.48 归纳为 **58 个工作包级需求条目**，用于定位模块、交付阶段、决策和验收依据。它不是逐句需求清单，不替代[原始工作稿](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md)及各章无损拆分文档。每项完整归纳、源行区间和机器可读字段见 [requirements.json](../data/requirements.json)。

原稿状态为讨论稿，版本日期为 2026-10-16；原文第 13 章明确 D01–D14 均已确认，当前没有逐项待确认的产品级 D 决策。**已确认需求不等于已经实现：全部 58 项的 implementation_status 均为“未验证”。**

## 使用与数据说明

- `id` 使用连续 REQ-001～REQ-058；编号是索引标识，后续增删应保留已有编号。
- `stage` 仅使用“首期”“后续”“当前范围外”。共 50 项首期条目、6 项后续条目、2 项当前范围外条目；其中首期条目 REQ-058 是容量验证建议，不能当成已承诺的验收指标。
- `statement` 是整理后的工作包归纳，`status` 区分“原文已明确”和“原文建议”；只有 REQ-058 标为原文建议。条目不自行新增技术实现承诺。
- `module_document` 是相对于 docs 的主要章节路径；业务约束分散于多章时，以 `source_lines` 记录的原稿行号定位全部关键依据。
- `source_lines` 是原稿的 **1 基闭区间**，不是拆分文档行号。原稿共 988 行，SHA-256：`9ff155fdb5304254f1b2f47b5bb79958200b975453d6f032eb659dfc5a479646`。源稿变更后须重新核对范围与散列值。
- `decision_ids` 指向 [D 决策](../decisions/13-decisions.md)。原文 D07-A/B/C、D08-A/B/C 和 D14-A 在索引中归入主编号 D07、D08、D14；不另造未决决策。
- `acceptance_ids` 对应[第 12 章](../delivery/12-release-boundary.md)的 AC-01～AC-27 优先验证场景。一个需求可关联多个场景，一个场景也可覆盖多个需求。
- 文中 ADIF 3.1.8 和外部软件事实保留原稿核查结论，本次仅整理原文，未联网复核。

## 分期使用注意

对方免登录收卡确认属于首期既定业务，不能随前台自助申请或自动邮件一同后置；后台正式卡片局名录维护也属于首期。首期不要求强制人工发通知替代自动邮件。

AC-08 的邮件部分、AC-10 的匿名候选和附件私有化、AC-11 的真实前台申请及通知快照部分属于相应后续功能。AC-09 的后台眼球制卡、寄送、面交及不生成 QSO 确认属于首期；“申请”入口本身后置。AC-19 的目标导出只覆盖已经实现并验证的兼容规则，不引入后续深度适配。

QSO 级确认与迁移功能属于当前范围外，不默认承诺下一期。十万条 QSO 仅为原型样本建议，不是容量、时延、吞吐或 SLA 承诺。

## 索引

下表“源行”均指原始 V0.48 文件；详细约束以 JSON 的 `statement` 与原文共同核对。

| 需求 ID | 标题 | 主要模块 | 交付阶段 | 原文状态 | 决策 | 验收场景 | 源行 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| <a id="req-001"></a>REQ-001 | 单站点单团队及首期人工闭环 | [项目定位](./01-project-scope.md) | 首期 | 原文已明确 | D14 | AC-24 | [3–13](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L3)、[811–817](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L811) |
| <a id="req-002"></a>REQ-002 | 稳定实例 ID 与完整呼号 | [呼号与身份](./02-business-requirements.md) | 首期 | 原文已明确 | D05 | AC-01、AC-14、AC-27 | [9–20](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L9)、[38–40](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L38)、[179–181](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L179) |
| <a id="req-003"></a>REQ-003 | 实例创建与默认私有 | [呼号与身份](./02-business-requirements.md) | 首期 | 原文已明确 | D05、D06 | AC-14 | [50–56](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L50) |
| <a id="req-004"></a>REQ-004 | 超管办理账号接续 | [呼号与身份](./02-business-requirements.md) | 首期 | 原文已明确 | D05、D06 | AC-14、AC-25、AC-27 | [52–54](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L52)、[697–701](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L697) |
| <a id="req-005"></a>REQ-005 | 账户冻结与实例封锁分离 | [呼号与身份](./02-business-requirements.md) | 首期 | 原文已明确 | D06、D11 | AC-08、AC-14 | [22–23](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L22)、[54](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L54)、[699](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L699) |
| <a id="req-006"></a>REQ-006 | 全站共享对方档案与私有来源隔离 | [共享资料](./04-callsign-profiles.md) | 首期 | 原文已明确 | D03、D04、D06 | AC-02 | [42–46](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L42)、[187–195](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L187)、[217](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L217) |
| <a id="req-007"></a>REQ-007 | 四级 Halo 基础角色 | [权限](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06 | AC-14、AC-15、AC-16 | [50–60](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L50)、[695](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L695) |
| <a id="req-008"></a>REQ-008 | CallsignGrant 与只读共享 | [权限](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06 | AC-14、AC-15 | [56–58](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L56)、[151](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L151)、[701–714](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L701) |
| <a id="req-009"></a>REQ-009 | 操作管理层级及节点边界 | [权限](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06 | AC-15、AC-16 | [707–725](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L707) |
| <a id="req-010"></a>REQ-010 | 站点公共资料与团队配置权限 | [权限](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D03、D04、D06、D12 | AC-02、AC-16 | [60](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L60)、[727](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L727) |
| <a id="req-011"></a>REQ-011 | 全站与实例审计可见范围 | [权限](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06、D14 | AC-23 | [66](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L66)、[743–747](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L743) |
| <a id="req-012"></a>REQ-012 | 唯一默认活动 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D01 | AC-03 | [70–72](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L70)、[247](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L247) |
| <a id="req-013"></a>REQ-013 | 单套活动模板与本次快照 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D01、D02、D07 | AC-03、AC-17 | [249–257](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L249)、[263–270](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L263) |
| <a id="req-014"></a>REQ-014 | 型号库维护及日志保存增量新增 | [共享资料](./04-callsign-profiles.md) | 首期 | 原文已明确 | D04 | AC-02、AC-16 | [76–78](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L76)、[187–195](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L187)、[219–225](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L219) |
| <a id="req-015"></a>REQ-015 | 曾用候选逐字段累计与去重 | [共享资料](./04-callsign-profiles.md) | 首期 | 原文已明确 | D03、D04、D05 | AC-01、AC-02 | [189–213](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L189)、[227–231](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L227) |
| <a id="req-016"></a>REQ-016 | 多组邮寄资料及人工冲突处理 | [共享资料](./04-callsign-profiles.md) | 首期 | 原文已明确 | D03、D12 | AC-11、AC-22 | [233–241](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L233)、[509](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L509) |
| <a id="req-017"></a>REQ-017 | QSO 当前数据与固定业务归属 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D06、D07 | AC-15、AC-17、AC-27 | [80–86](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L80)、[261–275](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L261) |
| <a id="req-018"></a>REQ-018 | 最低通信字段与互补填写组 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D08 | AC-18、AC-20 | [318–378](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L318) |
| <a id="req-019"></a>REQ-019 | 历史导入缺项保留未知 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D07、D08 | AC-04、AC-18 | [84–86](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L84)、[287](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L287)、[345](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L345) |
| <a id="req-020"></a>REQ-020 | 预览后批量补全空值 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D07 | AC-04、AC-17 | [289–291](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L289) |
| <a id="req-021"></a>REQ-021 | 可靠匹配后的字段合并 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D07、D08 | AC-04、AC-19、AC-27 | [293–308](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L293)、[384](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L384)、[398](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L398) |
| <a id="req-022"></a>REQ-022 | 导入来源与任务结果追溯 | [活动与通联](./05-activities-and-qso.md) | 首期 | 原文已明确 | D07、D08、D14 | AC-04、AC-19 | [293–308](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L293)、[397](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L397)、[769](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L769) |
| <a id="req-023"></a>REQ-023 | ADIF 字段与交换格式基线 | [数据交换](./06-adif-exchange.md) | 首期 | 原文已明确 | D08 | AC-18、AC-19 | [314–368](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L314)、[936](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L936) |
| <a id="req-024"></a>REQ-024 | Unicode 与 ADI/ADX 字符输出 | [数据交换](./06-adif-exchange.md) | 首期 | 原文已明确 | D08 | AC-04、AC-18、AC-19 | [380–391](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L380) |
| <a id="req-025"></a>REQ-025 | 第三方扩展字段与定义保留 | [数据交换](./06-adif-exchange.md) | 首期 | 原文已明确 | D07、D08 | AC-19 | [393–402](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L393) |
| <a id="req-026"></a>REQ-026 | 基本文件交换及目标兼容边界 | [数据交换](./06-adif-exchange.md) | 首期 | 原文已明确 | D08、D14 | AC-04、AC-18、AC-19、AC-24 | [400–418](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L400)、[837](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L837) |
| <a id="req-027"></a>REQ-027 | 实例所属卡款与印刷批次 | [卡款与库存](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D10、D14 | AC-05、AC-12、AC-16 | [62](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L62)、[443–447](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L443)、[569–575](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L569) |
| <a id="req-028"></a>REQ-028 | 换图新路径与旧图历史引用 | [卡款与库存](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D13、D14 | AC-20、AC-26 | [445](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L445)、[483–493](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L483)、[675–681](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L675) |
| <a id="req-029"></a>REQ-029 | 单 QSO 单有效卡与独立内容快照 | [制卡](./07-card-workflows.md) | 首期 | 原文已明确 | D02、D07、D09 | AC-06、AC-17、AC-20 | [102–108](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L102)、[449–453](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L449) |
| <a id="req-030"></a>REQ-030 | 完整核对页同源接口与人工确认 | [制卡](./07-card-workflows.md) | 首期 | 原文已明确 | D02、D09、D14 | AC-20、AC-24 | [471–483](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L471) |
| <a id="req-031"></a>REQ-031 | 内容编辑阶段与交付后冻结 | [制卡](./07-card-workflows.md) | 首期 | 原文已明确 | D02、D09 | AC-17、AC-20、AC-21 | [485–507](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L485) |
| <a id="req-032"></a>REQ-032 | 按未释放卡片派生可用库存 | [卡款与库存](./07-card-workflows.md) | 首期 | 原文已明确 | D10、D14 | AC-05、AC-12、AC-21 | [529–563](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L529)、[759](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L759) |
| <a id="req-033"></a>REQ-033 | 重复防护与低频并发容错 | [卡款与库存](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D10、D14 | AC-05、AC-06、AC-12 | [565–575](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L565)、[757–763](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L757) |
| <a id="req-034"></a>REQ-034 | 逐级退回与创建阶段释放 | [制卡](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D10、D13 | AC-07、AC-13、AC-21 | [517–527](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L517)、[547](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L547) |
| <a id="req-035"></a>REQ-035 | 软删除与历史引用保留 | [业务共性](./05-activities-and-qso.md) | 首期 | 原文已明确 | D01、D07、D09、D10 | AC-15、AC-21 | [277–283](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L277)、[573](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L573) |
| <a id="req-036"></a>REQ-036 | 包裹归属及跨实例访问隔离 | [打包与投递](./07-card-workflows.md) | 首期 | 原文已明确 | D06、D09、D11 | AC-06、AC-08、AC-16 | [64](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L64)、[501–517](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L501)、[705](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L705) |
| <a id="req-037"></a>REQ-037 | 按发起实例与最终接收呼号分组 | [打包与投递](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D11、D12 | AC-06、AC-08、AC-22 | [110–114](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L110)、[513–515](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L513)、[585–587](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L585) |
| <a id="req-038"></a>REQ-038 | 对方免登录收卡确认 | [打包与投递](./07-card-workflows.md) | 首期 | 原文已明确 | D06、D11、D12 | AC-06、AC-08、AC-14、AC-22、AC-24 | [579–587](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L579)、[729–731](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L729)、[815](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L815) |
| <a id="req-039"></a>REQ-039 | 人工完成物理投递与寄送快照 | [打包与投递](./07-card-workflows.md) | 首期 | 原文已明确 | D09、D11、D12 | AC-07、AC-08、AC-11、AC-22、AC-24 | [499–509](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L499)、[579–585](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L579)、[611–624](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L611)、[844](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L844) |
| <a id="req-040"></a>REQ-040 | 后台人工眼球登记及制卡 | [眼球业务](./08-eyeball-exchange.md) | 首期 | 原文已明确 | D02、D12、D13、D14 | AC-09、AC-13、AC-24 | [118–120](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L118)、[591–607](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L591)、[840–844](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L840) |
| <a id="req-041"></a>REQ-041 | 线下交换双向事实与面交 | [眼球业务](./08-eyeball-exchange.md) | 首期 | 原文已明确 | D10、D13 | AC-07、AC-09、AC-12、AC-13 | [634–638](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L634) |
| <a id="req-042"></a>REQ-042 | 实物逐件收入编号 | [收卡与附件](./09-received-items.md) | 首期 | 原文已明确 | D13 | AC-10、AC-13 | [642–646](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L642) |
| <a id="req-043"></a>REQ-043 | 人工关联及真实 QSO 回卡 | [收卡与附件](./09-received-items.md) | 首期 | 原文已明确 | D09、D13 | AC-13 | [648–671](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L648) |
| <a id="req-044"></a>REQ-044 | Halo 附件保存与业务引用 | [收卡与附件](./09-received-items.md) | 首期 | 原文已明确 | D06、D13、D14 | AC-10、AC-14、AC-26 | [673–681](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L673) |
| <a id="req-045"></a>REQ-045 | 自然日审计保存与保留策略 | [审计与存储](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06、D07、D14 | AC-17、AC-23、AC-26 | [733–747](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L733) |
| <a id="req-046"></a>REQ-046 | 重要读取审计与修改信息分离 | [审计与存储](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06、D14 | AC-20、AC-23 | [66](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L66)、[483](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L483)、[735–741](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L735) |
| <a id="req-047"></a>REQ-047 | 全业务 Extension 与受控接口 | [审计与存储](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D06、D14 | AC-05、AC-14、AC-15、AC-16、AC-27 | [703–705](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L703)、[749–765](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L749) |
| <a id="req-048"></a>REQ-048 | 配置业务文件备份与真实恢复 | [恢复与运行](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D13、D14 | AC-10、AC-26 | [420–424](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L420)、[773–775](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L773)、[830](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L830) |
| <a id="req-049"></a>REQ-049 | 基本数量状态查询与追溯 | [恢复与运行](../design/10-halo-architecture.md) | 首期 | 原文已明确 | D10、D14 | AC-05、AC-12、AC-21、AC-23、AC-24 | [549](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L549)、[769](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L769)、[842](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L842) |
| <a id="req-050"></a>REQ-050 | 前台自助眼球申请 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D12、D14 | AC-09、AC-11、AC-24 | [597–607](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L597)、[813](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L813)、[840–848](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L840) |
| <a id="req-051"></a>REQ-051 | 匿名卡片局候选提交与审核 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D12、D14 | AC-10、AC-24 | [628–632](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L628)、[813](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L813)、[848](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L848) |
| <a id="req-052"></a>REQ-052 | 自动投递提醒与补发 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D11、D12、D14 | AC-08、AC-11、AC-24 | [577–585](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L577)、[813](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L813)、[848](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L848) |
| <a id="req-053"></a>REQ-053 | 打印排版及批量自动化 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D02、D09、D14 | AC-20、AC-24 | [483](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L483)、[838](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L838)、[850](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L850) |
| <a id="req-054"></a>REQ-054 | 外部深度适配与自动资料获取 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D03、D08、D14 | AC-18、AC-19、AC-24 | [235](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L235)、[404–418](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L404)、[850–852](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L850) |
| <a id="req-055"></a>REQ-055 | 附件私有化及授权下载 | [后续交付](../delivery/12-release-boundary.md) | 后续 | 原文已明确 | D13、D14 | AC-10、AC-14 | [677–681](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L677)、[852](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L852) |
| <a id="req-056"></a>REQ-056 | 不建设 QSO 级确认业务 | [范围排除](../delivery/12-release-boundary.md) | 当前范围外 | 原文已明确 | D07、D08、D09、D11、D14 | AC-09、AC-13、AC-18、AC-22 | [414–418](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L414)、[587](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L587)、[852](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L852) |
| <a id="req-057"></a>REQ-057 | 不建设迁移功能 | [范围排除](../delivery/12-release-boundary.md) | 当前范围外 | 原文已明确 | D14 | AC-26 | [424](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L424)、[775](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L775)、[919](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L919) |
| <a id="req-058"></a>REQ-058 | 容量原型建议而非承诺 | [恢复与运行](../design/10-halo-architecture.md) | 首期 | 原文建议 | D14 | AC-24 | [771](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L771)、[817](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L817)、[952](../../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md#L952) |

## 维护规则

保持“原始条文与无损章节”“归纳索引”“缺口分析”三者区分。实施中补充的接口、枚举、测试样例或工程任务应另行关联需求 ID；未验证事项不改写为已完成，分析建议不改写成原文已定需求。首期验收只提取对应阶段的断言，后续规则继续保存以供迭代衔接。
