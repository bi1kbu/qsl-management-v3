# 网格插件兼容与呼号短路径

2026-12-05 当前呼号查询、匹配与眼球申请去重按[全项目呼号主体统一口径](callsign-subject-unification.md)。日志和卡面保留完整值；以下旧版完整呼号查询及去重要求已被该确认替代。

2026-11-17用户确认；候选包已构建，双版本联调进行中，实际结果见[专项核验](../delivery/grid-map-compatibility-verification.md)。

[文档导航](../README.md) · [业务约束](implementation-contracts.md)

## 已确认行为

| 入口 | 3.0行为 | 2.x行为 |
| --- | --- | --- |
| `/gridmap` | 使用现有站点默认呼号；不另存一份默认设置 | 保持原固定地图页跳转 |
| `/gridmap/bi1kbu` | 按忽略大小写的唯一主呼号定位实例，直接显示地图 | 404 |
| `/gridmap/all` | 全站聚合，独立于单实例地图开关 | 404 |

新建实例无需逐个登记路由。原地图页面API、文章嵌入继续支持；未确认的旧短码参数能力不扩展。部署有contextPath时保留前缀。更正主呼号后按当前名称解析，不自动建立旧名称别名。不存在或不适用的入口明确返回错误，不转到其他实例；存量重复主呼号不任选第一条。

新旧实例地图均默认公开，可由本实例P01管理资格用户关闭；当前所有者和超管沿用隐含管理资格。单实例已封锁、未完成创建或有待补审计时不公开。全站统计独立公开，包括关闭地图及封锁的已完成实例；未完成创建仍排除，QSL维护期间暂停全部查询。全站不显示单一本站标记。

地图只聚合未删除QSO的对方网格。2026-11-17实数复核补充：优先读取独立gridsquare；仅其为空时，兼容2.x将完整4／6／8位网格存入QTH的行为。QTH必须整值匹配合法网格，不从地点句子抽取、不做地理编码；显式非空网格即使只有两位或无效也不回退。仅公开投影使用此规则，不回写QSO、卡片或已完成迁移计划。有效四位网格正常展示；六／八位截取四位；仅两位或缺项不猜补。单实例展示四位网格、通联记录数和对方呼号列表；本站位置取实例基本资料网格，缺少可定位网格时不画本站标记并保留地图默认视图。QSO内部备注、地址、联系方式、逐条记录和对象编号不进入公开响应。

全站每条有效QSO直接累计，不跨实例推断或去除重复通联；展示呼号列表沿用旧地图同格呼号去重表现，不改变数量。全站“显示对方呼号”默认关闭，仅超管可修改；关闭时服务端返回空呼号数组，不能靠前端隐藏。2.x继续使用旧公开网格接口及网格插件配置的本站位置。

## 分工与API

QSL负责数据聚合、范围及公开设置，网格插件仅消费公开投影，不注册QSL旧／新模型、不直接查询业务Extension。通过已安装QSL版本元数据选择2.x／3.0适配器；3.0业务接口404、403、503或网络失败不能回退读取旧数据。保持网格0.0.24已有OpenFreeMap兜底、底图与缩放设置。

公开接口：`GET /apis/api.qsl.halo.run/v1alpha1/public-grid-map?callsign=bi1kbu`，callsign为空使用站点默认，all表示全站。响应为schemaVersion=1、scope（INSTANCE／ALL）、callsign、homeGrid、showCallsigns、totalGrids、totalRecords和items（grid、count、callSigns）。仅该公开GET获得匿名访问；原始Extension接口仍关闭。地图按来源地址独立限频30次／分钟，不占申请查询预算；沿用已定受控代理来源识别边界。

后台实例设置：`GET/PUT /apis/console.api.qsl.halo.run/v1alpha1/instances/{callsignId}/grid-map-settings`；PUT需version和enabled；`POST .../retry-audit`补记。实例可访问者读取，写入／补记需P01管理；返回version、enabled、canManage、auditPending。

后台全站设置：`GET/PUT /apis/console.api.qsl.halo.run/v1alpha1/grid-map-site-settings`，仅超管；PUT需version和showCallsigns；`POST .../retry-audit`补记。沿用Halo身份、版本控制、服务端授权及业务审计，GET不创建数据。

实例开关存CallsignInstance根字段gridMapEnabled，缺省视为true；全站开关存现有ApplicationSiteSettings根字段gridMapShowCallsigns，缺省false。复用现有默认呼号，设置和业务数据随现有Extension备份恢复，无需另建数据库或新的业务模型。

## 主呼号唯一与存量边界

创建、修改在现有实例写入队列中判重，覆盖所有所有者、已封锁和未完成实例；忽略大小写及首尾空格，不更改存储原文。自身修改与原请求幂等保持；all不能作为新主呼号。失败不向普通用户泄露其他实例归属。

QSL独立备份恢复在预检拒绝包内重复、无效或保留主呼号，超管可看到冲突对象。FUT-07仅向空库迁入一个实例，现有空库与维护约束保持。Halo原生整站恢复不经过插件预检：不加会阻断旧数据启动的唯一索引，不自动改名／合并历史重复；单实例公开解析遇到歧义明确拒绝。

## 验证边界

代码检查覆盖2.x原入口、3.0三种入口、大小写、contextPath、匿名方法范围、全站隐私开关、QSO计数与网格降精度、维护、封锁、查询失败、唯一性和备份预检。真实联调使用用户批准的8097迁移副本及网格既有2.x开发环境；原业务只读核对，状态测试使用临时实例；不清库、不发邮件、不发布正式版。版本依赖声明不等于兼容证据，支持范围以真实结果为准。

官方核对：2026-11-17查阅[插件依赖](https://docs.halo.run/developer-guide/plugin/interaction/dependency)与[API变更](https://docs.halo.run/developer-guide/plugin/api-changelog)；不跨插件共享业务实现Java类。
