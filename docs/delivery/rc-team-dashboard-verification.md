# 团队总览：Halo 仪表盘样式

日期：2026-11-06。普通预览：`3.0.0-rc.24`。当前为视觉调整，不发布正式版。

## 范围与依据

用户指定 `http://localhost:8095/console/dashboard` 作为总览视觉参考。本轮调整团队总览，沿用 rc.23 的只读职责、现有指标、权限和子菜单，不增加业务动作或统计接口。

实际查看运行中的 Halo 2.23.2 仪表盘，并核对同版本官方 [WidgetCard](https://github.com/halo-dev/halo/blob/v2.23.2/ui/console-src/modules/dashboard/components/WidgetCard.vue)、[统计卡片](https://github.com/halo-dev/halo/blob/v2.23.2/ui/console-src/modules/dashboard/widgets/presets/posts/PostStatsWidget.vue)和[快捷入口](https://github.com/halo-dev/halo/blob/v2.23.2/ui/console-src/modules/dashboard/widgets/presets/core/quick-action/QuickActionItem.vue)源码。本地 `@halo-dev/components` 为 2.23.0；库内没有导出的仪表盘统计组件，采用已有 `VCard` 和官方图标，局部样式对齐宿主，不依赖 Console 内部组件路径。

## 呈现

- 上方为独立统计卡片，超管保留五项，普通用户保留三项；以 40 px 浅灰圆形图标、14 px 标签、24 px 数值区分信息层级。
- 卡片采用原生白底、细边与轻阴影，局部圆角为 8 px，高 110 px；桌面按现有指标数排列，窄屏两列。
- 下方为“快捷访问”，用浅灰网格入口、青绿色图标和方向箭头进入实例管理、授权管理、备份与恢复；入口依旧按服务端能力显示。链接可键盘聚焦并激活。
- 保留只读“刷新概况”。读取失败显示错误，不将缺失结果当作零；失权清除旧数据及入口。
- 样式集中在 `ui/src/style.css` 的 `qsl-overview-*` 中，仅显式使用这些类的插件元素生效。

## 验证

完整构建通过：前端38个文件、215项测试通过；Java 1,334项通过、2项跳过，无失败或错误；格式、类型、公共表格检查及文档结构基线通过。

普通候选包 SHA-256 为 `bc7bd04162df5283252f5f2856b4209e6fbb84e022c972f5435ce6a7f6f12b34`。8095已升级至rc.24并正常重启，插件和实例接口就绪。定向浏览器核验已完成：

- 真实超管指标为7／0／0／0／0，呼号管理员为5／0／0，操作员为0／0／0，均与各自读取范围一致；普通账号全程没有治理请求。每次刷新发起一次实例查询，超管另一次治理查询。
- 按权限显示的快捷入口均验证鼠标点击、Tab顺序、可见焦点、Enter跳转与返回；没有提交创建、封锁、分配或备份操作。
- 用隔离浏览器响应验证治理503、治理403、实例403；失败不伪造零计数，失权后清除指标与入口。
- 1440／768／390px下统计卡、快捷入口及页面宽度通过检查并目检：数字24px、标签14px、圆形图标40px、圆角8px、刷新按钮36px，无整页横向溢出。桌面五列统计，768与390px两列；窄屏快捷入口顺序堆叠。

[桌面效果](evidence/rc24-team-overview-1440.png) · [窄屏效果](evidence/rc24-team-overview-390.png)

本轮仅验证团队总览的视觉及只读交互，其他模块总览和全业务窄屏验收不因此标记完成。
