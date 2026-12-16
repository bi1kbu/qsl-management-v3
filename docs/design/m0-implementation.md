# M0-01／02 实施约定

更新：2026-10-18。本文记录已落地的工程选择和用户补充决定，不代替 V0.48 原文及完整首期范围。[开发计划](../delivery/phase-1-plan.md) · [验证报告](../delivery/verification-report.md)

本文保留 M0-01/02 初始实现；后续 M0-03 的新增卡片、批次、库存、并发与失败处理见[卡片与库存实施契约](m0-cards-and-stock.md)，M0-04见[日审计契约](m0-audit.md)，M0-05见[恢复契约](m0-recovery.md)和[恢复验证报告](../delivery/m0-recovery-verification.md)。M0-01～05及M0阶段现已完成，下一项为M1-01；当前安装与产物见根目录 README，完整首期恢复继续按M6/M7验收。

## 本次明确的业务口径

用户确认 GAP-11：正常手工新录入时，双方各至少填写一项已知资料。

| 我方资料 | 对方资料 | 新录入结果 |
| --- | --- | --- |
| 通联地点或网格 | 通联地点、邮寄地址或网格 | 允许 |
| 全空 | 任一项已知 | 拒绝 |
| 任一项已知 | 全空 | 拒绝 |
| 通联地点已知 | 仅邮寄地址已知 | 允许；对方通联地点和网格仍未知 |

`MY_CITY`、`MY_GRIDSQUARE`、`QTH`、`ADDRESS`、`GRIDSQUARE` 独立保存。邮寄地址不代表架台地点。历史导入允许缺项的规则不变，本次没有实现导入入口。

## 实际环境与支持边界

选择与本机已有开发站点相同的 Halo 2.23.2，在独立容器 `qsl-m0-halo`、独立数据卷 `qsl-m0_halo-data` 和本机端口 8091 验证。原有 8090 站点没有安装本次产物、修改配置或重启。

| 项目 | 本次版本 |
| --- | --- |
| Halo 镜像 | 2.23.2；compose 固定镜像摘要 |
| Halo Java platform／UI SDK | 2.23.0 |
| 编译 JDK | 21.0.8；Java release 21 |
| Gradle wrapper | 9.4.0；固定发行包 SHA-256 |
| Halo Gradle devtools | 0.6.2 |
| Node.js／pnpm | 22.13.1／10.13.1 |
| 构建目标 | `3.0.0-m0.2`，内部验证包 |

这是已验证环境，不构成其他 Halo/JDK 版本的兼容承诺。Java 依赖由 `gradle.lockfile` 固定，UI 直接依赖使用精确版本并由 `ui/pnpm-lock.yaml` 锁定传递依赖。源文件使用 UTF-8 无 BOM，新文件 LF；Java 编译和测试显式使用 UTF-8。

## 模块与数据

按当前业务能力组织 `callsign`、`qso`、`security` 和 `api`。入口解析协议、权限组件取得当前身份、业务服务编排 Extension 操作；不增加逐层转发接口或独立数据库。

| Extension | ID 与事实来源 |
| --- | --- |
| `CallsignInstance` | `metadata.name` 是稳定 callsignId；M0当时允许呼号文本重复，2026-11-17已改为全站主呼号唯一，见[网格兼容契约](grid-map-compatibility.md)；ownerUsername 与原始 createdBy 分开；ready 标记创建链路完成 |
| `Activity` | 默认活动 ID 由实例 ID 确定，固定关联该实例；当前没有新增普通活动、复制或删除默认活动的入口 |
| `Qso` | 固定 callsignId 和默认 activityId，保存通联事实、服务端操作者及时间；当前只提供创建和查询，没有迁移、编辑和删除入口 |

存储组为 `qsl-management-v3.bi1kbu.com/v1alpha1`。实例按所有者／ready／blocked 建索引，活动与 QSO 按 callsignId 建索引；列表用服务端分页，不把其他实例数据传到浏览器再过滤。

QSO 当前切片支持双方完整呼号、UTC 日期和开始时间、模式、波段、MHz 频率及双方位置资料。日期存储为 `LocalDate`，频率为 `BigDecimal`，API 用十进制字符串传输频率，避免 JavaScript 数字精度丢失。频率采用规范数值表示：`14.074000` 返回 `14.074`，相同数值的不同尾零不导致重复请求冲突，不把尾零解释为另一个测量精度字段。开始时间保留 `HH:mm` 或 `HH:mm:ss`，长度表达实际精度，不把未知秒补成已知秒。文本使用原始 Unicode，不生成重复的拼音数据。

模式、波段和网格依据 ADIF 3.1.8 检验。当前不根据波段编造频率，不自动推断台站位置；完整字段、子模式与交换适配在 M3 落实。报告、设备、功率尚不属于本次最小表单，不能声称已完成最低支持范围的全部字段。

## API 与权限

接口前缀：`/apis/console.api.qsl.halo.run/v1alpha1`。

| 接口 | 行为 |
| --- | --- |
| `GET /instances` | 当前账号有权的已完成实例；返回 canCreate |
| `POST /instances` | `{requestId,callsign}` 创建实例及默认活动；成功返回完整实例 |
| `GET /instances/{callsignId}` | 显式校验实例归属／封锁／完成状态；返回默认活动及 canWrite |
| `GET /instances/{callsignId}/qsos?page=1&size=20` | 实例内分页读取；服务端返回 total |
| `POST /instances/{callsignId}/qsos` | `{requestId,...通联字段}` 保存本实例默认活动下的 QSO |

M0 开放所有者及超管，完整共享授权在 M2。Halo 原生角色中勾选“QSL 管理 → 呼号管理员”模板可赋予本次能力。模板只授权受控 API 和 `plugin:qsl-management-v3:use` 菜单权限，不授予存储组读取或写入权限。每次请求查询当前 Halo 角色与对象所有者，不把前端按钮状态当授权。

`StorageWriteGuard` 通过 Halo 官方 `AdditionalWebFilter` 阻止对存储组的直接 HTTP 写入，包括超管；合法业务写入通过服务端 ExtensionClient 完成。M0-04进一步阻断所有身份的通用Card读取，完整内容统一通过受控接口留痕；其他类型的超管通用读取仍由平台权限控制，普通用户不可读取。当前最小备份方案见[恢复契约](m0-recovery.md)；HTTP限制不保证拥有服务器文件权限的人无法修改数据库。

业务输入错误返回 400，未登录 401，无权 403，资源不存在 404，重复请求内容冲突或未完成实例 409。非预期存储异常由 Halo 返回失败，不替换成空列表、0 或保存成功。

## 创建次序、幂等与失败

实例创建采用一个请求 UUID：以当前操作者和请求编号生成稳定实例 ID，先保存 `ready=false` 实例，再创建确定 ID 的默认活动，最后置为 ready。只有完整链路成功才向页面报告成功；同编号重试可补齐中断步骤，内容不同返回冲突。未完成实例不进入可用列表，也不能用于 QSO 创建。

QSO 请求编号按实例和操作者限定作用域。重复相同请求返回同一记录，重复编号不同内容拒绝；持久化失败不报告成功。创建响应丢失时只重读同一确定 ID 核对已存结果，不引入无限重试、通用补偿或库存预占框架。

前端为同一提交保留请求编号，修改内容或成功后开始新请求。编号当前仅在页面内存中保留，刷新后不能从页面续接未完成实例创建；M0-05已验证持久数据冷备恢复，不改变浏览器内存请求编号的生命周期。createdBy／createdAt 等元信息不是逐日业务审计。M0-04已接入卡片的最小日审计；本文实例及QSO写入的完整日审计仍随相应模块扩展，见[审计契约](m0-audit.md)。

## 页面作用域

仅注册团队管理总览、通联业务总览、录入日志和通联记录。一级标题、折叠箭头和二级选中由 Halo 原生菜单处理；没有另造侧栏。

当前实例通过 URL 查询参数 `callsignId` 传递。团队列表显示完整 ID 和时间以区分同名实例；未选择时明确提示选择，非法或无权 ID 不自动换成另一实例。实例改变时重建表单和列表状态，过期请求不能回填；已有未保存内容在离开前确认。查询错误与正常空结果分别呈现，读取不会修改业务对象的修改时间。

## 依据

- [Halo 官方插件入口及模板](https://github.com/halo-dev/plugin-starter)：采用官方工程和打包约定，精简未用部分。
- [Halo 官方路由与菜单](https://docs.halo.run/developer-guide/plugin/api-reference/ui/route)：宿主布局、父子菜单及权限。
- [Halo AdditionalWebFilter 扩展点](https://docs.halo.run/developer-guide/plugin/extension-points/server/additional-webfilter)：通用存储接口写入限制。
- [Halo 2.23.2 原生登录实现](https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/security/authentication/login/LoginAuthenticationConverter.java)：集成脚本使用原生 RSA 密码传输、CSRF 与会话，不关闭认证。
- [ADIF 3.1.8](https://adif.org.uk/318/ADIF_318.htm)：模式、波段、网格及字段语义。
