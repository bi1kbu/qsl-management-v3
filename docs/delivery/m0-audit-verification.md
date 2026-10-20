# M0-04 自然日审计验证报告

日期：2026-10-18。**M0-04已完成**：构建、真实平台探针、普通包HTTP及实际重启补记均通过。此报告只覆盖 M0-04 最小切片，不将 AC-23、GAP-03 或整个 M0 标为完成。

[开发计划](phase-1-plan.md) · [实施契约](../design/m0-audit.md) · [M0-03 报告](m0-cards-verification.md)

后续变更：用户已确认[全局UTC及显示约定](../design/time-conventions.md)，当前调整结果另见[UTC验证报告](utc-time-verification.md)。本报告保留`.7`版本按`Asia/Shanghai`日界执行的原结果、数据与哈希，不将其改写为UTC验证证据。

## 行为变化

Card 创建、释放、软删除将事件随业务状态持久保存，再追加自然日审计并确认。未完成的审计可通过受控状态和待补列表发现；重试保留原操作者、时间和前后值，不重复追加原事件。

完整卡片 GET 和返回完整快照的幂等 POST 重放均留读取审计，读取审计失败不返回内容。普通列表与状态只返回摘要；通用 Card 存储读取禁止，防止绕过取数留痕。日审计先按实例和对象过滤，再分页及统计，普通呼号管理员不能取得整日全站内容。

当前使用 `Asia/Shanghai` 日界线，事件保存 UTC 时间。保留期 365 天、范围 1–3650 天仅为记录的工程候选，尚未实施配置和自动清理。

## 环境与产物

沿用 Halo 2.23.2、Java/UI SDK 2.23.0、JDK 21.0.8、Gradle 9.4.0、Node 22.13.1 和 pnpm 10.13.1。实际验证只使用独立 `qsl-m0-halo`、`127.0.0.1:8091` 和既有测试数据卷；原有 8090 站点未修改。

版本 `3.0.0-m0.7`：

- 普通包 `build/libs/qsl-management-3.0.0-m0.7.jar`，SHA-256 `b4a4c39fbed761283879fca16c231f8b7e14206db5bc58e195150fb223f18eff`。
- 测试包 `build/libs/qsl-management-3.0.0-m0.7-halo-test.jar`，SHA-256 `2a75d223d0b803ff1d03ab3f2f4a49572e6a5e3e69c6508ae1fa1a43441a8f79`。

已检查普通包中无两个平台探针的类和组件索引；测试包仅用于独立环境，探针还要求超管身份。每次更换 JAR 后均完整重启 Halo，不把热升级状态作为有效验证环境。

## 验证结果

| 层次 | 实际结果 |
| --- | --- |
| 完整构建 | `gradlew build haloTestJar --console=plain` 通过；119 项 Java 测试，0 失败、错误或跳过；前端格式、类型及13项测试通过 |
| 审计平台探针 | 14 项通过；真实并发 CAS 观察到4次乐观锁冲突，最终5条事件完整；同日初建、去重、跨日、故障前后状态、重要读取及持久待补样本均通过 |
| 卡片平台回归 | 原13项唯一关系、版本、索引、库存及失败恢复探针通过 |
| 普通包 HTTP | 审计10组通过，包含幂等取数留痕、必要前后值、普通摘要、实例/对象过滤、分页、五类身份及原始存储保护；[HTTP证据](evidence/m0-audit-http.json) |
| 实际重启 | 事件、快照、业务时间与版本保持；待补项经索引重建后可发现、两次补记仅一条原事件；两个探针入口均404；[重启证据](evidence/m0-audit-restart.json) |
| 文档与编码 | 14章、58需求、14决策、27场景和本地链接基线检查通过；127个文本文件UTF-8无BOM，Python语法与`git diff --check`通过 |

审计平台原始结果见[14项探针证据](evidence/m0-audit-platform.json)。原M0的13组API、卡片9组HTTP、13项平台及重启回归均通过，汇总见[回归证据](evidence/m0-audit-regression.json)。最终运行普通包。

单元测试使用替身验证规则；平台探针实际调用 Halo Extension 客户端和数据库，部分测试仅在明确的调用边界注入一次失败，不把新建服务对象等同于重启进程。另保留一份业务已保存但尚未写入日文档的 Card，交由外部脚本在真实容器重启后发现和补记。

## 发现及修复

1. 初轮真实探针发现 Card 未持久化，错误链确认是 Halo 写前 `SchemaViolationException`。创建事件的前值需要显式 `null`，但只声明 Java `String` 不代表存储 Schema 允许空值。为前后值增加 Halo 官方模型同样使用的 `@Schema(nullable=true)`，保留真实空值；补充真实 Schema 生成和序列化回归，再完成全部平台探针。
2. 复核发现重复创建、释放或软删命令会返回完整快照，若只保持原业务事件唯一，会构成无留痕取数入口。重放统一追加独立 `READ_CONTENT`，原业务事件仍唯一；读取审计失败时拒绝返回内容。
3. 普通 Card 列表原先返回完整快照，通用存储超管读取也可绕过受控取数。普通列表改为摘要，并对全部身份阻断原始 Card GET/HEAD/list/watch；按 ID 的摘要入口仍可用于失败核对。

Gradle 曾遇本项目生成类被守护进程占用，停止空闲 Gradle daemon 后构建通过；没有删除源码或更改依赖来绕过。构建仍有既有 Gradle 废弃项及 Halo 存储测试用 `JsonUtils` 的弃用警告，不将其描述为零警告构建。

## 复现顺序

```powershell
.\gradlew.bat build haloTestJar --console=plain
python tools/m0_smoke.py install --jar build/libs/qsl-management-3.0.0-m0.7-halo-test.jar
docker compose -f compose.dev.yaml restart halo
# 等待独立 Halo 启动完成
python tools/m0_audit_smoke.py probe
python tools/m0_cards_smoke.py probe
python tools/m0_smoke.py install
docker compose -f compose.dev.yaml restart halo
# 等待独立 Halo 启动完成
python tools/m0_audit_smoke.py test
python tools/m0_cards_smoke.py test
python tools/m0_smoke.py test
docker compose -f compose.dev.yaml restart halo
# 等待独立 Halo 启动完成
python tools/m0_audit_smoke.py verify-restart
python tools/m0_cards_smoke.py verify-restart
python tools/m0_smoke.py verify-restart
python docs/tools/structure_baseline.py --check
```

每次测试创建独立样本，不清空既有数据卷。实际重启审计断言先查询摘要及原事件，之后才读取完整内容并产生新读取事件；待补样本只修复一次，需要重跑时先由探针生成新样本。登录仍使用 Halo 原生会话，触发明确限流时等待后重试一次。

## 后续边界

本轮只覆盖 Card 三种写入和完整内容读取。其他业务对象的全量日审计、共享权限后的审计资格、批量字段变化、日文档容量、保留配置、清理与迟到补记竞争继续随对应模块和 M6 验证。已有无待补标记的旧测试数据不补造历史。

本报告的重启回读不替代备份恢复实验。后续[M0-05](m0-recovery-verification.md)已实际恢复数据、配置、账号及附件样本，包含DailyAudit和Card待补事件；M0阶段已完成，下一步为M1-01。
