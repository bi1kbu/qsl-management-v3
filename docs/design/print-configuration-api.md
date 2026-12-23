# 打印工具 v1 · 同呼号实例共享模板和标定

2026-12-23，3.0.63 起供 3.x 控制台与独立套打程序 `qsl-print` 接入。业务取数见[卡片、信封和寄件资料](print-tool-api.md)，实测范围见[验证记录](../delivery/print-tool-verification.md)。本次仅修改 3.x。网页负责文件管理，套打程序负责选择本机队列、预检、试打和正式打印。

## 能力协商

3.0.63 开始提供两个共享集合和六种操作。3.0.64 在 `GET /print-info` 的顶层加入可选对象 `printConfigCapabilities`。[实际响应](print-tool-api.md#接入流程)使用原来的个人令牌、`no-store` 和 `apiVersion = 1`。每次连接或刷新列表时重新读取，不根据更高的插件版本推断未知能力。缺少对象或某个属性时按下表回退。

| 属性 | 3.0.63 缺省 | 3.0.64 | 含义 |
| --- | --- | --- | --- |
| `systemFields` | false | true | v1 模板可以保留系统键和发射地点优先级 |
| `maxImagePixels` | 16777216 | 25000000 | 每个 PNG 或 JPEG 的最大宽高乘积 |
| `maxVerificationSheets` | 2 | 10 | 一份实测标定可带的复测页数上限 |
| `numericPaperSource` | false | true | 驱动快照可带规范的十进制纸源字符串 |

旧站遇到系统字段、过大的图片或过多复测页时，提示用户升级站点，保留原文件。不能删除字段、缩图、裁页后静默提交。旧站不能接收数字纸源时，客户端可明确提示仅在本次上传副本中省略可选的 `driverSnapshot.effectivePaperSource`，不得改写本地文件、实际纸源或唯一键。

以下文件均为无个人资料的合成样例。上传时将整个对象放入 `content`。样例标定只用于检查格式和往返，不能证明某台设备适用。

- [双通联卡片](../delivery/print-shared-samples/system-qso.template.json)以 125 × 175 mm 画布旋转 90°，实际进纸为 175 × 125 mm。
- [信封地址](../delivery/print-shared-samples/system-address.template.json)独立绑定收件、寄件和英文寄件的两行地址。
- [v2 实测格式标定](../delivery/print-shared-samples/measured-v2.printer.json)包含三页合成读数、纵向比例和驱动纸源 `"256"`。

## 身份与选择实例

1. 用 Halo 个人令牌请求 `GET /print-info`，检查 `apiVersion = 1` 和 `pluginVersion`。早期 v1 没有下列接口，不能只按协议号判定可用。生产用 HTTPS，请求头使用 `Authorization: Bearer <PAT>`。令牌不要写入配置或日志。
2. 从 `GET /print-instances` 选择 `callsignId`，不要用显示呼号、文件名或本机 ID 代替。切换站点、账号或实例时丢弃之前的列表和选择。读取与每次修改都重新校验当前资格。
3. 账号须具备操作员及以上身份和「打印工具」，令牌只需勾选「打印工具」。呼号管理员默认继承该节点。沿用 `qsl-management-print-read`，**原节点的账号及个人令牌现在也可写共享配置**，升级时请复核已有授权。业务取数继续只读。
4. 可打印该实例的成员，包括 P03 只读成员，在未封锁时可新增、更新其他成员上传的文件。删除还需本实例 P03 管理。实例封锁沿用已有读取规则，不能更改文件。根据下列列表中的 `canWrite`、`canDelete` 控制按钮，不能据用户名称或文件创建者自行推断权限。

## 端点与对象版本

统一前缀为 `/apis/console.api.qsl.halo.run/v1alpha1`，下表的 `{C}` 分别替换为以下路径。每个路径参数单独 URL 编码。

- 套打模板用 `/print-instances/{callsignId}/templates`。
- 打印机标定用 `/print-instances/{callsignId}/printer-profiles`。

| 操作 | 方法和路径 | JSON 请求体 | 成功响应 |
| --- | --- | --- | --- |
| 列表 | GET `{C}` | 无 | `{items: Summary[], canWrite, canDelete}`，按修改时间倒序，不分页，不含文件正文 |
| 查看或下载 | GET `{C}/{id}` | 无 | `{summary: Summary, content: object}` |
| 新增 | POST `{C}` | `{requestId, content}`，标定可加 `printerModel` | Summary |
| 显式更新 | PUT `{C}/{id}` | `{version, content}`，标定可加 `printerModel` | Summary |
| 删除 | POST `{C}/{id}/delete` | `{"version": 4}` | Summary，`deleted = true` |
| 补记审计 | POST `{C}/{id}/retry-audit` | `{"version": 4}` | Summary，`auditPending = false` |

成功为 HTTP 200。文件使用 UTF-8 JSON，写入须用 `Content-Type: application/json`。正文 `content` 直接放对象，不用字符串、整个文件的 Base64 或 multipart。共享文档限 8 MiB，含外层参数的请求限 8 MiB + 4096 字节。转义后还需能放入单对象备份。删除和补记的请求体限 4096 字节。拒绝重复 JSON 键、尾随内容和不支持的结构。

以下为标定列表的脱敏示例。模板没有适用的型号、方向、纸源和进纸方式，四个字段返回 null。宽高单位为毫米，模板摘要取整页旋转后的物理宽高。

```json
{
  "canWrite": true,
  "canDelete": false,
  "items": [{
    "id": "print-config-7c1b16d2-39b7-48e3-8772-08516120eff0",
    "callsignId": "instance-a", "version": 4,
    "name": "Test Printer 175 × 125 mm", "formatVersion": 1,
    "printerModel": "Test Printer", "widthMm": 175, "heightMm": 125,
    "orientation": "landscape", "paperSource": "driver-default", "feedMode": "manual-single",
    "updatedAt": "2026-12-23T01:20:00Z", "updatedBy": "operator-a",
    "auditPending": false, "deleted": false
  }]
}
```

- 服务器 `id` 唯一标识共享记录。取详情后核对 `summary.id`、`callsignId` 和 `summary.version`。详情版本变动先提示重新确认。下载时只将 `content` 保存为 UTF-8 JSON。
- `summary.version` 是并发控制用的整数，更新、删除和补记必须原样回传。操作后使用新响应，不能自行加一。`content.version` 是文件格式版本，对应 `summary.formatVersion`。
- 新增使用新的标准小写 UUID 作 `requestId`。响应丢失时同一操作者在同一实例、同一类文件重发原请求可取得当前摘要。改过内容须换编号，已删除记录不能靠重放复活。更新使用完整文件，不做局部合并。更新超时先重新读取比对。

## 上传套打模板

向 `{C} = /print-instances/{callsignId}/templates` 发送 POST。以下是单文本框示例，字段名由模板定义，客户端负责将业务字段绑定到模板字段并预检。

```json
{
  "requestId": "fdec3efb-1f3f-484f-89ad-a48176581756",
  "content": {
    "format": "qsl-print-template", "version": 1, "unit": "mm",
    "id": "example-envelope", "name": "3 号信封",
    "page": {"width": 175, "height": 125},
    "fields": [{"name": "recipient_name", "type": "string", "required": true}],
    "assets": {}, "background": null,
    "elements": [{
      "type": "text", "id": "name", "binding": "recipient_name",
      "x": 18, "y": 26, "width": 85, "height": 10,
      "font": {"family": "Microsoft YaHei", "sizePt": 14}
    }]
  }
}
```

支持 `qsl-print-template` v1。保留文档 ID、字段、布局和顺序，允许同名模板，名称去首尾空白后 1～200 字符。整页 `page.printRotation` 可省略或为 0、90、-90。支持 text、line、rect、image，3.0.64 的内嵌 PNG 或 JPEG 单图最多 25,000,000 像素，先检查图像头再解码，损坏、超限或类型不符会被拒绝。网页与桌面端应在上传前移除整个 `printerProfile`，包括 `embedded`。服务端剥离整个内置标定节点，旧 `id/file` 引用继续检查文件名并移除。固定文字、字段标签、图片和模板 ID 会共享，避免写入真实收件人、本机路径或凭据。

### 模板系统字段

`fields[]` 保留原有 `name`、`type`、`label`、`required`，新增可选 `systemKey` 和 `qthPriority`。文本框的 `binding` 仍然引用字段名。示例仅展示卡片中的两个字段。

```json
[
  {"name":"对方呼号","type":"string","systemKey":"qsos[0].call"},
  {"name":"发射地址","type":"string","systemKey":"qsos[0].stationLocation",
   "qthPriority":["myGridsquare","myCity","myCityIntl"]}
]
```

- 按 `qsl-print` 的 `system_fields.py` 和 `model.py` 核对，版本为 `3d72b4a`。[字段目录](../../src/main/java/com/bi1kbu/qsl/printing/PrintSystemFields.java)共 100 项，其中 40 项是 `card`、`eyeball`、`recipient`、`sender`、`parcel` 的完整路径，另 60 项为 `qsos[n]` 的成员。严格区分大小写，禁止任意表达式、未知属性和多层索引。`n` 为 0 或 1～6 位无前导零的 ASCII 正整数。服务端只检查字符串，不执行取值或按索引分配空间。
- 每个完整系统键只定义一次，多个文本框可以复用同一字段。仅 `qsos[n].stationLocation` 必须携带优先级，其他系统字段不能携带。无系统键的自定义字段可以携带优先级。
- 优先级为非空数组，只能从 `myGridsquare`、`myCity`、`myCityIntl` 中选择且不重复。保存时保留顺序，客户端在对应通联内取第一个非空值。不同通联独立选择，不从邮寄资料补值。
- 卡片与信封分别设计。`recipient.addressLine1`、`recipient.addressLine2` 分别绑定收件的两行。寄件用 `sender.addressLine1`、`sender.addressLine2`，英文用 `sender.addressLine1En`、`sender.addressLine2En`，空行不上移。保留字段顺序、元素顺序、打印开关、字体与坐标。

## 上传打印机标定

向 `{C} = /print-instances/{callsignId}/printer-profiles` 发送 POST。以下示例的 `content` 也展示了共享下载格式。

```json
{
  "requestId": "2ef41984-ded0-4318-a3ea-1329f7e166e9",
  "content": {
    "format": "qsl-print-printer-profile", "version": 1, "backend": "qt-native",
    "printerModel": "Test Printer",
    "media": {
      "widthMm": 175, "heightMm": 125, "orientation": "landscape",
      "paperSource": "driver-default", "feedMode": "manual-single"
    },
    "driverSnapshot": {"dpiX": 300, "dpiY": 300, "printableCommandRectMm": null},
    "calibration": {
      "model": "translation", "correctionMm": {"x": 0.5, "y": -0.2}, "safetyInsetMm": 0.5,
      "measuredPaperRectMm": {"x": 4, "y": 4, "width": 167, "height": 117},
      "validatedAt": "2026-12-23T01:15:00Z"
    }
  }
}
```

- 上传界面增加“打印机名称（型号）”，已有型号则显示，否则默认用驱动名。通用驱动应人工核准具体型号。服务端依次取外层 `printerModel`、`content.printerModel`、本地文件的 `content.printer.driverName`。外层型号未提供时省略该键，传入时必须是字符串，不能传 null。空白字符串会继续查找下一项。去首尾空白后须为 1～200 字符的单行文字。不要把队列或原配置名称填作型号。
- 发送前移除顶层 `id`、`name`、整个 `printer` 及 `media.insertionNote`，保留型号。服务端按共享字段重建文件，不保存队列、端口、设备标记、原配置名或进纸备注。修正值按原单位和符号存取。v1 用 `translation`，v2 用 `translation-scale-y` 并提供正数 `scaleY`。必须具备实测范围和带时区的 `validatedAt`。支持原文件的初测 `measurements`、复测 `verification` 和驱动快照中的 `reportedOriginMm`、`effectivePaperSource`、`source`。
- 共享仅支持有真实 `calibration.measuredPaperRectMm` 的 v1、v2。微调或跨尺寸生成的 v3 派生标定只在本机使用。`estimatedPaperRectMm` 加快速复测时间不能替代实测范围，即使有 `validatedAt` 也不允许上传。需要共享时完整重标。
- `calibration.verification` 可省略。提供时 `toleranceMm` 在 0.1～3 mm 内，`sheets` 为 1～10 张有序复测页，每页恰好 3 个标记，每个标记包含二维数值数组 `targetMm`、`actualMm`、`residualMm`。对每一坐标轴复算实测值减目标值，核对残差和容差。同时按标记序号和坐标轴分别计算全部页面实测值的最大值减最小值，任何一项超过容差都拒绝。例如果某点三页读数为 25.0、25.3、24.7 mm，容差 0.5 mm，极差 0.6 mm，不能通过。复测页不裁剪。
- `driverSnapshot.effectivePaperSource` 仍允许已有驱动枚举名，另允许字符串 `"0"` 至 `"65535"`。仅 ASCII 数字，无前导零、空白、正负号或小数点，不能使用 JSON 数字。原样保留在快照中，不替代或扩充 `media.paperSource`。
- 每个实例按 **型号、物理宽、物理高、方向、纸源、进纸方式** 唯一。型号忽略大小写，宽高按数值精确比较，不交换长短边，不按纸型俗名或尺寸容差近似匹配。方向为 `portrait` 或 `landscape`。纸源支持 `driver-default`、`FormSource`、`Auto`、`Manual`、`Envelope`、`EnvelopeManual`、`Tractor`、`Cassette`、`Upper`、`Lower`、`Middle`、`LargeCapacity`。当前进纸方式支持 `manual-single`。
- 先在列表按上述条件匹配，已经存在时打开原记录并提示确认更新。对该 ID 发送 PUT，请求保留完整 `content`，把外层 `requestId` 换成原摘要中的 `version`。更新不允许改变匹配条件。换纸型须独立标定，不能沿用另一纸型的偏移量、比例或可打印范围。
- **套打程序需要实现共享标定导入。** 下载结果缺少旧本地加载器要求的本机身份字段。用户选定本机队列后，应在本机创建 ID 和显示名、绑定队列，读取实际驱动与纸张能力，核对型号、进纸条件、DPI 及可打印范围。现有程序提交时会比较整份打印机身份和驱动快照。用 `inspect_printer` 取得当前完整身份和快照，在核对共享参数、确认适用后仅在本机保存完整的 `printer` 和 `driverSnapshot`。只补队列名无法通过该检查。条件不符停止套用，提示重新选择或标定。即使同型号也建议先试打。本机绑定信息不上传。服务端不指定默认打印机，不远程驱动设备。

## 失败处理

应用层错误为 `{"status":409,"message":"…"}`，Halo 网关的拒绝响应可能格式不同。以 HTTP 状态为准。接口响应带 `Cache-Control: no-store`，配置详情须先记读取审计，写入审计记录动作和内容摘要，不复制文件正文。

| 状态 | 客户端动作 |
| --- | --- |
| 400、413、415 | 分别核对参数与文件、大小、JSON 请求类型。不要跳过校验重试 |
| 401、403 | 停止使用该选择，核对令牌、账号权限、实例共享与封锁状态 |
| 404 | 核对插件版本和当前实例，记录可能已删除或不属于当前集合 |
| 409 | 刷新列表，检查同条件标定、版本、请求编号或待补审计。不得自动改为覆盖 |
| 503 | 详情未交付时稍后重读。若写入已保存但审计未确认，先刷新列表，按最新版本补记，避免重复新增 |

`auditPending = true` 时不能下载、覆盖或删除。新增、更新的待补记录由有写入资格者补记。删除为逻辑删除，删除待补记录只向能删除的管理者展示，补记后从列表消失。已删除标定释放匹配条件，不会撤回已下载的本地副本。文件随插件业务备份保存，恢复时核对实例、文档和有效标定唯一性。无论成功失败都不改变制卡、库存或投递状态。
