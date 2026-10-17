# QSL Management System 3.0.0 文档导航

整理日期：2026-10-16；导航更新：2026-10-18。需求基线：[V0.48 需求与设计工作稿](../QSL_Management_System_3.0.0_需求与设计工作稿_V0.48.md)，原文状态为**讨论稿**，其中 D01–D14 标记为已明确。

本次整理保留根目录原稿，将全部14章逐字拆分，另建立58条需求索引、14项决策数据、27个验收场景索引和18项首期缺口分析。开发计划已细化为从最小验证、可操作MVP到首期交付的8个阶段、40项工程任务，并保留原7个工作包的对应关系。2026-10-17按用户菜单树同步“团队（站点）／QSL管理”双零级分组、一级总览、呼号分配及业务记录关联审计，并纳入M0及后续实施。M0-01/02已建立插件工程、双分组页面与Extension持久化链路，构建、自动化测试、真实API、重启回读及UI-01～04页面验收已通过，两项已完成；M0其余三项尚未开始。最初整理时项目根目录仅有需求稿，早期缺口分析针对需求可实施性；当前实现范围、验证证据与剩余限制分别见实施说明和验证报告。

## 建议阅读顺序

1. [首期缺口与未决分析](delivery/phase-1-gap-analysis.md)：已定边界、局部澄清点、实施验证门槛。
2. [需求目录与追溯](requirements/catalog.md)：按模块、阶段、D决策和 AC验收场景索引需求。
3. [MVP至首期交付开发计划](delivery/phase-1-plan.md)：8个阶段、任务清单、依赖、退出标准，以及REQ/AC/GAP覆盖。
4. [界面与导航设计基线](design/ui-and-navigation.md)：团队（站点）与QSL管理双分组、一级总览、菜单职责、页面布局、MVP流程、基础视觉交互、原生菜单观察及UI-01～08验证项。
5. [关键约束与权限速查](design/implementation-contracts.md)：实现时最容易误读的规则。
6. [验收场景索引](delivery/acceptance-matrix.md)：原文27个场景，混合首期与后续的部分已分期标记，尚未按整项完成验收；M0子集证据单独记录。
7. [M0实施说明](design/m0-implementation.md)：实际环境、最小模型、接口、授权、默认活动与幂等契约。
8. [实施验证报告](delivery/verification-report.md)：构建、真实API、重启与页面验收的实际结果和未完成项。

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
- **外部与运行观察**：原稿记载的ADIF、Halo API及外部项目说明均保留，最初整理仅核对本地文档。界面设计另核查官方路由文档与菜单生成源码，并于2026-10-17在用户打开的本地Halo“应用市场”观察到一级主页、二级页面及独立折叠模式；本插件已进入M0真实集成，双分组及团队创建已观察，最终页面验收状态以[验证报告](delivery/verification-report.md)为准。

修改基线时先修改或明确替换根目录来源，再更新生成脚本的来源版本、日期和映射，重新生成拆分。原始章节和机器提取的 D/AC数据由脚本维护；REQ索引、审查分析和计划需要人工同步评审，脚本不会自动证明这些分析仍适用于新版本。

在项目根目录执行（Python标准库，无第三方依赖）：

```powershell
python docs/tools/structure_baseline.py
python docs/tools/structure_baseline.py --check
```

生成命令只重建19个基线/索引文件，不修改原稿或手工分析。校验会逐字重组原文（统一换行为LF），检查14章/14决策/27场景、58条需求ID/来源区间/决策与验收引用、JSON语法和本地Markdown链接。这些校验不证明需求的语义覆盖或软件实现通过。来源文件字节哈希另行记录；换行归一不改变内容。
