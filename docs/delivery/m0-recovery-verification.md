# M0-05 最小备份恢复验证报告

日期：2026-10-18。**M0-05已完成，M0阶段退出条件已满足。** 本轮从实际冷备归档还原到新建空数据卷，并通过真实接口核对数据、权限、附件、库存和待补审计。下一项是 M1-01 最小后台与QSO；GAP-16、AC-10/26的完整范围仍按M6/M7完成。

[开发计划](phase-1-plan.md) · [恢复契约与后续清单](../design/m0-recovery.md) · [卷恢复证据](evidence/m0-recovery-volume.json) · [33项接口核验证据](evidence/m0-recovery-http.json)

后续变更：用户已确认[全局UTC及显示约定](../design/time-conventions.md)，并授权重建8091测试环境、保留本报告的旧冷备。该调整另见[UTC验证报告](utc-time-verification.md)；本次`.7`版本的归档、审计日界、样本数量及恢复证据保留原样，不视为新UTC环境的验证结果。

## 实现与环境

新增两个Python标准库脚本：`tools/m0_recovery.py`负责正常停机冷备、归档校验和新空卷还原；`tools/m0_recovery_verify.py`负责样本、备份基线及真实接口核验。既有登录工具只增加固定8091/8092参数和按来源隔离的会话，默认8091行为保持。

源为独立 `qsl-m0-halo`、`127.0.0.1:8091`、`qsl-m0_halo-data`；恢复副本为 `127.0.0.1:8092`，容器和数据卷同名 `qsl-m0-restore-20261018t140922z-78fe5b34`。原有8090站点未参与或修改。

两者使用 `compose.dev.yaml` 固定的 Halo 2.23.2 镜像、相同H2参数及普通插件 `3.0.0-m0.7`。本轮没有改变插件业务模型、接口、页面或版本；普通JAR的SHA-256仍为 `b4a4c39fbed761283879fca16c231f8b7e14206db5bc58e195150fb223f18eff`。

备份整个 `/root/.halo2`，同时保存Compose配置、容器启动参数和镜像摘要。完整归档、逐文件清单、快照和账号凭据留在Git忽略的 `.dev/`；公开证据只含必要测试标识、哈希和核验结果。

## 实际结果

| 检查 | 实际结果 |
| --- | --- |
| 正常停机 | 源容器退出码0、无OOM；停机后归档，源环境随后恢复就绪 |
| 实际还原 | 归档还原至新空卷；启动前重新读取目标卷，76个文件的大小及SHA-256全部一致 |
| 全量非Card对象 | 85个实例、85个活动、88条QSO、68个卡款、67个批次、31个日审计文档，共424个对象原文及版本一致 |
| 卡片内容 | 选定8张Card完整DTO及摘要一致，包含独立QSO快照、中文、精确频率、未知值、业务主体/时间、版本、软删/释放及待补标记 |
| 派生库存及关联 | 4个批次结果一致；专项样本初始4、正常卡1、软删未释放卡1、已释放卡1，恢复后占用2、可用2；为软删卡原QSO新建卡片仍返回409 |
| 账号与权限 | 4个原账号重新登录成功；角色定义、角色绑定及所有者/defaultActivityId保持；同名实例不混用，匿名/无权/其他所有者拒绝，含超管在内的通用Card读写仍阻断 |
| 配置与附件 | 原生存储策略、目录配置及测试ConfigMap原样保留；通过8092的原`/upload/`路径取118字节UTF-8附件，SHA-256一致 |
| 日审计 | 完整读取前原144条事件保持；随后8次完整读卡仅新增8条READ_CONTENT，原事件不变 |
| 待补审计 | 恢复后可发现持久待补项；两次retry只追加1条原CREATE事件，原ID、执行人、发生时间及业务字段保持，待补项清零 |
| 普通包隔离 | 恢复副本使用普通包，两个实验探针入口均404 |
| 构建与回归 | `gradlew build --console=plain`通过；119项Java测试无失败/错误/跳过，UI格式/类型及13项测试通过；既有13组API回归通过，准备待补样本的14项审计探针通过 |
| 文档与编码 | 14章、58需求、14决策、27场景及本地链接检查通过；132个项目文本文件UTF-8无BOM，Python语法与`git diff --check`通过；备份及凭据被Git忽略 |

33项接口核验全部通过。数据库文件的完整哈希覆盖所有持久对象，但HTTP逐项Card验证限定上述8张样本，未声称枚举验证全部Card。附件引用使用测试专用ConfigMap，未提前实现正式业务图片字段。

本次运行ID为 `20261018T140922Z-78fe5b34`。归档位于 `.dev/recovery/20261018T140922Z-78fe5b34/halo-home.tar.gz`，大小11,042,255字节，SHA-256为 `e982b0358f6d3727db37ab17c606f16bdbdf756302cc2437c784913eeed73572`；附件SHA-256为 `ea8283734f49364a72b35a689f25c0c87b651e3d55bdc12fff9c0e15eca3af63`。

## 发现并修正的停机问题

首次 `docker stop` 等待30秒后返回退出码137，未发生OOM。脚本拒绝生成备份，并重新启动源容器。排查发现固定镜像入口是未使用`exec`的shell，Docker的TERM没有转发给Java；容器日志未出现正常JVM关闭过程。该行为与对应版本的[官方Dockerfile](https://github.com/halo-dev/halo/blob/v2.23.2/Dockerfile)一致。

先对核实后的源容器Java进程发送TERM，观察其正常退出143；随后保留原卷，重建为带`exec java`的启动入口。`compose.dev.yaml`及恢复副本采用相同修正，使Java成为容器主进程。再次冷备时源退出0，恢复副本验收后停止也退出0。脚本仅接受0/143且无OOM的停机结果，137不能作为干净冷备证据。

启动就绪检查另处理本轮实际遇到的连接刚建立即关闭，仍限定180秒并在超时报错；不将接口错误当作成功。

## 复现顺序

前置：完成M0-01～04独立环境初始化及样本，保留 `.dev/m0-state.json` 中的测试账号和卡片样本。以下操作只适用于该开发环境。

```powershell
.\gradlew.bat build haloTestJar --console=plain
docker compose -f compose.dev.yaml up -d
python tools/m0_smoke.py install --jar build/libs/qsl-management-3.0.0-m0.7-halo-test.jar
docker compose -f compose.dev.yaml restart halo
# 等Halo就绪后，用既有探针准备持久待补样本
python tools/m0_audit_smoke.py probe
python tools/m0_smoke.py install --jar build/libs/qsl-management-3.0.0-m0.7.jar
docker compose -f compose.dev.yaml restart halo
# 等Halo就绪；fixture仅首次执行，已存在时沿用其稳定ID和附件
python tools/m0_recovery_verify.py fixture
python tools/m0_recovery_verify.py snapshot
python tools/m0_recovery.py backup
python tools/m0_recovery.py restore
python tools/m0_recovery_verify.py verify
```

`backup`记录运行目录到 `.dev/m0-recovery-run.json`，`restore`只接受本轮尚未恢复的归档，并创建新卷；不删除、清空或覆盖旧卷。`verify`从该运行目录中的`snapshot.json`读取期望值，并校验其SHA-256，不能误用后来重写的工作快照。

核验会新增重要读取审计并消费待补项，属于每个新恢复副本的一次性验收。重复完整执行需要新的待补样本、基线及恢复副本；不能把同一副本第二次核验后的审计增量误判成恢复损坏。四账号登录遇Halo限流时仅等待原生窗口，不降低宿主认证限制。

## 最终状态与后续边界

源8091保持运行，故意留下的源站待补审计也已通过受控接口补齐；两次重试仅一条原事件，样本仍保留。8092恢复副本已正常停止，容器、数据卷及归档保留供复查。需要查看已验收副本时可启动本报告记录的恢复容器；重新启动不等于重新完成一次恢复验收。

本轮只证明同版本、H2、本地附件的停机全卷恢复。未验证外部数据库、S3、在线备份、跨版本迁移、多副本、升级/卸载后全量数据保留。Halo原生逻辑恢复路径未在本轮执行；v2.23.2源码有清空ExtensionStore再恢复的步骤，不能据现行文档推断为合并恢复，见[实现源码](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/migration/impl/MigrationServiceImpl.java)。

后续对象、正式图片引用、导入原件、包裹/确认组、来物、全量授权及保留中的审计，按[恢复清单](../design/m0-recovery.md#5-失败边界与后续扩展)随阶段补入。M0完成不替代首期完整恢复验收。
