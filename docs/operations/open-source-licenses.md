# 使用手册：开源项目与许可

更新日期：2026-11-26。

<!-- manual:start -->

## 开源项目与许可

本章集中展示本插件所用字体和第三方组件的项目清单、版权及使用声明。完整许可证在本章下方展开查看。

**本插件使用 HarmonyOS Sans SC（鸿蒙黑体）。Copyright 2021 Huawei Device Co., Ltd. All Rights Reserved. 字体按 HarmonyOS Sans Fonts License Agreement 随插件分发。**

### 电子卡内置字体

| 可选字体 | 实际字体与版本 | 许可 | 用途与来源 |
| --- | --- | --- | --- |
| Noto 中文黑体 | Noto Sans SC Regular 2.004 | SIL Open Font License 1.1 | [Noto CJK 官方项目](https://github.com/notofonts/noto-cjk)，常规中英混排。 |
| Noto 中文宋体 | Noto Serif SC Regular 2.003 | SIL Open Font License 1.1 | [Noto CJK 官方项目](https://github.com/notofonts/noto-cjk)，宋体中英混排。 |
| Noto 中文等宽黑体 | Noto Sans Mono CJK SC Regular 2.004 | SIL Open Font License 1.1 | [官方字体选择说明](https://github.com/notofonts/noto-cjk/blob/main/Sans/README.md)，英文与数字等宽，常用汉字宽度为英文的两倍。 |
| HarmonyOS Sans SC（鸿蒙黑体） | HarmonyOS Sans SC Regular 1.0 | HarmonyOS Sans Fonts License Agreement | [华为官方字体说明](https://developer.huawei.com/consumer/cn/doc/design-guides-V1/font-0000001157868583-V1)，使用默认字形，英文字母为比例宽度。 |

字体文件内的 Noto 版权声明：

- Noto Sans SC／Noto Sans Mono CJK SC：© 2014-2021 Adobe (http://www.adobe.com/).
- Noto Serif SC：© 2017-2024 Adobe (http://www.adobe.com/).

上述字体文件均保持原始字形文件，未裁剪或转换。粗体和斜体沿用卡图渲染器的样式处理；预览与实际卡图使用同一套内置字体。缺少字符时会提示原因，不以系统字体替换。

Noto 字体采用 OFL 开源许可。HarmonyOS Sans 采用其专用字体许可，允许按协议用于作品及软件，不属于 OFL 字体；复制分发字体时须保留版权与协议，不得修改字体文件或单独分发、销售字体。使用字体制作的作品按各自协议办理。完整条文以下方原文为准。

### 随插件分发的第三方组件

以下组件随插件的 Java 运行代码或浏览器代码分发。构建工具本身不列入运行组件；实际嵌入的辅助代码单独标明。

| 项目 | 版本 | 许可 | 使用范围 |
| --- | --- | --- | --- |
| [pinyin](https://github.com/houbb/pinyin) | 0.4.0 | Apache-2.0 | Java 运行组件 |
| [nlp-common](https://github.com/houbb/nlp-common) | 0.0.5 | Apache-2.0 | Java 运行组件 |
| [heaven](https://github.com/houbb/heaven) | 0.2.0 | Apache-2.0 | Java 运行组件 |
| [json-patch](https://github.com/java-json-tools/json-patch) | 1.13 | Apache-2.0 OR LGPL-3.0-or-later | Java 运行组件 |
| [jackson-coreutils](https://github.com/java-json-tools/jackson-coreutils) | 2.0 | Apache-2.0 OR LGPL-3.0-or-later | Java 运行组件 |
| [msg-simple](https://github.com/java-json-tools/msg-simple) | 1.2 | Apache-2.0 OR LGPL-3.0-or-later | Java 运行组件 |
| [btf](https://github.com/java-json-tools/btf) | 1.3 | Apache-2.0 OR LGPL-3.0-or-later | Java 运行组件 |
| [FindBugs JSR-305 annotations](https://code.google.com/archive/p/jsr-305/) | 3.0.2 | Apache-2.0 | Java 运行组件 |
| [API Guardian](https://github.com/apiguardian-team/apiguardian) | 1.0.0 | Apache-2.0 | Java 运行组件 |
| [markdown-it](https://github.com/markdown-it/markdown-it) | 15.0.3 | MIT | 手册 Markdown 浏览器渲染 |
| [entities](https://github.com/fb55/entities) | 8.1.0 | BSD-2-Clause | 手册 Markdown 浏览器渲染 |
| [linkify-it](https://github.com/markdown-it/linkify-it) | 6.1.0 | MIT | 手册 Markdown 浏览器渲染 |
| [mdurl](https://github.com/markdown-it/mdurl) | 2.1.0 | MIT | 手册 Markdown 浏览器渲染 |
| [punycode.js](https://github.com/mathiasbynens/punycode.js) | 2.3.1 | MIT | 手册 Markdown 浏览器渲染 |
| [uc.micro](https://github.com/markdown-it/uc.micro) | 3.0.0 | MIT | 手册 Markdown 浏览器渲染 |
| [rspack-vue-loader](https://github.com/rstackjs/rspack-vue-loader) | 17.7.1 | MIT | Vue 组件编译辅助代码 |
| [OXC runtime helpers](https://github.com/oxc-project/oxc.git) | 0.154.0 | MIT | Markdown 渲染内嵌辅助代码 |
| [Rolldown runtime helper](https://github.com/rolldown/rolldown) | 随 markdown-it 15.0.3 内联 | MIT | Markdown 渲染内嵌辅助代码 |

java-json-tools 系列保留上游的双许可声明及两套许可全文；表中的 OR 表示上游提供的许可选择。

### Halo 提供的宿主组件

Halo 以及控制台共享的 Vue、Vue Router、axios、Halo API 客户端、Halo 组件库和 UI Shared 由宿主提供，本插件引用它们，不另行打包一份。它们的具体版本随所安装的 Halo 版本而定；相关项目与许可见 [Halo 官方项目](https://github.com/halo-dev/halo)、[Vue](https://github.com/vuejs/core)、[Vue Router](https://github.com/vuejs/router)、[axios](https://github.com/axios/axios)。

### 许可全文

下方分别提供 Noto 字体的 OFL、HarmonyOS Sans 专用许可及随插件分发组件的版权和许可原文。字体文件和许可证也随插件安装包保留。

<!-- manual:end -->
