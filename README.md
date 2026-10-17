# QSL Management 3.0.0

Halo 插件的首期开发工程。目前实现 M0-01／02 的实例、默认活动和最小通联录入查询；卡片流程及首期其他能力仍按计划推进。

- [需求与设计导航](docs/README.md)
- [开发计划](docs/delivery/phase-1-plan.md)
- [M0 工程与接口约定](docs/design/m0-implementation.md)
- [实际验证与限制](docs/delivery/verification-report.md)

## 构建

本次环境：JDK 21、Node.js 22.13.1、pnpm 10.13.1、Docker Desktop。Gradle wrapper 固定 9.4.0，Halo 目标版本 2.23.2。Windows PowerShell 中执行：

```powershell
.\gradlew.bat build --console=plain
python docs/tools/structure_baseline.py --check
```

完整构建执行 Java 测试、UI 格式检查、TypeScript 检查、UI 测试和打包。产物为 `build/libs/qsl-management-3.0.0-m0.2.jar`。UI 单独开发：

```powershell
cd ui
pnpm install --frozen-lockfile
pnpm check
pnpm build
```

更新依赖时才重新生成 Gradle／pnpm 锁文件，常规构建不使用 `--write-locks`。

## 独立本地验证

下列命令只面向 `compose.dev.yaml` 的本机 8091 实例，使用独立数据卷；不要改为现有站点地址运行测试。Python 脚本使用标准库及 Node.js 内置 RSA 实现进行 Halo 原生登录，不需要额外 Python 依赖。

```powershell
docker compose -f compose.dev.yaml up -d
# 等 Halo 启动完成后执行：
python tools/m0_smoke.py init
python tools/m0_smoke.py install
python tools/m0_smoke.py test
docker compose -f compose.dev.yaml restart halo
# 等 Halo 启动完成后执行：
python tools/m0_smoke.py verify-restart
```

`init` 生成本地测试管理员；`test` 创建两个呼号管理员、一个无授权用户及测试记录。运行结果和随机凭据保存在被 Git 忽略的 `.dev/` 中。已有初始化数据会保留，每次完整测试新增独立样本；不自动清空数据卷。脚本通过127.0.0.1连接，避免本机localhost的IPv6连接回退延迟。

修改UI后更新验证包时，递增 `gradle.properties` 和 `plugin.yaml` 中的版本，重新构建，再用 `install --jar <新JAR路径>` 安装并刷新页面。Halo按插件ID和版本缓存合并脚本，本次观察到同版本替换甚至重启后仍可能引用旧chunk；不能把旧chunk留在产物中作为兼容方案。

浏览器打开 `http://localhost:8091/console`，使用 `.dev/m0-state.json` 中对应账号登录。团队总览创建／选择实例，QSL管理中录入和查询通联。普通使用时通过 Halo 原生角色管理添加“QSL 管理 → 呼号管理员”权限模板；不需要授予通用 Extension 权限。

停止测试环境并保留数据：

```powershell
docker compose -f compose.dev.yaml stop
```
