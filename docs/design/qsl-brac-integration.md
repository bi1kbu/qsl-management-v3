# 北京无线电协会插件接入

管理系统提供本人呼号认领查询、通联动态标签和共享档案主体呼号联想。`qsl-brac` 维护协会会员资料、会员时段和协会权限。

## 查询当前用户的有效认领

`GET /apis/uc.api.qsl.halo.run/v1alpha1/profile-claims?page=1&size=100` 返回当前登录账号的认领记录。`page` 从 1 开始，`size` 取 1–100，默认 20。用 `page × size < total` 判断是否还有下一页。`total` 包含本人所有状态的记录。逐页取 `items` 中 `canMaintain=true` 的 `subject`，该标记表示认领已批准、审计已完成，且关联档案可用。

`qsl-brac` 在 UC 请求中调用同一 Halo 实例的原接口，把当前请求使用的会话 Cookie 或用户 Bearer 凭据传给原接口。目标地址由服务端固定，禁止自动跟随重定向。会话 Cookie 名称沿用站点设置。Halo 从认证身份校验有效账号和认领归属，普通登录账号可查询本人记录，空结果使用空列表。账号无效、无权或请求失败时，由调用方按 HTTP 状态处理。用户参数、呼号实例归属和共享授权均不参与此查询。

后端分页示例采用 Halo 默认 `SESSION` 会话 Cookie。`halo` 为连接当前 Halo 固定地址的 `WebClient`，底层客户端禁用自动重定向。

```java
@JsonIgnoreProperties(ignoreUnknown = true)
record Claim(String subject, boolean canMaintain) {}
@JsonIgnoreProperties(ignoreUnknown = true)
record ClaimPage(int page, int size, long total, List<Claim> items) {}

Mono<ClaimPage> ownClaimsPage(WebClient halo, ServerRequest request, int page) {
    var session = request.cookies().getFirst("SESSION");
    if (session == null) {
        return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }
    return halo.get().uri(uri -> uri.path("/apis/uc.api.qsl.halo.run/v1alpha1/profile-claims")
            .queryParam("page", page).queryParam("size", 100).build())
        .cookie(session.getName(), session.getValue())
        .retrieve().bodyToMono(ClaimPage.class);
}

List<String> effectiveSubjects(ClaimPage page) {
    return page.items().stream().filter(Claim::canMaintain).map(Claim::subject).toList();
}
```

## 批量通联标签

从源码获取对接编译用的 API JAR 时，运行 `.\gradlew.bat qsoTagApiJar`，产物位于 `build/api`。

先安装管理系统 `3.0.0-rc.93`，再安装 `qsl-brac`。编译使用 `compileOnly(files("qsl-management-3.0.0-rc.93-qso-tags-api.jar"))`，由 Halo 在运行时从管理系统加载 API 类。Halo 的依赖约束解析器无法解析 `rc.93` 一类预发布后缀，联调期间使用下面的依赖声明，并在安装前核对管理系统版本。

```yaml
spec:
  pluginDependencies:
    qsl-management: "*"
```

提供方声明一个 Spring `@Component`，实现 `com.bi1kbu.qsl.spi.QsoTagProvider`。`source()` 返回稳定、唯一的来源标识 `qsl-brac`。在 `src/main/resources/extensions/` 声明实现，`className` 与实现一致。Halo 的扩展配置可启停该实现。[Halo 插件扩展点](https://docs.halo.run/developer-guide/plugin/interaction/making-plugin-extensible) · [插件依赖](https://docs.halo.run/developer-guide/plugin/interaction/dependency)

```yaml
apiVersion: plugin.halo.run/v1alpha1
kind: ExtensionDefinition
metadata:
  name: qsl-brac-qso-tags
spec:
  className: example.brac.BracQsoTags
  extensionPointName: qsl-management-qso-tags
  displayName: 北京无线电协会
  description: 为通联提供协会会员标签
```

`tagsFor(List<Contact>)` 接收当前账号有权查看的通联，每个列表页每个启用的提供方调用一次，详情传单条，空页无需调用。`Contact` 包含以下字段。

| 字段 | 含义 |
| --- | --- |
| `qsoId` | 通联 ID，返回结果以它为键 |
| `callSubject` | 已记录的对方呼号主体，未知为 `null` |
| `qsoDate` | UTC 日期 `YYYY-MM-DD`，未知为 `null` |
| `timeOn` | UTC 开始时间 `HH:mm` 或 `HH:mm:ss`，未知为 `null` |

示例中同一呼号关联两条通联。若会员期间仅为 2026 年 11 月，协会插件会让有开始时间的第一条按北京时间 11 月判断，第二条按 UTC 日期的 10 月判断。年月含起止月份。缺少主体或日期时，协会插件跳过该条。

```json
[
  {"qsoId":"qso-a","callSubject":"BA1AA","qsoDate":"2026-10-31","timeOn":"16:05"},
  {"qsoId":"qso-b","callSubject":"BA1AA","qsoDate":"2026-10-31","timeOn":null}
]
```

```json
{"qso-a":["会员"]}
```

实现返回一个非阻塞的 `Mono<Map<String, List<String>>>`。仅使用本批的通联 ID 作为键，标签为非空纯文本。未命中的条目可以省略，整批成功但没有标签时返回 `Mono.just(Map.of())`。读取失败时返回错误信号。管理系统等待每个提供方最多 1 秒，错误、超时或无效结果会标记该来源暂不可用，其他来源照常展示。

列表响应的 `activityTags` 继续按活动 ID 索引，新增 `dynamicTags` 按通联 ID 索引，每个标签含 `source` 与 `label`。详情是在原有通联字段中附加 `activityTags` 和 `dynamicTags` 数组。通联列表和详情中的标签只显示 `label` 文字。常规查询失败的来源出现在 `unavailableTagSources`，空的标签和错误字段省略。标签按最新资料逐次获取，停用提供方后刷新消失。显示的动态标签不写入通联、卡片、导出文件或备份。

通联日志的普通与删除列表接收可选 `tag`，精确匹配活动标签或动态标签。动态筛选会先按实例、权限及现有查询条件确定候选，再以每批最多 100 条调用现有提供方，过滤后计数和分页。启用来源读取失败时，标签筛选返回 HTTP 503，可重试。导出与建卡的当前全部筛选结果复用同一条件。

## 共享档案主体呼号联想

从管理系统 `3.0.0-rc.94.brac-subject` 开始，协会会员管理表单可联想未删除共享档案的主体呼号。接口按现有主体索引查询，响应只含主体字符串。协会会员主体联想和两边结果的合并去重由 `qsl-brac` 完成。

```http
GET /apis/console.api.qsl.halo.run/v1alpha1/shared-profile-subject-suggestions?query=bi1&limit=8
```

```json
{"items":["BI1ABC","BI1KBU"]}
```

`query` 去除首尾空白，按大写检索，最多 64 字符。空查询与无匹配均返回 `{"items":[]}`。结果按精确、前缀、包含匹配依次排列，同组按主体升序排列并去重。`limit` 默认为 8，取值为整数 1–20。无效参数返回 HTTP 400，账号或权限检查失败及查询故障按相应状态返回。

将以下规则加入 `qsl-brac` 的 `qsl-brac-membership-manager` 权限模板，由 Halo 超管分配。管理系统先通过 Halo API RBAC 限制访问，再校验当前账号有效。此授权仅允许读取联想结果，档案详情、资料维护和实例操作沿用各自权限。后端转发时沿用本人认领的同一 Halo 固定地址、当前用户凭据和禁用自动重定向的方式。

```yaml
- apiGroups: ["console.api.qsl.halo.run"]
  resources: ["shared-profile-subject-suggestions"]
  verbs: ["get", "list"]
```

候选版继续使用 `qsl-management: "*"` 的依赖声明。使用主体联想前，先确认管理系统已安装 `3.0.0-rc.94.brac-subject`。认领接口和动态标签 SPI 沿用前一候选版的契约。

## 管理系统侧验证（2026-11-30）

- `gradlew.bat build --console=plain --offline` 通过。Java 4,354 项通过、8 项跳过，前端 596 项通过。构建输出含普通插件包和供提供方编译的 API 包。
- Halo 2.27.2／H2（本机 8090）和 Halo 2.23.2／H2（本机 8091）均安装相同的普通包和独立编译的测试提供方，各通过 16 项 HTTP 和 Chrome 检查。两位普通账号的本人会话只返回各自的有效认领，分页有效，匿名和跨账号详情读取被拒绝。
- 同活动内两条通联可显示不同标签，列表和详情保留原有活动标签。更正通联后提供方收到最新值，未知开始时间保留为空。提供方报错可识别。停用提供方无需重启 Halo，标签在刷新后消失，通联列表、详情和编辑正常。

### 共享档案主体联想

- `3.0.0-rc.94.brac-subject` 基于 `rc.93` 提交和本次联想改动独立构建，使用单独的版本后缀区分同机其他候选包。Gradle 离线构建及文档基线检查通过，Java 4,359 项通过、8 项跳过，前端 596 项通过。动态标签 API 包中的两个类与 `rc.93` 完全一致。
- 同一安装包在 Halo 2.23.2／H2（本机 8091）通过 27 项 HTTP 检查，在 Halo 2.27.2／H2（本机 8093）通过 30 项。使用含新增只读规则的协会测试角色，验证主体匹配顺序、大小写、删除过滤、参数边界及空结果。匿名、无规则及停用账号均被拒绝，协会角色仍无法读取完整档案、修改档案或操作实例。
- 两个宿主均用当前用户会话 Cookie 验证。Halo 2.27.2 另验证了当前用户的最小权限个人令牌可以查询，无法读取完整档案，撤销后无法查询。定向测试覆盖索引读取错误向上返回。
