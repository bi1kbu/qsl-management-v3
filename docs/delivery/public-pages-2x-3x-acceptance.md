# 2.3.41 与 3.x 公开页面验收

## 3.0.54 复验

2026-12-17 · **本次修复与编辑器恢复通过**。2.x 对照沿用下方 2.3.41 原始记录。在 8092 上由 3.0.52 升至中间验证包 3.0.53，然后升级为 3.0.54，禁用浏览器缓存并强制刷新。实际使用 Halo 2.27.2、H2、默认富文本编辑器和 Edge 159。未验证其他编辑器及主题。

| 项目 | 最终结果 |
| --- | --- |
| 旧卡号 | 相同的 C1002 在直链和线上短码中均提示停用，不显示新申请表。签收、线下的旧号也只显示停用。查询短码不接收卡号 |
| 备注 | 两个原失败样例的留言框分别读到 `A+B`、`A & B`。带中文、加号、空格和 & 的组合也按原文显示，代码测试另覆盖百分号、井号、实体只解码一次及引号内的 `cardId=` 文本 |
| 插入和预览 | 在文章输入 `/qsl`、在独立页面使用「插入内容」，分别连续插入四种卡片，删除第二张再撤销。3.0.53 连续插入时光标可能跳到开头，3.0.54 保留光标位置，顺序复验通过 |
| 保存与公开 | 两篇内容分别补入带参数、旧卡号和普通文本样本。核对已持久化正文、重开后的六张预览和原短码。发布到本机隔离站后，两篇均匿名读到六个嵌入，预填值及停用提示与编辑内容一致 |
| 入口与布局 | 79 个 URL 状态及标题与 3.0.52 对照一致，76 个 200、3 个多段错误路径 404。另查 18 个 320 px 直达页样本。30 个基础嵌入、12 个编辑器发布嵌入、13 个参数样本和 5 个旧号及备注样本均未出现 iframe 横向溢出或高度不足。三个缺失实例请求如期返回 404 |
| 签收 | 另建并投递 BA1NEW 一张卡。错误呼号返回 404，正确呼号在文章内完成整组签收，普通专属链接、带旧 cid 的完整新链接及 Halo 重启后均回读同一确认时间 |

**环境观察**。短时连续加载参数页遇到 429，分批复测正常。热升级后独立页面有一次 `application-legacy-page.css` 返回 500，Halo 日志记录 `ZipException: invalid stored block lengths`。本机和容器 JAR 的 SHA-256 一致，压缩包全量校验通过。重启前后分别三轮读取 16 个公开页及控制台资源，响应字节均与安装包一致。重启测试站后两篇已发布内容、旧号与实例参数页复测未再出现此错误。该次热升级异常的根因尚未确定。

**构建**。Java 共 5,138 项，5,130 通过、8 跳过。前端 105 个文件 828 项测试全部通过，类型、格式、表格约定检查通过。Windows 上 Gradle 跟踪 pnpm 目录遇到缺失的 macOS 可选依赖链接，使用 pnpm 10.13.1 先执行 `pnpm install --offline --frozen-lockfile`，再执行 `.\gradlew.bat build --console=plain -x :ui:pnpmInstall --max-workers=2` 成功。安装包 `qsl-management-3.0.54.jar` 与包内声明一致。

[复验数据](evidence/3.0.54-shortcodes.json) · [编辑器重开截图](evidence/3.0.54-shortcode-preview.png) · [可复跑的编辑器脚本](../../tools/shortcode_editor_browser.py)（在本机测试站创建文章和独立页各一份草稿，发布及匿名复验另行执行）

## 3.0.52 初验记录

2026-12-17 · **部分通过**。两版共用的公开入口均能匿名打开，四种基础短码在文章和独立页面均能渲染。3.0.52 的线上换卡短码存在旧卡号处理不一致和备注失真两项问题。旧文含参数时需要复核，不能按完整兼容验收。

[逐 URL 结果及浏览器取值](evidence/3.0.52-public-pages.json) · [旧链接与签收约定](../design/public-query-and-legacy-pages.md) · [公开申请 A31](../design/fut-08-public-applications.md) · [使用手册](../operations/workflow-manual.md)

## 链接与短码对照

下表用 `旧` 指代 `/apis/api.qsl-management.bi1kbu.com/v1alpha1`，用 `新` 指代 `/apis/api.qsl.halo.run/v1alpha1`。根路径直接从站点域名后开始。长短路径均按 GET 验收。

| 功能及短码 | 2.3.41 入口 | 3.0.52 结果 |
| --- | --- | --- |
| 前台查询 `[qsl-card]` | `旧/cards/page` | 保留。新增 `/cards/page`、`新/cards/page`。按呼号主体查询，结果保留日志后缀 |
| 实体卡申请 | `/qsl_card` | 保留。另有 `新/public-applications/qsl`。两版都没有专用短码，`[qsl-card]` 是查询 |
| 线上换卡 `[qsl-online-exchange-card]` | `/online_eyeball`、`/oe`、`旧/ONLINE_EYEBALL` | 保留。另有 `新/public-applications/online`。表单能读取测试卡款，通知邮箱改为必填 |
| 线下确认 `[qsl-offline-exchange-card]` | `/eyeball`、`/eb`、`旧/EYEBALL` | 同地址和新增根路径 `/EYEBALL` 显示暂未开放，对应 `新/legacy-page/offline`。按约定不再提供匿名认领 |
| 签收 `[qsl-receipt-card]` | `/receipt_public`、`/rp`、`旧/receipt-public` | 保留。另有 `新/receipt`。原呼号与卡号改为收件呼号与虚拟包裹编号，也可使用新版专属链接 |

- 上表共用的基础入口及单个尾斜杠均返回 200，无 HTTP 重定向。2.x 根 `/cards/page`、`/EYEBALL` 返回 404，不能省掉旧前缀。3.x 的 `/oe`、`/eb`、`/rp` 加两个额外路径段均返回 404。
- 线上、线下、签收三类旧路径的单段卡号、`?cid=C1001`、`?cardId=C1001` 在 3.x 仅提供停用说明。签收参数场景的 HTML 标题仍是“收卡确认”，执行脚本后显示停用，未放行旧卡号。2.x 找不到线下卡 C1001 时返回 422，另用有效卡验证了正常路径。
- 3.x 新增入口另测了 `/qsl/invite` 和 `新/registration-invitation/page`（当前站点关闭注册）、`新/application-progress` 和 `新/application-correction`（无凭据提示链接不完整或无效）。只验入口与提示。
- 2.x 的编辑器提供短码插入与预览。核对两包的控制台脚本和源码，3.0.52 未注册对应的 `default:editor:extension:create`。本次通过 Halo 内容 API 发布短码，验证了前台渲染，未把编辑器操作计为通过。

## 3.0.52 的线上换卡短码问题（3.0.54 已修复）

| 复现输入 | 2.3.41 | 3.0.52 | 建议 |
| --- | --- | --- | --- |
| `[qsl-online-exchange-card callSign="BA1XYZ" cardId="C1002"]` | 嵌入 `/online_eyeball/C1002`，带入呼号 | 丢弃卡号并打开普通新申请表，仍预填呼号。同号直链 `/oe/C1002?cs=BA1XYZ` 与 `/online_eyeball?cardId=C1002&cs=BA1XYZ` 都提示停用 | 优先检查旧文，避免访客误发新申请。建议带旧编号的短码也提示停用，不用旧号查询新卡 |
| `[qsl-online-exchange-card remarks="A+B"]` 和 HTML 正文中的 `[qsl-online-exchange-card remarks="A &amp; B"]` | 旧短码不传备注 | 留言框分别为 `A B` 和 `A &amp; B`，预期为 `A+B` 和 `A & B`。中文及普通空格样例正常 | 修正前可改用正确编码的直链。两版实测 `/oe?cs=BA1XYZ&r=A%2BB%20%26%20C` 均得到 `A+B & C` |

第一项是短码与直链的处置差异，未观察到读取旧卡或越权签收。第二项是 3.x 预填问题。定位见 [ApplicationEmbedTransformer](../../src/main/java/com/bi1kbu/qsl/application/ApplicationEmbedTransformer.java) 的线上属性匹配与 URL 构造和 [申请页](../../src/main/resources/static/application-request.js) 的参数读取。现有[短码测试](../../src/test/java/com/bi1kbu/qsl/application/ApplicationEmbedTransformerTest.java)要求旧编号不拼为申请路径，未验证最终显示停用说明。

## 实际办理与迁移检查

- **查询与申请**。在两站分别录入 `BA1XYZ`、`BA1XYZ/P`、`BA1REC` 三条合成 QSO。使用旧查询长地址加 `?cs=BA1XYZ` 或 `?callSign=BA1XYZ%2FP`，2.x 分别命中一条，3.x 均命中两条。实体申请页手动查询 BA1XYZ 也分别返回一条和两条可申请记录。3.x 页面可见正文未出现合成私有地址标记。
- **实例与预填**。`[qsl-card callSign="BA1XYZ"]` 自动查询，两版线上短码都能预填访客呼号。3.x 查询、线上、签收可用 `callsignId` 指定本站实例，未填时进入默认 BY1ABC。指定有效 ID 能打开，指定 `missing` 的三个入口请求均返回 404，未回退。2.x 签收短码单独给 `callSign` 可以预填，3.x 忽略，需收件人填写。旧线下 `activityId` 在 3.x 不再办理。
- **有效旧卡**。另在 2.x 创建 C1002、C1003、C1004。文章签收短码带入 BA1XYZ 和 C1002，提交后回读已签收。线下短码带入 C1003 和测试活动，使用 `/eb/C1004` 提交线下确认后回读成功。3.x 带旧号的签收和线下短码均显示停用，符合预期。
- **新版签收**。3.x 实际建卡并投递一组一张。专属链接初始未签收。文章内用 BA1XYZ 和有效虚拟包裹编号读取返回 404，不显示卡片。换 BA1REC 后读取一张，二次确认成功。重开专属链接及在 `/rp?cid=C1001` 后附完整新凭据，均显示同一确认时间。未将凭据写入文章或证据文件。
- **迁移建议**。无参数的查询和线上短码可保留。更新签收说明，向收件人单独提供虚拟包裹编号或新版专属链接。清理依赖旧卡号、旧线下认领或签收呼号预填的文案。若需要指定发卡实例，使用 `[qsl-receipt-card callsignId="实例ID"]`，不要将收件信息或专属凭据写入短码。

## 复核范围

本机两个独立 Halo 2.27.2／H2，分别在 8091 和 8092 安装已有的 2.3.41 和 3.0.52。使用匿名 HTTP 客户端禁用自动跳转，逐版检查 79 个 URL。使用 Edge 159 无登录上下文，禁用缓存后刷新页面。每站的 `/archives/public-check-posts` 与 `/public-check-pages` 各含四种基础短码及两种呼号预填样例，`/archives/public-check-attrs` 和 `/archives/public-check-legacy` 补充参数与旧号样例。

文章测 320、390、1366 px，独立页面测 390、1366 px。两版共 60 个基础嵌入样本，滚动触发懒加载后检查页面和 iframe 尺寸，未见整页横向溢出或 iframe 高度不足。窄屏宽表仍需在表内横向滚动。3.x 桌面独立页连续加载曾触发申请及签收入口 429，限流窗口恢复后单独复测通过，证据记录复测结果。

仅验收以上两份安装包与本机主题。未验证从旧库原地升级、真实邮件、线上或实体申请最终提交、有效邀请及申请进度和补正完整流程，也未覆盖其他主题、手机真机和独立地图插件。初验未修改插件或重新打包。
