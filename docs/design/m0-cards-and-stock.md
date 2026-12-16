# M0-03 卡片与库存实施契约

> 性质：M0-03 已实现切片的工程说明，不替代 V0.48 原文，也不扩大首期业务范围。
> M0-03 已完成：真实 Halo 平台探针 13 项、HTTP 回归 9 组及实际容器重启回读通过；范围与证据见[验证报告](../delivery/m0-cards-verification.md)，不以模拟恢复代替真实重启。

[返回导航](../README.md) · [业务约束](implementation-contracts.md) · [M0-01/02 契约](m0-implementation.md) · [开发计划](../delivery/phase-1-plan.md)

## 1. 实现范围与对象

运行基线为 Halo 2.23.2 单实例，编译使用 Halo 2.23.0 API。三个新增对象均为 `qsl-management-v3.bi1kbu.com/v1alpha1` 下的 Halo Extension；稳定 `metadata.name` 用作业务 ID。

| 对象 | 本阶段保存的事实 | 暂未实现 |
| --- | --- | --- |
| `CardDesign` | 所属 `callsignId`、名称、创建及修改人员与时间 | 图片、版式、字段容量、编辑页面 |
| `CardBatch` | 所属实例、卡款 ID、名称、批次数量、初始可用库存、人员与时间 | 初始量修改流程、库存管理页面 |
| `Card` | 所属实例、卡款与批次 ID、卡款名称快照、QSO 快照、阶段、释放及软删事实、人员与时间 | 制作、打包、投递、眼球换卡、来物关联 |

Card 的当前阶段仅有 `CREATION`，表示已创建、待制卡。快照包含 QSO ID、活动 ID 及已实现的 QSO 字段；未知字段继续保留未知，不从当前档案补造。

本阶段受控建卡入口每张卡接受一条 QSO。存储结构与索引允许一张卡关联多条 QSO，探针仅用它验证冲突时完整回滚；这不表示 GAP-05 的对方一致性、容量及多 QSO 正式流程已经解决。

## 2. 受控 API 与权限

统一前缀为 `/apis/console.api.qsl.halo.run/v1alpha1/instances/{callsignId}`。

| 方法与相对路径 | 请求内容 | 成功结果 |
| --- | --- | --- |
| `POST /carddesigns` | `requestId`、`name` | 201；卡款详情 |
| `GET /carddesigns/{designId}` | 无 | 200；卡款详情 |
| `POST /cardbatches` | `requestId`、`cardDesignId`、`name`、`totalQuantity`、`initialAvailable` | 201；批次及派生库存 |
| `GET /cardbatches/{batchId}` | 无 | 200；批次及派生库存 |
| `POST /cards` | `requestId`、`batchId`、单元素 `qsoIds` 数组 | 201；卡片快照详情 |
| `GET /cards` | `page` 默认 1，`size` 默认 20、范围 1–100 | 200；分页列表，排除软删卡 |
| `GET /cards/{cardId}` | 无 | 200；完整快照，允许查看软删或已释放卡；M0-04要求返回前记录重要读取 |
| `POST /cards/{cardId}/release` | 当前 `version` | 200；释放后的卡片 |
| `POST /cards/{cardId}/soft-delete` | 当前 `version` | 200；软删后的卡片 |

沿用 M0 的所有者或超管权限切片：每次请求读取当前身份、实例访问权与封锁状态，并逐一校验卡款、批次、QSO、Card 的实例归属。P03 共享授权尚未接入，不能据此宣称完整权限矩阵已实现。

普通调用方不能通过通用 Extension API 绕过受控业务入口；存储组的 HTTP 写入由既有 `StorageWriteGuard` 拦截，包含超管。探针通过插件内部客户端创建测试数据，属于隔离测试路径。

## 3. 当前关联与独立快照

当前关联只有一个事实来源：`Card.spec.released == false` 时，该 Card 的 QSO 快照 ID 集合；已释放时为空集合。`deleted` 不参与此谓词。

Qso 不保存 Card 反向指针，批次不保存永久占用计数；索引是由 Card 派生的查询结构。创建和释放各只写一个 Card Extension，避免先写卡片、再写 QSO 关联造成跨对象半完成。

创建时复制当时的 QSO 内容和卡款名称。此后修改 QSO 或卡款，不改变已有卡片；卡片详情始终读取自身快照。释放只清除当前关系的派生结果，原 QSO 快照和释放事实继续保存。

业务软删仅写 `deleted` 与删除人员、时间；不使用 Halo 的物理删除流程，不释放库存或 QSO 关联。已软删卡仍可按 ID 核对，也可在允许的创建阶段明确执行释放。

## 4. 幂等、版本与正常冲突

创建请求使用 UUID `requestId`。对象 ID 由资源类型、实例、操作者和请求编号确定；同一请求重试返回原对象，命令内容不同则返回 409，不生成另一个对象。

建卡重试比较原命令的实例、操作者、批次与 QSO ID，不用重试时最新的 QSO 或卡款内容重新比较历史快照。因此创建响应丢失后可以原请求恢复，QSO 后续更正也不会导致旧请求重复建卡。

释放与软删必须提供非负版本。尚未执行的动作要求版本匹配，并使用 Halo 对象版本更新；过期版本返回 409。已执行的同一动作直接返回现状，不再次写入，也不重复恢复库存。

数量和版本请求字段只接受 JSON 整数，不接受小数、指数、字符串或超出 Long 范围的值。使用当前宿主 Jackson 3 的局部解码器，不覆盖全局配置；未知/缺省仍由业务必填规则处理。[Halo HTTP 解码器配置](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/infra/config/WebFluxConfig.java#L105)

| 情况 | 返回与处理 |
| --- | --- |
| 输入缺项、数量非法、M0 入口选择零条或多条 QSO | 400，拒绝写入 |
| 未登录、角色或实例无权访问 | 按现有认证与授权边界拒绝 |
| 指定资源不存在或不属于本实例 | 404，不泄露外实例对象 |
| 请求编号内容冲突、QSO 已占用、库存不足或负数、版本冲突 | 409，重新读取后处理 |
| 平台明确的唯一键或乐观锁冲突 | 409，不因正常竞争暂停整个卡片服务 |
| 索引未就绪、计数失败、未知写入结果 | 503，不返回伪造的零库存或成功 |

Halo 存储对象的 `name` 为主键，`version` 使用 `@Version`；真实探针另验证了同名创建异常和过期版本拒绝。受控服务以确定性 ID 和串行重试处理同请求重复，不依赖 Halo 内部异常类作为公开 API。[存储模型](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/store/ExtensionStore.java#L21)

## 5. 单实例并发与索引生命周期

`CardOperations` 串行安排 Card 写入及依赖 Card 索引的查询、判断，使请求不能在另一次 Card 写入中途读取占用结果。该顺序控制是进程内机制，不是库存预占或持久扣减账本。

`spec.currentQsoIds` 注册为派生多值唯一索引，未释放返回 QSO ID 集合，释放返回 `Set.of()`。Halo 2.23.2 在多值索引的 `compute` 内检查冲突并添加键；一次多 QSO 写入失败时回滚本次索引操作。因此不用单值 unique 索引代替，也不把单 JVM 索引描述为数据库唯一约束。[多值索引 L252–324](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/index/MultiValueIndex.java#L252)、[索引操作回滚 L61–108](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/index/DefaultIndices.java#L61)

插件启动完成全部 Scheme 注册及索引初始化后，才设置 CardOperations ready；停止时先撤销 ready。初始化失败不能让已有空索引被当成业务数据为空。Halo 的 SchemeAdded 监听器从数据库分页填充索引；`countBy` 自身只读取索引，并不提供业务可用性证明。[索引初始化](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/indexer/DefaultIndicesInitializer.java#L37)、[countBy](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/ReactiveExtensionClientImpl.java#L205)

Halo 正常写入顺序是数据库写入、内存索引更新、数据库事务提交。代码未提供数据库提交失败时回滚已完成内存索引的钩子，不能把收到错误一概理解成“未写入”。[doCreate / doUpdate](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/extension/ReactiveExtensionClientImpl.java#L398)

未知 Card 写入失败会将本进程的卡片索引状态标为待核对：暂停后续建卡、释放、软删、列表及库存统计，保留经过权限检查的直接 ID 回读。需重启 Halo，从数据库重新建立索引，再重试原命令；没有自动无限重试或通用补偿框架。

串行操作使用缓存订阅，使已开始的操作不随 HTTP 客户端断开而取消，并等待源操作结束才放行后续操作。结果仍由原 ID、请求编号和数据库对象核对；不会把断线当作执行成功。

## 6. 派生库存与异常批次

```text
occupied = countBy(Card, callsignId == 当前实例 AND batchId == 当前批次 AND released == false)
available = initialAvailable - occupied
anomaly = available < 0
```

占用计数不排除软删卡。创建一张卡计一张，释放后退出计数；没有单独的库存增减写入，也没有预占数量或自动动用备用数量。

新批次校验 `0 ≤ initialAvailable ≤ totalQuantity`。正常建卡前要求 `available > 0`；发现负数时保留真实负值并返回 `anomaly=true`，暂停该批次继续建卡，由人工核对。库存计数异常或没有返回结果时明确失败，不降级为 0。

当前串行受控入口减少了本实例内的竞争窗口，但未增加“所有来源、所有部署下绝不超卖”的业务承诺。索引就绪、恢复与单 QSO 唯一性仍须分别验证，不能因允许偶发负库存而放宽 QSO 单卡约束。

## 7. 验证边界与后续工作

独立 `src/haloTest` 探针只进入显式构建的测试 JAR，正式插件不包含探针 endpoint。测试入口要求超管，仅新建测试实例，不删除正常业务数据。

已执行通过的 13 项包括：不同 Card 名并发争用 QSO、多 QSO 部分冲突回滚、同名创建、过期版本、未知索引、未 ready、软删与重复释放、快照独立、负库存，以及创建/释放各自的写前失败与提交后应答丢失。

故障注入仅在测试代理中拦截指定 Card 的一次创建或更新，其余调用委派真实 Halo 客户端。重新创建服务对象只模拟服务状态恢复；实际容器重启、重建后回读、普通 HTTP 权限与幂等回归须查看[实际验证报告](../delivery/m0-cards-verification.md)。

M0-04已在本模型接入自然日审计：业务写入同存`pendingAudit`，追加后另一次Card更新确认；确认只提升存储版本，不改业务时间。普通列表改为摘要，完整详情及幂等命令重放留读取审计，通用Card读取被阻断；新增状态、待补列表和补记接口，详见[审计契约](m0-audit.md)。

尚未完成卡片页面、图片及正式卡款管理、完整多 QSO 业务、制卡确认与后续寄送阶段、共享授权、全量审计与清理、完整备份恢复。

本契约仅支持已验证的单 Halo 进程部署；不支持多个 Halo 副本共享数据库并同时写卡片，不提供跨进程锁。后续改变部署拓扑或 Halo 版本时，应重新验证唯一索引、写入时序、失败恢复及对象版本行为。

本轮观察到热替换 JAR 后出现旧类型/索引引用错误；本阶段的安装步骤包含重启 Halo，不将插件管理页显示 STARTED 等同于完整业务已验证。升级与恢复方案在 M0-05 继续收口。
