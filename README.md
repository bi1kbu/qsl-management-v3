# QSL Management 3.0.0

当前候选普通包为`build/libs/qsl-management-3.0.0-m7.3.3.jar`。M7-03独立备份恢复功能和桌面维护演练已完成，后台窄屏暂缓；MySQL→MySQL和MySQL→H2的1,029个样本对象/2个附件恢复比对、真实中断续办及卸载重装保留通过，见[本轮报告](docs/delivery/m7-03-verification.md)及[安装维护手册](docs/operations/installation-and-maintenance.md)。8091/8092/8093保持，正式交付与既有待验项继续保留。以下M7-02数据为此前阶段证据。M7-02的[180秒CPU采样与64条/FULL分片对照](docs/delivery/m7-02-mysql-64-comparison.md)已完成：合计2核／2 GiB，1210项Java／178项UI、28项平台检查、万条、7464次并发读取、400次五人写入及最终10610条重启核对通过。总binlog减少70.8%、审计行事件字节减少74.8%；部分查询延迟变慢或波动，内存采样最高72.1%，CPU最高91.7%，75% CPU目标未达。用户已接受短峰；已完成[查询与写入定位](docs/delivery/m7-02-hotspot-diagnosis.md)，确认审计逐片读取开销、QSO串行等待及冷启动JIT影响，用户已同意[按需读取](docs/design/m7-02-audit-reading.md)，摘要/详情与页面内处理已完成构建和真实接口对照，桌面交互待补；M7-02暂不收口，用户已要求先开展[M7-03独立插件备份恢复与维护演练](docs/design/m7-03-installation-and-maintenance.md)，见[开发计划](docs/delivery/phase-1-plan.md)。8091/8092未变；[原256条报告](docs/delivery/m7-02-mysql-verification.md)及[H2历史报告](docs/delivery/m7-02-verification.md)保留，下文早期阶段描述与包版本属于历史记录。

Halo 插件的首期开发工程。M0-01～05及M0阶段已完成：实例、默认活动、最小通联页面，最小卡款、批次、卡片与派生库存接口，卡片自然日审计和失败补记，以及含账号、配置和附件样本的实际冷备恢复。M1-01最小后台与QSO现为**功能完成，窄屏验收暂缓**：基本资料、QSO详情/编辑、继续创建、真实接口、桌面和重启验证通过；2026-10-19用户明确暂缓窄屏验收。M1-02最小建卡现为**功能完成，窄屏验收暂缓**：单张可选图、本人UC附件、QSO详情快捷建卡、桌面及实际重启已验证；M1-03卡片内容编辑、同源接口与人工完成制卡现为**功能完成，窄屏验收暂缓**，构建、接口/平台、桌面、真实重启及旧数据对照通过；M1-04单卡直邮、人工投递与免登录收件确认已功能完成，桌面和公开手机页验证通过，后台窄屏仍暂缓；M1-05逐级退回、软删除受控列表、释放及持久任务恢复已功能完成，后台窄屏仍暂缓；[M2-01角色与共享授权](docs/design/m2-01-roles-and-grants.md)已功能完成，后台窄屏验收暂缓；构建、接口、原生角色、桌面、待补恢复与最终普通包实际重启结果见[验证报告](docs/delivery/m2-01-verification.md)。[M2-02账号接续与实例治理](docs/design/m2-02-instance-governance.md)已功能完成，后台窄屏验收暂缓；唯一所有者接续、旧共享代际失效、手动封锁/解封、待补恢复及普通包实际重启结果见[验证报告](docs/delivery/m2-02-verification.md)。

此前[M2-03共享资料](docs/design/m2-03-shared-reference-data.md)为**功能完成，后台窄屏验收暂缓**：共享档案、正式/待整理型号、完整地址选择及QSO增量补充已接入；完整构建492项Java、73项UI、29项平台检查、真实HTTP及普通包实际重启待补恢复已通过。主体更正条幅及原档案人工处理、完整地址冲突复核与包裹保存、未知型号人工采纳的桌面流程均已验证，具体证据与边界见[验证报告](docs/delivery/m2-03-verification.md)。这不表示M2全阶段完成。

此前[M2-04活动与正式卡片局](docs/design/m2-04-activities-and-bureaus.md)已**功能完成，后台窄屏验收暂缓**：活动模板、选择后自动填空/覆盖确认、独立快照、正式名录维护与查询均已交付，561项Java、79项UI、真实HTTP/平台、桌面和重启验证通过，见[报告](docs/delivery/m2-04-verification.md)。后续阶段状态见当前开发计划。

- [需求与设计导航](docs/README.md)
- [开发计划](docs/delivery/phase-1-plan.md)
- [M0 工程与接口约定](docs/design/m0-implementation.md)
- [实际验证与限制](docs/delivery/verification-report.md)
- [Halo 原生视觉统一](docs/delivery/native-visual-verification.md)
- [卡片与库存实施契约](docs/design/m0-cards-and-stock.md)
- [M0-03 实际验证](docs/delivery/m0-cards-verification.md)
- [自然日审计契约](docs/design/m0-audit.md)与[M0-04 实际验证](docs/delivery/m0-audit-verification.md)
- [最小备份恢复契约](docs/design/m0-recovery.md)与[M0-05 实际验证](docs/delivery/m0-recovery-verification.md)
- [全局时间与显示约定](docs/design/time-conventions.md)与[UTC调整验证报告](docs/delivery/utc-time-verification.md)
- [M1-01执行契约](docs/design/m1-01-qso-and-profile.md)与[实际验证进展](docs/delivery/m1-01-verification.md)
- [M1-02最小建卡执行契约](docs/design/m1-02-card-creation.md)与[阶段验证报告](docs/delivery/m1-02-verification.md)
- [M1-03卡片内容与人工制卡契约](docs/design/m1-03-card-production.md)与[验证进展](docs/delivery/m1-03-verification.md)
- [M1-04单包投递与收件确认契约](docs/design/m1-04-parcel-and-receipt.md)与[验证报告](docs/delivery/m1-04-verification.md)
- [M1-05退回、软删除与释放契约](docs/design/m1-05-return-and-release.md)与[验证报告](docs/delivery/m1-05-verification.md)
- [M2-01角色与共享授权契约](docs/design/m2-01-roles-and-grants.md)与[验证报告](docs/delivery/m2-01-verification.md)（功能完成，后台窄屏验收暂缓）
- [M2-03共享资料实施契约](docs/design/m2-03-shared-reference-data.md)与[验证报告](docs/delivery/m2-03-verification.md)（功能完成，后台窄屏验收暂缓）

## 构建

本次环境：JDK 21、Node.js 22.13.1、pnpm 10.13.1、Docker Desktop。Gradle wrapper 固定 9.4.0，Halo 目标版本 2.23.2。Windows PowerShell 中执行：

```powershell
.\gradlew.bat build --console=plain
python docs/tools/structure_baseline.py --check
```

完整构建执行 Java 测试、UI 格式检查、TypeScript 检查、UI 测试和打包。M1-05历史构建产物为 `build/libs/qsl-management-3.0.0-m1.7.jar`，**M1-05功能完成，后台窄屏验收暂缓**；303项Java、60项UI及格式/类型检查通过，18项平台检查、真实HTTP、桌面、普通包实际重启、待完成恢复和旧数据对照通过。最终包哈希及各次实际验证的对应关系见[M1-05报告](docs/delivery/m1-05-verification.md)；前序版本结果保留在各阶段专项报告。M2-01历史普通包为`build/libs/qsl-management-3.0.0-m2.1.jar`，337项Java、61项UI及完整打包通过，见[M2-01报告](docs/delivery/m2-01-verification.md)。M2-03最终普通包为`build/libs/qsl-management-3.0.0-m2.3.1.jar`，已安装到8091并实际重启；最终产物、页面及重启复验对应关系见[M2-03报告](docs/delivery/m2-03-verification.md)。M2-04阶段普通包为`build/libs/qsl-management-3.0.0-m2.4.1.jar`，已部署8091并实际重启；`tools/m2_04_smoke.py`和`tools/m2_04_platform.py`的执行顺序、故障与最终包证据见[M2-04报告](docs/delivery/m2-04-verification.md)。UI 单独开发：

```powershell
cd ui
pnpm install --frozen-lockfile
pnpm check
pnpm build
```

更新依赖时才重新生成 Gradle／pnpm 锁文件，常规构建不使用 `--write-locks`。

## 独立本地验证

下列代码块保留M0初始环境与历史烟测步骤；M2-01已调整权限与实例能力接口，当前版本按[M2-01报告](docs/delivery/m2-01-verification.md#复现与限制)运行对应脚本。

下列命令只面向 `compose.dev.yaml` 的本机 8091 实例，使用独立数据卷；不要改为现有站点地址运行测试。Python 脚本使用标准库及 Node.js 内置 RSA 实现进行 Halo 原生登录，不需要额外 Python 依赖。

```powershell
docker compose -f compose.dev.yaml up -d
# 等 Halo 启动完成后执行：
python tools/m0_smoke.py init
python tools/m0_smoke.py install
docker compose -f compose.dev.yaml restart halo
# 等 Halo 启动完成后执行：
python tools/m0_smoke.py test
python tools/m0_cards_smoke.py test
python tools/m0_audit_smoke.py test
docker compose -f compose.dev.yaml restart halo
# 等 Halo 启动完成后执行：
python tools/m0_smoke.py verify-restart
python tools/m0_cards_smoke.py verify-restart
python tools/m0_audit_smoke.py verify-restart
```

`init` 生成本地测试管理员；`test` 创建两个呼号管理员、一个无授权用户及测试记录。运行结果和随机凭据保存在被 Git 忽略的 `.dev/` 中。已有初始化数据会保留，每次完整测试新增独立样本；不自动清空数据卷。脚本通过127.0.0.1连接，避免本机localhost的IPv6连接回退延迟。

M1-01接口验证使用`python tools/m1_01_smoke.py test`，实际重启后执行`verify-restart`；故障探针和未完成创建的恢复顺序见[M1-01报告](docs/delivery/m1-01-verification.md)。它复用既有账号并单独保存fixture，不清空M0.9数据；各烟测按顺序运行。

M1-02使用`python tools/m1_02_smoke.py test`、`probe`及相应重启验证命令，严格执行测试包/普通包与真实重启顺序，见[阶段报告](docs/delivery/m1-02-verification.md)。从“卡片管理→库存管理／QSL制卡／卡片记录”办理建卡，单张可选图、本人UC附件与QSO详情快捷入口已接入，桌面与重启验证通过；窄屏按用户决定暂缓。M1-03的独立内容编辑、同源GET与人工手写/外部打印完成已验证，`tools/m1_03_smoke.py`使用的普通包/探针及真实重启顺序见[本轮报告](docs/delivery/m1-03-verification.md)；M1-04已支持“卡片打包／包裹投递”及固定链接的公开收卡确认，验证脚本为`tools/m1_04_platform.py`和`tools/m1_04_smoke.py`，普通包/测试包顺序见[本轮报告](docs/delivery/m1-04-verification.md)；M1-05退回、软删除、释放和中断继续已实现，`tools/m1_05_platform.py`和`tools/m1_05_smoke.py`的执行顺序见[M1-05报告](docs/delivery/m1-05-verification.md)，[M2-01](docs/design/m2-01-roles-and-grants.md)已接入四级原生角色、CallsignGrant及两处授权入口，功能完成、后台窄屏验收暂缓；本轮独立验证结果见[M2-01报告](docs/delivery/m2-01-verification.md)，M2-02现已功能完成，后台窄屏验收暂缓；`tools/m2_02_smoke.py`与`tools/m2_02_platform.py`的真实安装/重启顺序及结果见[M2-02报告](docs/delivery/m2-02-verification.md)。

当前支持 Halo 2.23.2 单实例。安装或替换 JAR 后须重启 Halo，再进行业务验证：本轮热升级出现过旧类型/索引引用错误，不能只凭插件页 STARTED 判断业务正常。未知卡片写入结果会暂停索引相关操作，也需重启重建后重试原请求；直接 ID 状态摘要仍可核对。此阶段不承诺多副本部署或无重启热升级。

平台故障探针单独执行 `.\gradlew.bat haloTestJar --console=plain` 构建，普通包不包含其入口；安装、探针执行及换回普通包的完整步骤见 [M0-03报告](docs/delivery/m0-cards-verification.md)和[M0-04报告](docs/delivery/m0-audit-verification.md)。重启后四个测试账号重新登录可能触发 Halo 原生每分钟3次限制，脚本仅在明确限流时等待一分钟重试一次，不修改宿主认证配置。

修改UI后更新验证包时，递增 `gradle.properties` 和 `plugin.yaml` 中的版本，重新构建，再用 `install --jar <新JAR路径>` 安装并刷新页面。Halo按插件ID和版本缓存合并脚本，本次观察到同版本替换甚至重启后仍可能引用旧chunk；不能把旧chunk留在产物中作为兼容方案。

浏览器打开 `http://localhost:8091/console`，使用 `.dev/m0-state.json` 中对应账号登录。团队总览创建／选择实例，创建中断后可从未完成实例继续；QSL管理中录入、查询和编辑通联，“呼号管理→基本资料”维护当前我方资料。普通使用时通过 Halo 原生角色管理添加“QSL 管理 → 呼号管理员”权限模板；不需要授予通用 Extension 权限。M2-01继续使用原生角色管理；共享授权采用准确用户名查验，节点权限与审计资格分开。共享用户的任何Halo角色调整均要求所有者或超管显式重新授权，普通资料修改不影响授权；隐藏卡和收件确认链接需P03操作及以上，详见[本轮契约](docs/design/m2-01-roles-and-grants.md)。

当前业务时间和审计日界统一UTC，录入及编辑始终UTC；插件内可选UTC/浏览器本地显示，首次默认UTC，当前浏览器当前站点记住上次选择。真实桌面已验证跨日、分钟/秒精度、显示偏好及QSO编辑UTC回填，切换显示不改未保存输入；本轮新增页面窄屏尚未实际验收。旧`.7`冷备保留，8091此前按用户确认重建为UTC环境，本轮保留M0.9数据，两个旧实例及3条QSO的原字段对照通过。

停止测试环境并保留数据：

```powershell
docker compose -f compose.dev.yaml stop
```

M0-05已在当时`.7`固定版本下完成正常停机冷备，并将76个文件还原到新空卷；启动前逐文件哈希一致，业务对象、权限、审计待补项、派生库存和中文附件均通过恢复核验。当次构建119项Java、13项UI测试及原13组API回归通过；本轮UTC调整保留这些历史结果，没有重跑旧恢复归档。

恢复工具只使用独立8091源站与8092验证副本，命令及样本准备见[恢复契约](docs/design/m0-recovery.md)。Compose入口使用`exec java`使停止信号直接到达JVM；备份脚本拒绝异常停机，不把强制终止后的H2文件当作有效冷备。备份和运行清单保存在被忽略的`.dev/recovery/`，源站继续运行，验证副本已正常停止并保留数据卷及档案。`verify`会追加读取事件并消费待补项，每份新恢复副本只执行一次；新一轮需重新准备待补样本、快照和备份。当前证据限于单实例H2与本地附件，完整首期恢复按M6/M7补齐。
