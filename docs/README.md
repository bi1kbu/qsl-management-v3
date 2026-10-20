# QSL Management System 3.0.0 文档导航

整理日期：2026-10-16；导航更新：2026-10-20。需求基线：[V0.48 需求与设计工作稿](../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md)，原文状态为**讨论稿**，其中 D01–D14 标记为已明确。

本次整理保留根目录原稿，将全部14章逐字拆分，另建立58条需求索引、14项决策数据、27个验收场景索引和18项首期缺口分析。开发计划已细化为从最小验证、可操作MVP到首期交付的8个阶段、40项工程任务，并保留原7个工作包的对应关系。2026-10-17按用户菜单树同步“团队（站点）／QSL管理”双零级分组、一级总览、呼号分配及业务记录关联审计，并纳入M0及后续实施。M0-01/02的工程、页面与持久化链路，M0-03卡片/库存约束，M0-04自然日审计及失败补记均已验证；M0-05也已完成含配置、账号和附件样本的冷备恢复，76个文件还原至新空卷且哈希一致，业务、权限、审计和库存核验通过。**M0阶段已完成，[M1-01最小后台与QSO完善](design/m1-01-qso-and-profile.md)功能完成，窄屏验收按用户2026-10-19决定暂缓；[M1-02最小建卡](design/m1-02-card-creation.md)亦为功能完成、窄屏验收暂缓，[M1-03卡片内容与人工制卡](design/m1-03-card-production.md)也已功能完成、窄屏验收暂缓；[M1-04单包投递与确认](design/m1-04-parcel-and-receipt.md)功能完成，后台窄屏验收暂缓；单卡直邮、人工投递、免登录确认、公开手机页及真实重启均已验证；[M1-05退回、软删与释放](design/m1-05-return-and-release.md)功能完成，后台窄屏验收继续暂缓，持久任务手动恢复和逐级释放已经验证。** 最初整理时项目根目录仅有需求稿，早期缺口分析针对需求可实施性；当前实现范围、验证证据与剩余限制分别见实施说明和验证报告，不将M0完成视为首期完整交付。

## 建议阅读顺序

1. [首期缺口与未决分析](delivery/phase-1-gap-analysis.md)：已定边界、局部澄清点、实施验证门槛。
2. [需求目录与追溯](requirements/catalog.md)：按模块、阶段、D决策和 AC验收场景索引需求。
3. [MVP至首期交付开发计划](delivery/phase-1-plan.md)：8个阶段、任务清单、依赖、退出标准，以及REQ/AC/GAP覆盖。
4. [界面与导航设计基线](design/ui-and-navigation.md)：团队（站点）与QSL管理双分组、一级总览、菜单职责、页面布局、MVP流程、Halo原生视觉规范、原生菜单观察及UI-01～08验证项。
5. [关键约束与权限速查](design/implementation-contracts.md)：实现时最容易误读的规则。
6. [验收场景索引](delivery/acceptance-matrix.md)：原文27个场景，混合首期与后续的部分已分期标记，尚未按整项完成验收；M0子集证据单独记录。
7. [M0实施说明](design/m0-implementation.md)：实际环境、最小模型、接口、授权、默认活动与幂等契约。
8. [实施验证报告](delivery/verification-report.md)：构建、真实API、重启与页面验收的实际结果和未完成项。

9. [Halo原生视觉统一记录](delivery/native-visual-verification.md)：现有页面的组件复用、样式隔离、桌面与窄屏验证。
10. [卡片与库存实施契约](design/m0-cards-and-stock.md)及[专项验证报告](delivery/m0-cards-verification.md)：M0-03模型/API、单一关联、单实例并发、派生计数、失败暂停及真实平台/HTTP/重启证据。

11. [自然日审计实施契约](design/m0-audit.md)及[专项验证报告](delivery/m0-audit-verification.md)：M0-04按日保存、并发去重、持久待补项、重要读取、权限和真实重启补记证据；保留配置、清理及全量覆盖继续按后续阶段实施。

12. [最小备份恢复契约](design/m0-recovery.md)及[专项验证报告](delivery/m0-recovery-verification.md)：M0-05停机冷备、空卷还原、文件哈希、账号权限、业务引用、库存及审计补记证据；完整首期恢复仍由M6/M7补齐。

13. [全局时间与显示约定](design/time-conventions.md)：2026-10-18用户确认全局UTC、UTC审计日界、始终UTC录入，显示可选UTC/浏览器本地，首次默认UTC且当前浏览器记住上次选择；授权重建8091测试环境并保留旧冷备。本次实现、构建、真实接口、重启及桌面页面核验已完成，范围与未复测项见[UTC验证报告](delivery/utc-time-verification.md)，不改写M0历史证据。

14. [M1-01最小资料与QSO执行契约](design/m1-01-qso-and-profile.md)及[验证报告](delivery/m1-01-verification.md)：功能完成，窄屏验收由用户明确暂缓；M1.2构建200项Java、46项UI、14项真实平台、9组接口和三项实际重启验证通过，资料/QSO桌面、继续创建及旧数据对照有证据。活动后缀留M2；不表示M1全阶段完成。

15. [M1-02最小建卡执行契约](design/m1-02-card-creation.md)及[阶段验证报告](delivery/m1-02-verification.md)：功能完成，窄屏验收按用户决定暂缓；`m1.4`已接入单张可选图、本人UC附件及QSO详情建卡快捷入口，221项Java、49项UI、15组真实平台、10组HTTP、桌面图片建卡及三项实际重启/升级核验通过。`m1.3`基础切片与历史证据单列保留，计划仍未勾选窄屏验收，M1-03状态另列下项。

16. [M1-03卡片内容与人工制卡契约](design/m1-03-card-production.md)及[验证报告](delivery/m1-03-verification.md)：功能完成，窄屏验收暂缓；四项选择已确认，现有快照编辑、同源GET及手写/外部打印完成已交付。`m1.5`构建252项Java、52项UI、7组HTTP、15组平台、带图桌面、普通包实际重启、待补恢复和旧数据对照通过；退回和打包投递继续后续分期。

17. [M1-04单包投递与收件确认契约](design/m1-04-parcel-and-receipt.md)及[验证报告](delivery/m1-04-verification.md)：`m1.6`构建280项Java、54项UI、16项真实平台检查、HTTP权限与幂等、桌面流程、390px公开页、待补恢复和实际重启通过；后台窄屏验收暂缓。多卡、混包和卡片局留M6，退回及释放留M1-05。

18. [M1-05退回与释放契约](design/m1-05-return-and-release.md)及[验证报告](delivery/m1-05-verification.md)：`m1.7`功能完成，后台窄屏验收暂缓；303项Java、60项UI、18项真实平台检查、HTTP、桌面、普通包实际重启及M1-04旧数据/原链接核验通过。正常流程不增步骤，已软删卡可逐级退回释放，退空包保留历史终结，中断任务由受权人员手动继续；后续进入M2-01角色与授权。

## 原文完整拆分

下列文档的“来源正文”与原稿对应章节一致，章节号与原文行号均保留。保留原文中的建议、参考信息和后续规则，不把整章内容一律认定为首期承诺。

| 原章 | 文档 | 内容 |
| --- | --- | --- |
| 1 | [项目定位与范围](requirements/01-project-scope.md) | 术语、实例边界、范围与分期 |
| 2 | [已明确的业务需求](requirements/02-business-requirements.md) | 全局业务要求及权限 |
| 3 | [业务对象与关系](design/03-domain-model.md) | 对象、归属、关联及快照 |
| 4 | [呼号档案与联想](requirements/04-callsign-profiles.md) | 共享档案、型号、候选及地址 |
| 5 | [活动、模板与QSO](requirements/05-activities-and-qso.md) | 录入、快照、软删除、历史合并 |
| 6 | [ADIF与外部交换](requirements/06-adif-exchange.md) | 字段、Unicode、扩展字段、备份边界 |
| 7 | [卡片与共用流程](requirements/07-card-workflows.md) | 制卡、库存、打包、投递、确认 |
| 8 | [眼球业务](requirements/08-eyeball-exchange.md) | 后台登记、线下面交与后续前台 |
| 9 | [收卡与附件](requirements/09-received-items.md) | 逐件编号、关联、回卡、附件 |
| 10 | [Halo与Extension架构](design/10-halo-architecture.md) | 权限、审计、索引、恢复 |
| 11 | [参考项目与取舍](references/11-project-comparison.md) | 外部项目比较，非新增需求 |
| 12 | [交付范围与原始验收](delivery/12-release-boundary.md) | 首期基础、人工闭环、后续范围、27项场景 |
| 13 | [已确认决策](decisions/13-decisions.md) | D01–D14及实施验证边界 |
| 14 | [外部参考资料](references/14-external-sources.md) | 原文参考链接 |

## 结构化数据

| 文件 | 用途 |
| --- | --- |
| [baseline.json](data/baseline.json) | 来源版本、文件SHA-256、章节和小节映射、原文行号、正文校验值 |
| [requirements.json](data/requirements.json) | REQ需求项、模块、阶段、原文位置、D决策与AC场景关系 |
| [decisions.json](data/decisions.json) | 14项父决策的原文结论；已明确不等于已实现 |
| [acceptance-scenarios.json](data/acceptance-scenarios.json) | 27项原始场景全文、分期说明及未执行状态 |
| [source-preamble.md](data/source-preamble.md) | 原稿第1章前的版本及定位说明，用于完整重组校验 |

`Dxx` 沿用原文决策；`REQ-xxx` 和 `AC-xx` 是整理标识；`GAP-xx` 是本次审查发现；`WP-xx` 是原工作包归类，`M0–M7` 是执行阶段，`M0-01` 等是具体任务。REQ为工作包粒度索引，不能替代完整正文，也不声称逐句原子化覆盖所有条款。

## 权威性与维护

- **原文基线**：根目录 V0.48 及其完整拆分。D结论已确认，但整稿仍标注讨论稿。
- **派生整理**：需求索引和分期验收说明归纳原文；用户后续澄清在缺口分析与实施契约中单独记载，不改写原始章节或D01–D14。
- **审查建议**：缺口分析与工作包安排中的建议不自动成为产品决策。2026-10-17用户已明确GAP-11：正常新录入双方各至少填写一项已知位置资料，历史导入仍允许缺项；该确认与尚未解决的缺口分别记录。
- **界面设计**：2026-10-17用户菜单树及补充约定记录在设计文档：零级为团队（站点）/QSL管理，一级默认模块总览；呼号分配修改管理员账号绑定的既有实例ID；全站分呼号入口展示业务记录及对应审计。页面与交互作为实施基线，不补定其余业务缺口，不改写D01–D14及原文分期。
- **视觉约束**：2026-10-18用户补充[Halo原生视觉规范](design/ui-and-navigation.md#6-基础视觉与交互规范)：以当前Halo官方组件、宿主FormKit及默认样式为准，只优化插件内容区，兼顾桌面与窄屏；不改变菜单层级、路由、业务逻辑、数据结构、权限规则及操作流程。本条记录确认的约束，本次视觉调整的实际结果以验证报告为准。
- **时间与协作补充**：2026-10-18用户确认[UTC及显示规则](design/time-conventions.md)，替代此前M0审计采用上海日界的工程选择；原文和旧验证结果保持历史事实。用户希望细致控制项目走向，存在影响业务、交互、数据、架构或运维的多方案时，按[AGENTS.md](../AGENTS.md)提前给选项并等待答复，已定内容不重复询问。
- **外部与运行观察**：原稿记载的ADIF、Halo API及外部项目说明均保留，最初整理仅核对本地文档。界面设计另核查官方路由文档与菜单生成源码，并于2026-10-17在用户打开的本地Halo“应用市场”观察到一级主页、二级页面及独立折叠模式；本插件已进入M0真实集成，双分组及团队创建已观察，最终页面验收状态以[验证报告](delivery/verification-report.md)为准。

修改基线时先修改或明确替换根目录来源，再更新生成脚本的来源版本、日期和映射，重新生成拆分。原始章节和机器提取的 D/AC数据由脚本维护；REQ索引、审查分析和计划需要人工同步评审，脚本不会自动证明这些分析仍适用于新版本。

在项目根目录执行（Python标准库，无第三方依赖）：

```powershell
python docs/tools/structure_baseline.py
python docs/tools/structure_baseline.py --check
```

生成命令只重建19个基线/索引文件，不修改原稿或手工分析。校验会逐字重组原文（统一换行为LF），检查14章/14决策/27场景、58条需求ID/来源区间/决策与验收引用、JSON语法和本地Markdown链接。这些校验不证明需求的语义覆盖或软件实现通过。来源文件字节哈希另行记录；换行归一不改变内容。
