# 打印工具取数接口 v1

2026-12-23 起原权限节点改名为「打印工具」，保留技术名称。已有账号和令牌也将获得[模板与标定共享接口](print-configuration-api.md)对应的写入能力，请在升级前复核授权。本文列出的业务取数接口继续只读。

2026-12-21 确认并实现，供独立打印程序 `qsl-print` 接入。2026-12-22 起采用 `3.0.61` 引入的独立邮寄字段。模板和标定从 `3.0.63` 起可共享。新版联调使用 `3.0.65` 及其[能力声明](print-configuration-api.md#能力协商)。开发版协议仍为 `apiVersion = 1`，客户端与服务端须同步更新。本篇覆盖 3.x 服务端取数，验证范围和升级注意事项见[实测记录](../delivery/print-tool-verification.md)。

## 权限和数据范围

| 用户选择 | 服务端约定 |
| --- | --- |
| 1A · 复用 Halo 身份 | 当前账号须具备操作员及以上身份和 `qsl-management-print-read` 权限。呼号管理员默认继承，普通操作员须另授。超级管理员具备该能力。沿用实例授权，后台入口在实体卡片 → 打印工具。 |
| 2C · 卡片与信封 | 卡片、卡款、包裹、双语寄件资料按实例读取。站点共享通讯录、卡片局可独立查找，不要求先取得某一实例授权。 |
| 3B · 制卡与补打 | 默认待制卡，切换到已制卡可补打。普通 QSL、线上和线下眼球卡均支持。排除已删除、已释放和已作废卡。 |
| 4B · 预发卡 | 未填写对方的预发空白卡不进入列表，已知编号也不能读取。补录交付后在已制卡（MADE）中按线下眼球卡补打。 |
| 5A · 邮寄字段 | 姓名、地址、邮编、国家或地区、电话。寄件资料分中文和英文两组。无邮箱、内部备注、确认链接或令牌。 |

**授权前请注意全站通讯录范围。** 即使实例列表为空，具备上述打印资格的账号也能查阅可用的站点共享通信地址和卡片局。撤销某个实例的共享只影响该实例。若要停用某台设备，请在 Halo 撤销该设备的个人令牌。

**从旧版升级。** 旧算法生成的共享授权保留配置，继续使用前须按[升级说明](../operations/installation-and-maintenance.md#版本与安装)逐实例重授。呼号管理员和普通操作员接收的旧共享都受影响，所有者自己的实例无需重授。按新规则授权后，只增删打印节点且 QSL 业务身份不变，共享仍有效。撤掉打印节点会阻止打印接口访问，不会撤销普通实例读取权限。

## 接入流程

1. 在 Halo 个人中心新建个人令牌（PAT），在权限中展开「QSL 管理」，只勾选「打印工具」。无需勾选操作员或呼号管理员。令牌若另外勾选更宽的权限，仍可按那些权限访问其他接口。
2. 客户端使用站点地址和 PAT 请求 `/print-info`。核对用户名及打印协议版本 `apiVersion`。插件版本 `pluginVersion` 单独返回。无需再提交密码或交换插件令牌。
3. 选择 `/print-instances` 返回的实例，以返回的 `callsignId` 组装路径。每次读取都校验当前访问权限。按列表筛选和勾选编号，再按需取详情。仅打印独立信封时可直接查共享目录。
4. 打印前核对详情的 `version`、阶段和内容。如与列表不一致，重新展示给用户。打印和补打均不确认制卡、不投递、不改库存、不写回打印结果。

本文的业务取数接口使用 GET。下表省略站点后的统一前缀 `/apis/console.api.qsl.halo.run/v1alpha1`。生产环境使用 HTTPS，令牌只放在请求头，不放入地址、日志或模板。示例中的令牌和编号是占位值。

```http
GET /apis/console.api.qsl.halo.run/v1alpha1/print-info HTTP/1.1
Authorization: Bearer <Halo个人令牌>
Accept: application/json
```

```json
{
  "username": "print-settings-member-62",
  "pluginVersion": "3.0.65",
  "apiVersion": 1,
  "printConfigCapabilities": {
    "systemFields": true,
    "maxImagePixels": 25000000,
    "maxVerificationSheets": 10,
    "numericPaperSource": true,
    "cardTemplateBindings": true
  }
}
```

上例为 3.0.65 普通操作员在测试站点的响应。3.0.64 及以前未声明 `cardTemplateBindings`，按 false 处理。3.0.63 缺少 `printConfigCapabilities` 时原四项依次采用 `false`、`16777216`、`2`、`false`。连接或刷新文件列表时重新获取。插件版本、取数协议号、模板或标定的文件版本和并发版本均相互独立。下列业务接口和原权限不变。

### 共同约定

- 分页列表接受 `page`（从 1 开始，默认 1）和 `size`（1～100，默认 20），返回 `items, page, size, total`。实例列表和批量详情仅包装为 `{"items":[...]}`，单条详情直接返回对象。
- 批量详情只传一次 `ids`，以英文逗号连接 1～30 个不同的编号，例如 `?ids=card-b,card-a`。响应按传入顺序排列。一次只查一个实例，任一项失败时整批不返回内容，已发生的读取审计保留。
- 编号作为不透明字符串原样传回。查询呼号按主体匹配，卡面保留快照中的 `/P`、`/MM` 等后缀。邮编、电话、报告、功率等按字符串处理，保留前导零与原有精度。未知值可能为空或缺项，不拼接其他联系组、不从现有日志推算。
- `version` 为对象版本。`auditPending` 表示原业务记录有待补审计。读取本身另记重要读取审计，不代表打印完成。

## 实例和寄件人

以下各表用 `{I}` 表示 `/print-instances/{callsignId}`。

| 相对路径 | 返回内容 |
| --- | --- |
| `/print-info` | `username, pluginVersion, apiVersion` |
| `/print-instances` | 可读取已有卡片的实例，每项为 `callsignId, callsign, blocked` |
| `{I}/sender` | 实例当前资料，含 `callsignId, callsign, version` 和中英文邮寄字段 |
| `{I}/designs` | 当前未删除卡款，分页。返回 `cardDesignId, name, designVersion, qsoCapacity, enabled, image, auditPending, usages, designLayoutKey` 及[双面图片](#卡片版式与套打底图)，不含库存 |

寄件人中文字段为 `recipient, country, addressLine1, addressLine2, postalCode, phone`，英文为 `recipientEn, countryEn, addressLine1En, addressLine2En, postalCodeEn, phoneEn`。其中 `recipient` 表示我方在本实例资料中填写的姓名。寄件人由客户端选择实例和语言，包裹收件资料另取快照。

实例封锁后，普通账号仍可按有效授权续办已有卡片和包裹。寄件资料和当前卡款遵循普通实例访问规则，可能返回 403。对封锁实例不要依赖这两项加载成功才展示已有卡片。

## 两行邮寄地址

国家或地区在信封上单列，下面两个地址框各绑定一个字符串。详情中的字段始终存在，缺值为 JSON `null`。独立通讯录地址与卡片局、单个包裹、批量信封的每个 `items[]` 都按同一规则返回。列表保持原有摘要范围。

| 模板位置 | 中文寄件资料或收件资料 | 英文寄件资料 | 示例 |
| --- | --- | --- | --- |
| 国家或地区 | `country` | `countryEn` | 中国 |
| 地址第一行，行政区 | `addressLine1` | `addressLine1En` | 北京市海淀区 |
| 地址第二行，街道、门牌号或邮政信箱 | `addressLine2` | `addressLine2En` | 虚构示例路60号  合成楼601室 |

- 国家或地区可按中英文名称或两位、三位代码检索。选定后，行政区联想限该国或地区的省、州和城市。区县在第一行手工补写。两栏均允许自由录入，客户端只需读取最终保存的文字，无需加载地名库。
- 行政区选填。实例两行均可空。新建或修改通讯录地址、卡片局、直邮申请、提报新局和包裹时，必须填写第二行。卡片局及提报新局仍要求国家或地区，其他入口沿用各自的必填规则。
- 国家或地区最多 200 字符，两行地址去除各自首尾空白后合计最多 2,000 字符，保留行内空格。三项均为单行，含内部换行的输入须人工整理。保存的是用户最终确认的文字。邮编、收件人、电话、QTH 和网格各自独立。
- 开发阶段取消旧邮寄字段 `address`、`addressEn`，不提供地址数组，也不批量重写旧开发数据。套打工具直接读取同一组的固定字段，缺值清空相应文本框，第二行不会上移。字段缺失或类型不符时提示核对协议和插件版本，不从其他语言、目录或卡面补值。
- 提交打印前逐框检查字形宽度、换行和模板容量。溢出时指出包裹、收寄方及具体行，暂停提交，交由用户调整排版或换模板。不得静默截断、缩字、覆盖或挤入其他行。预览中的排版调整只在本次套打生效。

以下是 `{I}/sender` 的字段节选。包裹及独立信封样例见[联调记录](../delivery/print-tool-verification.md)。

```json
{
  "country": "中国",
  "addressLine1": "北京市海淀区",
  "addressLine2": "虚构示例路60号  合成楼601室",
  "countryEn": "China",
  "addressLine1En": "Haidian, Beijing",
  "addressLine2En": "Room 601, 60 Synthetic Example Road"
}
```

## 卡片

| 相对路径 | 用途 |
| --- | --- |
| `{I}/cards` | 分页候选。可按下表组合筛选 |
| `{I}/cards/{cardId}` | 读取一张卡的保存内容 |
| `{I}/card-contents?ids=card-b,card-a` | 按选中顺序批量取卡面，可同时包含待制卡和已制卡 |

| 参数 | 含义 |
| --- | --- |
| `stage` | 默认 `CREATION`，补打传 `MADE`。只影响候选列表 |
| `type` | `QSL`、`EYEBALL_ONLINE`、`EYEBALL_OFFLINE`，省略包含全部三类 |
| `cardDesignId` | 卡款编号 |
| `keyword` | 卡片编号或对方呼号主体，支持部分匹配 |
| `from`、`to` | 卡片创建日期，UTC 的 `YYYY-MM-DD`，含首尾，可仅给一端。指定日期范围时不含创建日期未知的卡 |
| `idOrder` | `ASC` 或 `DESC` 按编号排序。省略时按创建时间倒序 |

列表和详情均有 `cardId, version, callsignId, cardDesignId, designName, type, stage, createdAt, auditPending, designLayoutKey`。列表另有 `calls`（对方呼号主体）和 `qsoCount`。详情另有 `image, printImage, printSide, qsos, eyeball`。图片对象包含 `attachmentName, path, url, unavailableReason`，可为空。卡面使用保存的图片引用，不能用当前卡款图片覆盖。

### 卡片版式与套打底图

`cardTemplateBindings=true` 时按[同实例卡款关联](print-configuration-api.md#卡款与模板关联)工作，未声明则沿用手选。卡款 `usages` 包含 `qsl, eyeballOnline, eyeballOffline`。卡款管理沿用 `/instances/{callsignId}/carddesigns` 的新增和更新入口，维护卡款需要原业务权限，打印令牌不能上传卡款图片。网页从本人 Halo 附件选择或上传，保存时同时提交 `frontImageAttachmentName, backImageAttachmentName, displaySide, printSide`，清空某面传 null。两面均可选填，选择值为 `FRONT` 或 `BACK`，可选同一面。单图旧卡款保留为正面，默认显示正面、打印反面。公开申请选卡只投影所选显示图。Halo 公开附件的链接本身不受插件鉴权保护。

| 场景 | 图片来源 |
| --- | --- |
| 打印卡款列表 | `frontImage, backImage` 为当前两面，`displaySide, printSide` 指定角色，`image, printImage` 分别是所选显示图和打印图 |
| 单条和批量卡片详情 | `image` 保留建卡时的显示图，`printSide, printImage` 为建卡时的打印面和底图。卡片列表不带图片 |
| 历史卡片及 2.x 迁入 | 未记录的 `designLayoutKey, printSide, printImage` 为 null，保留原图引用，由操作者手动核对。不能用当前卡款补填 |

1. 站点、账号、实例分别隔离。每实例取一次关联表，用 `cardDesignId + type` 匹配。仅在状态为 `READY` 且卡片与关联的非空 `designLayoutKey` 相等时自动选择。否则只提示或手选，历史核对仅本次生效。版式由卡款 ID、设计版本文字、有效容量、打印面及其附件编号与路径决定，不含库存、卡款名、展示选择、临时 URL。换版沿用同一路径时请主动修改设计版本文字。
2. 按共享模板 ID 和当前版本去重下载，检查详情的实例、ID、版本和修订标识。**自动关联预览用卡片的 `printImage` 覆盖模板 `background`**，按实体纸面与模板旋转对应显示，背景不送印。无图时留白，引用不可用时提示并要求核对，不借用显示图、当前卡款或模板旧背景。模板中的独立图片元素仍按各自打印开关处理。新建共享卡片版式建议 `background: null`，不必内嵌卡款照片。原始模板文件、信封及手动打印仍保留独立背景。不能向附件的外部域名转发 PAT。
3. 核对 `qsoCount` 与 `qsos.length`，逐张检查容量、必填值、文字宽度和可打印范围。禁止截断或自动拆卡。按模板、标定、队列和进纸条件分组，保留组内勾选顺序，每张独立使用自己的打印图。首次选本机队列，核对型号、物理宽高、方向、纸源、进纸方式、DPI 和驱动范围。
4. 操作者确认后、实际提交前复查卡片、关联、模板版本和设备，变化则停止未提交部分并重新预览，已提交组不得自动重打。以上是桌面端接入约定。本次服务端和网页只维护配置与提供数据。

一张卡始终对应一份内容。多条 QSO 共用一张卡，按保存顺序排版。以下为批量响应的**字段节选**。

```json
{
  "items": [
    {
      "cardId": "card-b",
      "type": "QSL",
      "stage": "CREATION",
      "qsos": [
        {"call":"ZZ9DST/P","qsoDate":"2026-12-07","timeOn":"10:00","mode":"SSB","freq":"14.25","rstSent":"59"},
        {"call":"ZZ9DST/P","qsoDate":"2026-12-07","timeOn":"10:01","mode":"SSB","freq":"14.25","rstSent":"59"}
      ],
      "eyeball": null
    }
  ]
}
```

`qsos[]` 直接取卡内快照，每项为扁平字符串字段，允许的字段如下。

| 类别 | 字段 |
| --- | --- |
| 身份与时间 | `activityName, stationCallsign, call, operator, ownerCallsign, qsoDate, timeOn, qsoDateOff, timeOff` |
| 通联 | `mode, submode, band, freq, bandRx, freqRx, rstSent, rstRcvd, propMode, satMode, satName` |
| 对方与留言 | `name, nameIntl, qslmsg, qslmsgIntl, qslVia` |
| 地点 | `myCity, myCityIntl, myGridsquare, qth, qthIntl, gridsquare, arrlSect, cnty, cont, cqz, dxcc, iota, ituz, pfx, state` |
| 设备 | `myRig, myRigIntl, myAntenna, myAntennaIntl, myFeedline, myAntennaLength, myFeedlineLength, txPwr, rig, rigIntl, antenna, feedline, antennaLength, feedlineLength, rxPwr`。功率可为 H/M/L |
| 竞赛与编号 | `contestId, srx, stx, tenTen` |

眼球卡读 `eyeball` 中的 `stationCallsign, call, exchangeDate, exchangeTime, location, message, myCity, myCityIntl, activityName, occasion`。不为眼球卡虚构通联记录。

## 包裹与独立信封

| 相对路径 | 用途 |
| --- | --- |
| `{I}/parcels` | 分页查待投递包裹。可选 `route=DIRECT` 或 `BUREAU`，`keyword` 查包裹编号或本实例的收件呼号主体 |
| `{I}/parcels/{parcelId}` | 读取单个包裹的信封 |
| `{I}/envelopes?ids=parcel-a,parcel-b` | 批量取信封 |
| `/print-addresses` | 按地址组分页。可用 `keyword` 搜呼号主体。返回 `profileId, addressId, version, subject, recipient, country, defaultAddress` |
| `/print-addresses/{addressId}?profileId={profileId}` | 须同时传入同一行的档案编号和地址编号。返回 `profileId, addressId, version, subject` 和邮寄字段 |
| `/print-bureaus` | 分页列可用卡片局。可用 `keyword` 搜名称、国家或地区、收件人、地址或服务范围。返回 `bureauId, version, name, country` |
| `/print-bureaus/{bureauId}` | 返回 `bureauId, version, name` 和邮寄字段 |

- 包裹只返回本实例仍有卡片的未投递实物包裹。列表含 `parcelId, version, callsignId, route, bureauName, recipientCallsigns, createdAt, auditPending`。合包仅展示当前实例的收件呼号，不给出其他实例、确认组或确认链接。
- 信封详情在上述字段同层增加 `recipient, country, addressLine1, addressLine2, postalCode, phone`。直寄和经局都用包裹保存的收件快照。共享目录用于独立信封，不能用今天的目录覆盖历史包裹快照。
- 共享通讯录仅列有通信地址、未删除的地址组，排除已删除或待补审计的档案。缺姓名时保留未知。卡片局仅返回已启用、未删除且无待补审计的记录。

## 失败与审计

插件处理的响应使用 JSON 和 `Cache-Control: no-store`，业务错误形如 `{"status":400,"message":"创建日期无效"}`。Halo 在进入插件前拒绝请求时，错误格式可能不同。先判断 HTTP 状态，不能把失败显示为空列表。

| HTTP | 客户端处理 |
| --- | --- |
| 400 | 检查参数、日期、分页、编号或所选地址组 |
| 401、403 | 检查令牌有效性和勾选范围、账号当前角色、实例授权与封锁状态。不能假定一定是令牌过期 |
| 404 | 记录不存在、已不可打印或不属于当前范围。刷新列表并重新选择 |
| 5xx | 查询或审计未能完成，停止本次输出并显示错误 |

读取卡面记录 `Card / READ_CONTENT`。读取寄件人、包裹、通讯录地址或卡片局详情分别记录 `CallsignInstance`、`Parcel`、`SharedProfile`、`Bureau` 的 `READ_CONTACT`。审计失败时不交付相应内容。
