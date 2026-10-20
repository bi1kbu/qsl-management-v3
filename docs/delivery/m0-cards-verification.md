# M0-03 卡片与库存验证报告

日期：2026-10-18。**M0-03 已完成**：构建、真实平台探针、普通包 HTTP 回归及真实容器重启回读均通过。本报告保留M0-03当时的实现和产物证据；后续[审计报告](m0-audit-verification.md)和[恢复报告](m0-recovery-verification.md)已补齐M0-04/05证据，M0阶段已完成，首期完整验收仍按计划推进。

[开发计划](phase-1-plan.md) · [工程契约](../design/m0-cards-and-stock.md) · [M0-01/02 报告](verification-report.md)

## 本次交付

新增最小 CardDesign、CardBatch、Card Extension，以及卡款/批次创建和读取、卡片创建/列表/详情/释放/软删受控接口。保留现有菜单和页面，卡片页面在 M1 随完整流程接入。

Card 保存独立 QSO 和卡款名称快照；当前 QSO 关联只由未释放 Card 派生，QSO 不保存反向指针。建卡与释放各只写一个 Card，没有额外库存计数器或预占对象。批次可用量按未释放 Card 计数，包含软删卡。

本次只支持已验证的 Halo 2.23.2 单进程部署。未知 Card 写入结果会暂停卡片索引操作，直接 ID 读取仍可用于核对；需重启重建后重试原请求。这是针对该版本数据库提交与内存索引时序的处理，不构成跨进程唯一性保证。

## 环境与产物

沿用独立 `qsl-m0-halo` 容器、`qsl-m0_halo-data` 数据卷及 `127.0.0.1:8091`。原有 8090 站点未修改。Halo 2.23.2、Java/UI SDK 2.23.0、JDK 21.0.8、Gradle 9.4.0、Node 22.13.1、pnpm 10.13.1。

交付版本为 `3.0.0-m0.6`。普通 JAR 不包含平台探针；`-halo-test.jar` 仅在显式执行 `haloTestJar` 时构建，探针路由只向超管开放。

- 普通包：`build/libs/qsl-management-3.0.0-m0.6.jar`；SHA-256 `32257f73524b2ac6f6b2349e219eccf572d341a1dcf10cfe1f98a23f8805e52d`。
- 探针包：`build/libs/qsl-management-3.0.0-m0.6-halo-test.jar`；SHA-256 `fb238d2902d63b291220f103e4787908be27f3e94d6777364bb79cdb97e064a2`。

最终独立实例已换回普通包并重启。逐项检查 JAR 类与组件索引均无探针；以超管访问探针报告接口实际返回404。

## 验证层次

| 验证层 | 覆盖的可观察行为 | 状态 |
| --- | --- | --- |
| Java 规则及边界测试 | 创建幂等、旧快照重试、释放/软删、版本、归属、库存失败、串行与取消、严格整数输入 | 全部93项通过，0失败/错误/跳过；含新增61项 |
| 现有前端测试 | 页面状态、路由及表单回归 | 13 项通过；本次没有改动前端业务 |
| 真实平台探针 | 唯一索引、部分索引回滚、同名创建、版本冲突、计数不可用、快照与故障恢复 | 最终版本13项通过，[平台结果](evidence/m0-cards-platform.json) |
| 真实 HTTP 回归 | 所有新入口、并发重试、软删计数、释放、权限、直接存储入口和整数输入 | 新增9组通过，[HTTP结果](evidence/m0-cards-http.json)；原M0的13组也通过，[回归结果](evidence/m0-cards-regression.json) |
| 实际容器重启 | 卡片 ID/快照/状态及重建后库存一致，原 M0 链路保持 | 两个verify-restart命令均通过，[卡片重启结果](evidence/m0-cards-restart.json)；普通包探针路由404 |
| 文档及编码 | 结构化基线、引用、UTF-8无BOM、换行和差异空白 | 通过 |

规则测试中的内存替身只用于确定性覆盖业务分支，不作为 Halo 索引或数据库原子性的证据。

完整命令 `.\gradlew.bat build haloTestJar --console=plain` 成功，包含上述93项Java、13项UI、格式和类型检查；平台探针源集独立编译，普通构建不会包含其端点。构建仍有原生Gradle插件及测试中Halo旧JSON工具的弃用提示，未据此承诺其他版本兼容。

## 平台探针的实际断言

1. 两张不同 ID 的 Card 并发争用同一 QSO：一次成功、一次 `DuplicateKeyException`，最终仅一张落库且只有一个当前关联。
2. 多 QSO 索引写入途中遇到已有占用：本次 Card 不落库，已经写入的第一项索引回滚，该空闲 QSO 随后可正常建卡。此项只验证模型和平台回滚，不开放多 QSO 正式建卡流程。
3. 同名对象创建被拒；持旧版本更新产生 `OptimisticLockingFailureException`，不覆盖当前状态。
4. 未注册索引查询报错，不返回 0；服务尚未 ready 时返回 503，不能创建或查询伪造库存。
5. 软删后仍占一张；明确释放后占用归零；重复释放不增加版本，不重复恢复库存；新请求可以重新使用该 QSO。
6. 修改真实 QSO 与卡款后，旧 Card 保留原快照；同建卡请求重试仍返回原快照。
7. 用隔离探针构造占用大于初始量：返回负可用数和异常标记，受控入口拒绝继续创建，不动用批次数量差额。
8. 创建与释放分别注入写入前失败、真实写入完成后应答失败：请求明确 503，后续索引操作暂停；直接 ID 读取反映实际落库结果，恢复服务状态后按原请求续接，没有重复创建或释放。

最后四项故障组合使用代理包装真实 Halo 客户端，除此之外仍实际落库；重新构造服务对象只模拟服务状态恢复。它们没有模拟真实断电或数据库事务提交中断，不代替 M0-05 的备份恢复实验。真实进程重启另行验证。

## 本轮发现并处理的问题

- 数量和对象版本的 JSON 小数会被宿主默认转换截断。已增加仅作用于这三个请求字段的严格整数解码，避免 `200.9` 被存为 200、`version: 0.9` 被当作版本 0。Halo 2.23.2的HTTP实际使用Jackson 3，旧Jackson 2字段注解在此不生效；实现及14项解码用例已改为宿主实际的Spring 7/Jackson 3路径，最终HTTP确认小数、字符串和溢出值均400。不改变Halo全局JSON配置。[官方配置](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/infra/config/WebFluxConfig.java#L105)
- 测试安装脚本在升级已启用插件后重复写入启用状态，观察到 Halo 启动线程被中断及未 ready 路由。脚本改为只在禁用时启用，并等待目标版本和新的启动状态；已中断的上下文通过独立容器重启恢复。旧路由残留的具体内部原因不作为已经证实的结论。
- 发现宿主构建后的 `plugin.yaml` 版本带引号；安装验证按实际产物读取版本，避免将已经启动误判为超时。
- 从探针包热替换为普通包后，实测新建实例500，日志为 `No indices found for type: com.bi1kbu.qsl.callsign.CallsignInstance`，即使插件状态已STARTED。重启后所有HTTP用例通过。因此当前支持的安装步骤包含重启，不承诺无重启热升级；具体宿主类型引用问题留M0-05升级/恢复验证，不通过保留旧类或另建兼容层掩盖。

## 重现方式

仅在独立 8091 环境执行；测试创建新样本，不清空旧数据。先完成根 README 的初始化和账号准备。

```powershell
.\gradlew.bat build haloTestJar --console=plain
python tools/m0_smoke.py install --jar build/libs/qsl-management-3.0.0-m0.6-halo-test.jar
docker compose -f compose.dev.yaml restart halo
# 等待 Halo 启动后：
python tools/m0_cards_smoke.py probe
python tools/m0_smoke.py install
docker compose -f compose.dev.yaml restart halo
# 等待 Halo 启动后：
python tools/m0_cards_smoke.py test
python tools/m0_smoke.py test
docker compose -f compose.dev.yaml restart halo
# 等待 Halo 启动后：
python tools/m0_cards_smoke.py verify-restart
python tools/m0_smoke.py verify-restart
python docs/tools/structure_baseline.py --check
```

Halo 重启后会话需要重新登录；若集中测试触发其原生登录限流，等待限流窗口恢复后再执行，不关闭认证或放宽限流。

## 尚未完成

本报告保留M0-03完成时的切片证据；后续[M0-04自然日审计](m0-audit-verification.md)及[M0-05最小恢复实验](m0-recovery-verification.md)也已完成。M1卡片页面、图片、确认制卡、打包投递与公开确认尚未交付。GAP-02/15/18仅补充局部证据，多QSO业务、批次基准修改、来物关联、完整阶段流转和全量恢复仍按原计划完成；不关闭完整首期验收项。
