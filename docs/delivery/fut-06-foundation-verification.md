# FUT-06基础能力验证

日期：2026-11-23。范围：[电子卡方案](../design/fut-06-eqsl.md)中的PNG生成、PNG邮件封装及QRZ响应纯解析。它们尚未接入完整业务流程，不代表eQSL功能已经可以在Halo页面使用。

## 实现与结果

| 能力 | 本轮实现 | 最终定向用例 |
| --- | --- | ---: |
| PNG生成 | 明确选择底图适配、传入字体，文字按框换行、粗斜体、字号、颜色及对齐；缺字或溢出报具体框 | 14通过 |
| MIME封装 | 单收件人、UTF-8正文及PNG附件；中文标题／显示名／文件名；附件原字节保持，头注入及非法输入拒绝 | 36通过 |
| QRZ XML | 校验返回呼号、会话及结构，提取邮箱；无邮箱与权限／会话／结构错误分别表达，禁DTD及外部实体 | 31通过 |
| 网页候选提取 | 从提供的HTML提取邮箱和上下文，不执行脚本、不查询网站、不自动选收件人；坏条目提示与有效候选并存 | 33通过 |

最终共114项不同定向用例通过，失败、错误、跳过均为0。两次命令的数量不累加。

首次执行：

```powershell
$env:GRADLE_USER_HOME='C:\Users\bi1kbu\.gradle'
.\gradlew.bat test --tests 'com.bi1kbu.qsl.eqsl.*' --console=plain --offline
```

结果：23秒成功，112项通过（PNG14、MIME36、HTML32、XML30）。记录于`build/eqsl-foundation-tests.log`。编译已执行；既有UI构建为UP-TO-DATE，本轮没有修改界面。

之后依据官方1.34示例补充无namespace响应，并修复空mailto及单个非法邮箱使整页失败的问题，执行：

```powershell
.\gradlew.bat test --tests 'com.bi1kbu.qsl.eqsl.qrz.*' --console=plain --offline
```

结果：6秒成功，最终HTML33、XML31通过。记录于`build/eqsl-qrz-final-tests.log`；PNG/MIME源码与测试在首次通过后未变。未执行本轮全量`build`，未新建交付候选包或部署。

11个新增Java文件均核对UTF-8无BOM及LF。文档基线检查按项目命令单独执行。

## 实际覆盖及限制

### 图像

核心为[EqslPngRenderer](../../src/main/java/com/bi1kbu/qsl/eqsl/render/EqslPngRenderer.java)，只消费已经解析好的文字和明确字体，不在内部决定QSO字段、字体目录或业务快照。

- 验证真实PNG尺寸、底图覆盖裁切／等比留边、明确换行与自动换行、空白行、文字颜色和三种对齐。
- 长文本、单字符过宽、高度不足、缺字及非法Unicode明确拒绝，不静默裁掉文字或用替换字符冒充成功。
- 初始内部资源限制：底图及画布每边4096、总像素16,777,216，最多100框，单框4,000／全部20,000个UTF-16字符，字号1–512像素。界面允许范围、解码前保护及字体提供方式尚未完成，不将这些内部限额当作部署性能承诺。
- 已生成并查看`build/eqsl-preview/eqsl-render-example.png`（1200×800，合成示例资料），文字无可见裁切或遮挡。这是渲染样例，不是已完成的模板设计页面。
- 额外JDK21 headless文字探针在当前Windows字体环境执行324组：227组完整渲染且像素在框内，97组明确溢出；这不替代Linux/Halo字体和界面一致性验收。对应临时工具位于`build/eqsl-preview`，不进入插件业务代码。

### 邮件

[EqslMimeComposer](../../src/main/java/com/bi1kbu/qsl/eqsl/mail/EqslMimeComposer.java)只合成邮件，不连接SMTP、不记录发卡成功。

- 测试先序列化邮件，再重新解析，核对正文、标题、收发人、附件处置类型、中文文件名及附件字节。
- PNG附件内部上限20MiB，邮件编码后还会增大；不代表实际邮件服务器支持该大小。组合器检查签名及IHDR边界，调用者须提供可信渲染输出；它不是任意上传图片的完整验证器。
- SMTP适配需区分连接／认证失败、明确拒绝、正文提交后未取得答复，以及明确接受后关闭连接失败。后者不得把已接受状态改成失败。
- 尚未接入Halo配置读取、发送状态持久化、重发、批量任务或收件客户端验证；没有实际发信。

### QRZ

[XML解析](../../src/main/java/com/bi1kbu/qsl/eqsl/qrz/QrzXmlEmailParser.java)接受有文档证据的www namespace响应，以及官方现行1.34无namespace示例；其他空namespace版本不猜测支持。[1.27说明](https://www.qrz.com/docs/xml/QRZXML_Spec_1.27.html)、[现行接口说明](https://www.qrz.com/docs/xml/current_spec.html)

[HTML提取](../../src/main/java/com/bi1kbu/qsl/eqsl/qrz/QrzHtmlEmailExtractor.java)只处理调用方已经取得的内容：

- 候选保留邮箱、栏目／相邻文字和来源，不选择第一个作为收件人。
- 排除脚本、样式、明确hidden／aria-hidden和内联隐藏元素；明显登录或验证页面有不同错误，不当作无邮箱。
- 合法但空收件人的mailto及个别非法邮箱，附提示并保留同页其他有效候选；坏百分号编码、坏UTF-8和头注入等仍拒绝。
- 未验证真实QRZ网页身份和DOM；不处理外部CSS、执行JS、混淆邮箱或跨节点拼接邮箱。因此“输入内容中未发现候选”不等于“QRZ完整资料不存在邮箱”。
- 没有真实网络查询、账号／Cookie保存、验证码处理或大模型调用。测试使用合成XML／HTML和示例邮箱。

## 后续验收

按已确认的电子卡生命周期继续接入模板页面、Halo Extension、统一卡片记录、QRZ设置和两种网络读取、快照文件及备份、SMTP结果和持久批量流程。尚待明确的字体、暂不发卡及批量续办边界以实施专题为准；最终须补真实Halo权限／并发／重启及界面验证。不得以本轮单元测试宣称真实QRZ读取、SMTP发送或整个FUT-06完成。
