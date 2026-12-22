# 使用手册：开源项目与许可

更新日期：2026-12-22。

<!-- manual:start -->

## 开源项目与许可

### 电子卡字体

插件内置 Noto Sans Mono CJK SC Regular 2.004，作为电子卡默认字体。英文字母和数字各占 1 格，常用汉字各占 2 格。字体版权为 © 2014–2021 Adobe，按 SIL Open Font License 1.1 分发。

超管可在「系统设置 → 电子卡字体」上传有权使用的其他字体。卡图预览与制卡使用同一份字体。

### 离线邮寄地址联想

插件随包提供国家或地区代码、省州和城市候选。输入地址时在本地检索，不会向数据源发送地址。名录无法覆盖所有地名，区县和街道门牌由用户填写。

- [GeoNames](https://www.geonames.org/export/) 提供全球地名数据，按 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 使用。取自 2026-12-22 下载的 [GeoNames Gazetteer](https://download.geonames.org/export/dump/readme.txt) 中的 `countryInfo.txt`、`admin1CodesASCII.txt` 和 `cities5000.zip`。整理时剔除停用的国家代码，选取一级行政区和主要居民点，按归属组合名称、排序并去重。保留部分转写名称用于检索。数据按原样提供，准确性、时效性及完整性不作保证。
- 中国大陆中文名称取自 [yescallop/areacodes 的 2025 年末区划表](https://github.com/yescallop/areacodes/blob/325ae56384fd00cb7debd1889e6118449d11e66b/data/2025.txt)，按 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 提供。选取 31 个省级、333 个地级单位，直辖市仅列一次。关联 GeoNames 并补充部分英文名称与拼音检索词。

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

下方提供 Noto 默认字体和随插件分发组件的版权与许可原文。

<!-- manual:end -->
