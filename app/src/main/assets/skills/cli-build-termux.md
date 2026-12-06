# cli-build-termux.md · 在 Termux 里构建

> 手机端工具链有限：Termux 适合跑脚本、增量编译、轻量工程；首次完整出包建议放 PC / CI。
> 前置连接与红线见 `termux.md`；克隆外部仓库见 `git-clone.md`。

## 1. 环境准备

```bash
pkg update && pkg upgrade -y
pkg install git openjdk-17 unzip tree make
# Gradle 8.7（仓库不含 wrapper jar；Termux 自带 gradle 版本偏旧时直接下载官方包）
# 例：
# curl -LO https://services.gradle.org/distributions/gradle-8.7-bin.zip
# unzip gradle-8.7-bin.zip -d $PREFIX/opt
# export PATH=$PREFIX/opt/gradle-8.7/bin:$PATH
```

Android SDK（Platform 34 + Build-Tools 34）在手机上体积大、易失败；优先用 PC/CI 出包，Termux 只做语法检查与增量构建。

## 2. 拉取 / 进入项目

```bash
# 克隆（大仓库浅克隆，省空间省流量）
git clone --depth 1 <repo-url>
cd <repo-dir>

# 或把既有工程拷到 Termux 家目录后进入
ls -lh app/build/outputs/apk/   # 产物目录约定
```

## 3. 构建命令

```bash
# 仓库根目录；需要 JDK 17、SDK 34、Gradle 8.7
gradle assembleDebug --no-daemon -Dkotlin.compiler.execution.strategy=in-process
gradle assembleRelease --no-daemon

ls -lh app/build/outputs/apk/debug/
ls -lh app/build/outputs/apk/release/
```

## 4. 常见问题

| 问题 | 处理 |
| --- | --- |
| 内存不足 / 编译被 OOM | 调低 `org.gradle.jvmargs=-Xmx1536m`；用 in-process 编译策略；关后台应用 |
| SDK 缺失 | 装 commandline-tools 并配 `ANDROID_HOME`；手机上装不动就转 PC/CI |
| 编译超时 | 走 App 的 `termux_exec` 时把 `timeoutSec` 调到 120；长任务分步跑 |
| 依赖拉不动 | 配镜像源；先 `--offline` 复用缓存；检查网络与凭证 |
| 命令挂住 | 交互式 `vim`/`top` 不要进 exec；用非交互参数 |

## 5. 建议

- 首次构建在电脑 / CI 做，Termux 只做增量与脚本验证。
- 构建脚本放 `scripts/build.sh`，参数化版本号与产物路径。
- 不在 Termux 里执行 `su/sudo`、不动系统分区；克隆与构建产物按 `git-clone.md` 归置。
- 手机端不能保证出包时，交付源码 + `docs/BUILD.md` 构建步骤，并明确告知用户需在 PC/CI 编译。
