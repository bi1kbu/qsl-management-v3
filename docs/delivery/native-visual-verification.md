# Halo 原生视觉统一记录

日期：2026-10-18。依据：[视觉规范](../design/ui-and-navigation.md#6-基础视觉与交互规范)及用户本次补充。范围仅为现有团队总览、通联总览、录入日志、通联记录和共用状态组件，不扩展 M0 业务能力。

## 实现

- 在 Halo 2.23.2、`@halo-dev/components` 2.23.0 上核对官方接口及 Console 实现。所有页面统一使用 `VPageHeader`；卡片、操作区和页脚使用 `VCard` 槽位，按钮、提示、空状态及加载复用原生组件。团队实例使用 `VEntityContainer / VEntity / VEntityField`，完整实例 ID 可换行查看。
- 普通输入直接使用宿主已注册的 FormKit，保留现有 HTML form、字段类型、长度限制、禁用条件和业务校验。时间和精确频率仍为文本，日期仍是原生 date；`delay=0` 保持输入立即同步。不重新注册 FormKit，不复制其主题。
- 保留两个局部结构：此 SDK 没有表格组件，QSO 继续使用语义表格及现有 details 展开；实例选择继续使用原生 select，以保留取消未保存导航后的选项回填。两者只用 Tailwind 默认尺度统一内容区样式，不引入另一套组件系统。
- 删除原先230行手写视觉 CSS，入口仅保留说明及 `@tailwind utilities`。新增固定的 Tailwind 3.4.19 / PostCSS 8.5.30 构建依赖；所有工具类带 `qsl-` 前缀，禁用 Preflight，不导入组件整包 CSS，也不输出全局重置。FormKit 双列布局通过 `outer-class` 局部取消纵向排列专用的上下内边距，使用网格间距，避免首项与其他项错位。
- 菜单注册、路由、API、业务校验函数、实例隔离、权限、数据模型及服务端代码保持不变。提示保持可见，不新增关闭操作。原生未保存确认继续沿用现有逻辑。

## 实际验证

最终内部验证包：`build/libs/qsl-management-3.0.0-m0.4.jar`，已安装至原有独立8091测试环境。递增版本用于避免 Halo 合并前端资源缓存复用旧 chunk。

SHA-256：`ce001e8beb91843e27f9c12e2fdac86a0a58ea181a34aae7aa7d772ac0cbc9f0`。

| 检查 | 结果 |
| --- | --- |
| `./gradlew.bat build --console=plain` | 通过：32项Java测试、13项前端测试、格式／类型检查与打包 |
| 文档基线与编码 | 基线、差异空白检查通过；UTF-8无BOM，新文件LF |
| 样式隔离 | 检查实际构建CSS，只有带qsl前缀的工具类；无html、body、通配符重置或官方组件类覆盖 |
| 交互回归 | 团队FormKit输入后回车创建TEST-VISUAL成功；QSO缺项仍显示原错误摘要并保留输入；取消实例切换后恢复原选项与表单；保存成功清空表单，列表显示真实记录 |
| 样本语义 | TEST-VISUAL-DX/P，2026-10-18 01:20 UTC，SSB、20m、未知频率、我方北京、对方仅邮寄地址；分钟精度和未知值保留 |
| 视觉检查 | 桌面1366×768、1920×1080及窄屏390×844；标题、工具栏、卡片与表单层次一致，窄屏单列，长实例ID可换行，表格只在自身容器横向滚动 |

截图：[团队总览](evidence/native-team-desktop.jpg)、[录入表单](evidence/native-form-desktop.jpg)、[通联记录](evidence/native-records-desktop.jpg)、[窄屏表单](evidence/native-form-narrow.jpg)、[窄屏列表](evidence/native-records-narrow.jpg)。

本轮修正了两处原生组件接入问题：VCard 自定义 header 会替代包含 actions 的默认标题区，记录页改用 title + actions；FormKit 默认纵向排列的首尾内边距会使网格首行错位，已通过输入组件布局属性处理。未改动业务流程来绕过问题。

本轮没有重跑整个首期权限／库存／恢复验收；原M0业务证据见[验证报告](verification-report.md)。本次只验证已有页面，尚未开发页面及公开页继续遵守同一规范，不能据此标为完成UI-08全范围验收。

## 官方依据

- [Console用户列表](https://github.com/halo-dev/halo/blob/v2.23.2/ui/console-src/modules/system/users/UserList.vue)：页面标题、卡片、工具栏、实体列表及页脚模式。
- [宿主组件注册](https://github.com/halo-dev/halo/blob/v2.23.2/ui/src/setup/setupComponents.ts)、[FormKit配置](https://github.com/halo-dev/halo/blob/v2.23.2/ui/src/formkit/formkit.config.ts)、[表单主题](https://github.com/halo-dev/halo/blob/v2.23.2/ui/src/formkit/theme.ts)：全局FormKit、日期与原生选择输入、默认表单样式。
- [Tailwind配置](https://github.com/halo-dev/halo/blob/v2.23.2/ui/tailwind.config.ts)、[插件Rsbuild预设](https://github.com/halo-dev/halo/blob/v2.23.2/ui/packages/ui-plugin-bundler-kit/src/rsbuild.ts)：固定版本下的样式与构建边界。
