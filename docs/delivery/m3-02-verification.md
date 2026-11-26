# M3-02 验证记录

日期：2026-10-23。状态：**功能完成，后台窄屏验收暂缓；任务复选框保持未勾选**。最终普通包`3.0.0-m3.2.2`已通过完整构建与自动检查（676项Java、103项UI）；真实Halo同JVM新服务恢复探针及M3-02 HTTP主流程91/91通过；管理员桌面完成上传、导入及历史缺项编辑核对并留图。最终普通包`3.0.0-m3.2.2`已构建、部署并完成真实Docker重启；原有桌面流程已通过。用户现已确认单原件16MiB上限，服务端边界HTTP验证已通过；前端超限禁用与合法文件恢复选择已完成最终桌面核验；M3-02功能完成，后台窄屏验收按用户决定暂缓。范围与已确认选项见[实施契约](../design/m3-02-import-tasks.md)。

## 当前实现范围

已接入导入入口与持久化批次/逐条结果、ADI/ADX预览映射和确认、实例/活动选择、原件来源追溯、后台任务与人工继续、导入QSO来源信息及历史缺项编辑路径。原件通过当前用户中心策略使用Halo原生本地附件保存，保留原始字节并可查询公开链接和本地文件存在状态。已落实同实例同字节文件复用批次、疑似项待核对、页面关闭后继续、重启后人工继续、超管删除原件后保留批次及结果；不积累共享资料。

## 本轮已验证

- 完整构建和自动检查：`.tmp/m3-02-build.log`记录`.\gradlew.bat build --console=plain haloTestJar`成功。Gradle Java测试XML合计671项，失败、错误、跳过均为0；UI 20个测试文件、103项通过，格式检查、类型检查、测试及打包通过。`haloTestJar`成功。较早的M3-02构建及`3.0.0-m3.2.1`证据保留为历史；最终构建日志`.tmp/m3-02-limit-build.log`通过，Java 676项、UI 20文件103项均通过。[`evidence/m3-02-limit-build-and-restart.json`](evidence/m3-02-limit-build-and-restart.json)记录`3.0.0-m3.2.2`、SHA-256、包大小、Docker启动、probe端点404及普通jar不含probe类。
- 真实Halo平台探针：[`evidence/m3-02-platform.json`](evidence/m3-02-platform.json)通过同一JVM内新建服务后的批次/逐条记录持久化、原件字节哈希、来源回读、公开链接、P02越权读取拒绝、QSO提交后故障注入及安全重试保护后续人工编辑、创建审计仅一条和重启后人工继续要求。它验证同JVM新服务恢复，不等于真实Docker/JVM重启。另有[`evidence/m3-02-platform-restart-prepare.json`](evidence/m3-02-platform-restart-prepare.json)记录真实重启前持久状态准备完成。
- HTTP主流程：[`evidence/m3-02-http-smoke-resume-utf8.json`](evidence/m3-02-http-smoke-resume-utf8.json)的91项断言全部通过。覆盖ADI/ADX及UTF-8来源原字节读取、有效APP/USERDEF扩展值和定义回读、缺字段确认门槛、疑似相似项不合并、跨实例读取拒绝、普通用户附件DELETE被保护为403、超管删除原件为200，以及删除后批次/逐条结果/QSO保留、UTF-8原件仍可读、既有M3-01业务回读不变。早先附件保护链路返回401的失败记录保留于`m3-02-http-smoke-resume-utf8-owner-delete-401.json`和`...superadmin-delete-401.json`；调整Halo安全链扩展点后，本次91项复测通过。最终普通包真实重启后的HTTP回读[`evidence/m3-02-http-restart.json`](evidence/m3-02-http-restart.json)30项断言通过，记录批次、QSO来源、原件缺失标记、旧数据快照保留；真实Docker重启恢复验证[`evidence/m3-02-platform-restart.json`](evidence/m3-02-platform-restart.json)26项断言通过，验证READY条目重启后不自动执行、人工继续后复用原QSO、保留重启前人工编辑和来源，且QSO及CREATE_IMPORT审计均未重复。
- 16MiB前端边界：[`evidence/m3-02-file-limit-ui.json`](evidence/m3-02-file-limit-ui.json)及[`evidence/m3-02-file-limit-desktop.png`](evidence/m3-02-file-limit-desktop.png)在最终普通包实测：选中16MiB+1文件立即显示红色提示并禁用上传；改选合法文件后提示清除、按钮恢复，无须上传该文件。
- 16MiB服务端边界：[`evidence/m3-02-file-limit.json`](evidence/m3-02-file-limit.json)真实HTTP 7/7通过。恰好16,777,216字节原件被接受，原字节哈希不变且可读/预览；多1字节返回413并提示拆分，且不创建批次或附件。该证据是边界检查，不是大文件压力测试，也不证明峰值内存或并发/大批量负载。
- 管理员桌面流程：[`evidence/m3-02-import-desktop.png`](evidence/m3-02-import-desktop.png)、[`evidence/m3-02-import-list-desktop.png`](evidence/m3-02-import-list-desktop.png)及[`evidence/m3-02-ui.json`](evidence/m3-02-ui.json)记录前一普通包`3.0.0-m3.2.1`的桌面主流程：真实上传前公开原件提示、两条记录预览（其中一条缺日期/时间/模式）、明确确认缺少查重字段、后台完成、离开详情后任务仍可访问，以及两条导入记录进入QSO详情。历史缺项编辑将QTH设为“桌面核对地点”并成功保存，日期、时间、模式及我方完整呼号仍未知。普通包刷新后验证UTC↔Asia/Shanghai列表时间相差精确8小时，再切回UTC；真实重启后重新打开的两条批次仍显示完成、来源信息和入口完整。此前修正的通用表单必填提示及`referenceEnabled=false`卡片快照误提示也在普通包刷新后核对。
- 更早基础解析阶段644项Java、100项UI通过，保留为历史阶段结果，不替代当前构建证据。

## 尚待验证与决定

最终普通包`3.0.0-m3.2.2`构建、部署、真实Docker重启和服务端16MiB边界HTTP验证均通过。最终普通包前端超限禁用/提示与合法文件恢复已通过桌面核验，截图已归档。仅后台窄屏验收按用户决定暂缓。已记录的失败与修复包括：真实Halo的`halo.work-dir`属性类型与实现假设不一致、测试夹具RIG类型/nullable断言问题、附件保护过滤器执行时认证上下文尚未建立导致401；相关修复后的当前构建/HTTP重测证据如上，旧失败证据保留，不作为当前通过项。

用户已确认单个原件上限为16MiB（16,777,216字节）：真实HTTP已验证上传上限与恰好16MiB原件读取/预览，自动化测试另覆盖已存原件超限读取拒绝，前端提示及超限选择禁用已通过桌面核对。该限制不代表峰值内存、并发或大批量负载保证，未做大文件压力测试；外部软件互导属于M3-04/M3-05范围。原件与Extension对象的实际冷备/空卷恢复未在本轮重做，仍按M6/M7相关验收执行。来源身份及可靠匹配/人工合并留M3-03。M3-02功能完成；后台窄屏验收按用户决定暂缓，任务复选框保持未勾选。

## 2026-11-26 双方网格核对

以一份字段名小写、同时含 `QTH`、`GRIDSQUARE`、`MY_CITY` 和 `MY_GRIDSQUARE` 的虚构 ADI 在 8098 的 `rc.56.manual-navigation`、`rc.57` 各走一遍真实上传、预览、确认导入、记录回读和 Chrome 详情。四项分别保存且来源原值一致，`rc.57` 的页头也只显示呼号。测试前临时调整了 8098 测试站附件策略并在上传后恢复。ADI／ADI_UTF8／ADX 与导入确认的自动化回归通过。未核对用户报告的原文件，也未改写既存记录。2.3.35 曾把 `GRIDSQUARE` 写入 QTH，旧值证据见[网格地图兼容核验](grid-map-compatibility-verification.md)。

## 2026-11-26 实际ADI上传415核验

用户提供的实际文件已在8098复现：原限制与界面“无限制”均返回415，临时清空类型列表后上传成功，34条记录预览全部有效。原设置已恢复，测试附件已删除，未确认导入。见[专项核验](m3-02-file-type-verification.md)；本轮定位问题，尚未修改附件适配或原件留存规则。
