# FUT-06 新增字体与集中许可验证

日期：2026-11-26。范围：电子卡新增字体及现有使用手册中的集中许可。未安装到运行中的 Halo，未发送邮件或执行实物印刷。

[已确认范围](../design/fut-06-eqsl.md#内置字体与集中许可2026-11-26确认) · [手册许可页](../operations/open-source-licenses.md)

## 行为和资源

- 可选字体增加 `noto-sans-mono-cjk-sc`（Noto Sans Mono CJK SC Regular 2.004）及 `harmonyos-sans-sc`（HarmonyOS Sans SC Regular 1.0）。原两个字体、原默认选择与既有模板保持不变。
- Noto Mono 可打印 ASCII 等宽，常用汉字为两倍宽；HarmonyOS 沿用默认比例英文字形。粗斜体使用既有渲染器样式，不新增 OpenType 特性开关。
- 预览与制卡继续共用服务端 PNG；布局校验及备份校验仍查询同一字体注册表。未新增存储字段或字体上传入口。
- 两份新增字体共 24,654,912 字节。Noto 从官方 `Sans2.004` 对应固定提交下载，校验 Git blob 与 SHA-256；HarmonyOS 从用户提供的目录逐字节复制。历史来源、版本、覆盖数及许可摘要记录在 `56776b3` 的 `src/main/resources/eqsl/fonts/SOURCES.json`。
- HarmonyOS 协议的正文保持原文，仅从随包文本中去除源文件末尾 NUL 填充、规范换行；源许可证摘要也已记录，源目录文件未修改。

## 许可集中展示

- 现有控制台／用户中心“使用手册”追加“开源项目与许可”章节，模板编辑器不另放许可提示，不新增菜单。
- 集中显示四款字体、Noto 与 HarmonyOS 版权声明和许可，以及 18 项实际分发组件／辅助代码（9 项 Java、7 项浏览器包或辅助代码、2 项 markdown-it 内联辅助代码）。Vue、Vue Router、axios 及三个 Halo 前端共享包列为宿主提供。
- 字体协议与第三方通知直接从随包原文导入，使用文本插值显示；未将其作为 HTML 执行。UI 构建输入显式追踪正文和许可证。
- java-json-tools 系列保留上游双许可声明及两套全文。Rolldown 内联辅助代码的上游构建版本未注明，未将本机工具版本充作其版本。清单及来源说明见[组件来源](../../src/main/resources/licenses/SOURCES.json)、[完整通知](../../src/main/resources/licenses/THIRD-PARTY-NOTICES.txt)。
- 本次未替项目本身指定新许可证。

## 验证结果

- 字体、PNG 与布局定向 JUnit：60 项通过，0 失败／错误／跳过；验证真实字宽、中英覆盖、粗斜体、缺字错误、布局 JSON 回读及 PNG 一致性。
- 前端字体选择／预览／保存／回读 10 项通过；手册章节、原有导航与许可全文转义 6 项通过。
- `./gradlew.bat build --console=plain` 完整构建通过：Java 4,208 项通过／8 项跳过，前端 514 项通过；包含类型、格式及 UI 约定检查。
- 审查补齐手册 Noto 版权文字后，重新执行 `assemble` 通过并更新 UI 与安装包；不改变已通过的字体实现。首次沙箱包装命令因无法使用 Gradle 缓存、网络受限而失败，获准使用宿主缓存后完成。
- 安装包内四款字体及其许可证 SHA-256 与来源清单一致；集中通知、来源清单和最终手册版权文字均与源码一致。18 项组件均可在手册清单中找到，临时探针未入包。
- `python docs/tools/structure_baseline.py --check` 与 `git diff --check` 通过。构建沿用当前工程版本属性，未升级运行中的 Halo。

## Linux 渲染证据

使用本机已缓存的 Halo 镜像运行独立 Java 探针，无网络、不启动 Halo、不挂载业务卷；源码与字体只读，内存 384 MiB、JVM 堆 128 MiB。四款字体各生成常规及粗斜体中英文样本，共 8 组。

| 镜像 | Java | 输出 |
| --- | --- | --- |
| `halohub/halo:2.23.2` | 21.0.10 | 1400×1700 PNG，219,096 字节 |
| `halohub/halo:2.27.2` | 21.0.13 | 1400×1700 PNG，219,096 字节 |

两份 PNG 字节一致，SHA-256 为 `b58f11626071e846fda1974c3a371ce8bf1fd6fd6e66794ac2c092e32c5aced2`。已查看图片，中文、英文和数字正常，无缺字或裁切。临时探针及图片在 `build/font-review/`。

尚未在运行中的 Halo 后台进行浏览器选择与显示检查，也未进行实物打印；以上不是部署或印刷验收。
