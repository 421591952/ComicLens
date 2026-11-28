# ComicLens 构建环境依赖清单（停更存档 / 重建指南）

> 本文件是**依赖重建文件**：本地构建环境已按本文末尾的清理清单删除以释放 C 盘空间。
> 恢复开发时，按"重建步骤"一节逐条执行即可完整恢复构建能力（全部可重新下载）。
> 存档时间：2026-11-29，对应仓库 commit：见 `git log` 最新一条。

## 依赖清单

| # | 组件 | 版本 | 原安装位置 | 大小 | 用途 |
|---|---|---|---|---|---|
| 1 | JDK | Temurin **25.0.5.1+2** | `F:\Java\jdk-25.0.5.1+2`（**在 F 盘，未删除**） | — | Gradle/Kotlin 编译 |
| 2 | Android SDK 命令行工具 | cmdline-tools **23.0.0** | `C:\Users\Administrator\AppData\Local\Android\Sdk\cmdline-tools\latest` | ~0.2G | sdkmanager/avdmanager |
| 3 | Android SDK 组件 | platform-tools 37.0.3；platforms/**android-37.0**；build-tools/**37.0.0**；**ndk/29.0.14206865**；cmake/**3.31.1** | `C:\Users\Administrator\AppData\Local\Android\Sdk` | ~4G | 应用/native 编译 |
| 4 | Rust 工具链 | **nightly-2026-08-22**（minimal + rustfmt,clippy,rust-src）+ 目标 `aarch64-linux-android, thumbv7neon-linux-androideabi, x86_64-linux-android` | `C:\Users\Administrator\.rustup` + `~\.cargo` | ~1.3G | native/rust 编译 |
| 5 | Visual Studio Build Tools 2022 | 工作负载 **VCTools**（C++）+ 推荐组件 | `C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools` | ~3.4G | Rust 宿主构建脚本链接器（MSVC link.exe） |
| 6 | Gradle 9.7.1 + 全部依赖缓存 | wrapper 自动管理 | `C:\Users\Administrator\.gradle` | ~3G | 构建系统（会自动重新下载） |
| 7 | GitHub CLI | gh（已登录账号 421591952） | `C:\Program Files\GitHub CLI` | 极小 | 仓库/Release 管理 |
| 8 | git | 2.27.0（系统自带） | `F:\Git` | — | 已存在 |

## 重建步骤

```bash
# 0) JDK 25 在 F 盘未删除，构建前设置环境变量（或写进系统环境变量）
export JAVA_HOME="F:\\Java\\jdk-25.0.5.1+2"

# 1) Android SDK：下载命令行工具并解压到 SDK 根目录
#    最新版地址可在 https://dl.google.com/android/repository/repository2-3.xml 里 grep commandlinetools-win
curl -L -o cmdtools.zip https://dl.google.com/android/repository/commandlinetools-win-16111833_latest.zip
mkdir -p "$LOCALAPPDATA/Android/Sdk/cmdline-tools/latest"
tar -xf cmdtools.zip && cp -r cmdline-tools/* "$LOCALAPPDATA/Android/Sdk/cmdline-tools/latest/"
SDK="$LOCALAPPDATA/Android/Sdk"
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager.bat" --sdk_root="$SDK" --licenses
# 注意：git-bash 下必须加 MSYS_NO_PATHCONV=1，否则包名里的分号会被拆开
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"
"$SDK/cmdline-tools/latest/bin/sdkmanager.bat" --sdk_root="$SDK" "platform-tools" "platforms/android-37.0" "build-tools/37.0.0" "ndk/29.0.14206865" "cmake/3.31.1"

# 2) Rust 固定版本工具链 + Android 目标
curl -L -o rustup-init.exe https://win.rustup.rs/x86_64
./rustup-init.exe -y --default-toolchain nightly-2026-08-22 --profile minimal \
  --component rustfmt,clippy,rust-src \
  --target aarch64-linux-android,thumbv7neon-linux-androideabi,x86_64-linux-android

# 3) Visual Studio Build Tools（Rust 宿主链接需要 MSVC link.exe）
curl -L -o vs_BuildTools.exe "https://aka.ms/vs/17/release/vs_BuildTools.exe"
./vs_BuildTools.exe --quiet --wait --norestart --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended

# 4) Gradle wrapper 会自动重新下载 Gradle 9.7.1 和全部依赖（首次构建约 10-20 分钟）
```

## 构建命令

```bash
cd C:/Users/Administrator/Desktop/pojo/ComicLens
export JAVA_HOME="F:\\Java\\jdk-25.0.5.1+2"
export PATH="$HOME/.cargo/bin:$JAVA_HOME/bin:$PATH"
# github 直连不稳：CMake FetchContent（xz/libarchive/libwebp/corrosion）与 git push 需要走代理
export http_proxy=http://127.0.0.1:7890 https_proxy=http://127.0.0.1:7890

# 调试版（com.comiclens.app.debug）
./gradlew assembleDebug
# 正式版 v1.0.0（无 SNAPSHOT 后缀；debug 签名；发布到 GitHub Releases 供应用内检查更新）
./gradlew assembleRelease -Prelease
# 产物：app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

## 发布新版本

```bash
git push origin main
gh release create vX.Y.Z --title "ComicLens vX.Y.Z" --notes "更新内容" \
  app/build/outputs/apk/release/app-arm64-v8a-release.apk \
  app/build/outputs/apk/release/app-universal-release.apk
# gh 需要先 gh auth login；github 访问走系统代理或 -c http.proxy=...
```

## 其他要点

- `local.properties`（不入库）内容：`sdk.dir=C:/Users/Administrator/AppData/Local/Android/Sdk`
- git remote：`https://github.com/421591952/ComicLens.git`；版本号在 `app/build.gradle.kts`（`releaseVersion` / `versionCode`，升级时 versionCode 必须递增）
- 应用内"检查更新"读取本仓库 Releases，APK 资产名含 ABI（`app-arm64-v8a-release.apk`）即可被识别
- Windows 构建差异：`native/third-party/CMakeLists.txt` 已移除 nettle（上游需 WSL）；加密压缩包不可读
- 手机真机调试：MIUI 需开启"USB 调试"+"USB 安装"；adb 注入按键需要"USB 调试（安全设置）"

## 本次清理清单（释放 C 盘 ~17G）

| 已删除项 | 位置 |
|---|---|
| 项目构建产物（.cxx 4.1G / app build 0.5G / 各模块 build / 项目 .gradle） | 仓库内 build 目录 |
| Gradle 用户缓存（含 wrapper 发行版） | `C:\Users\Administrator\.gradle` |
| Android SDK 整目录（含 NDK/cmake/platforms） | `C:\Users\Administrator\AppData\Local\Android\Sdk` |
| Rust 工具链（rustup self uninstall） | `C:\Users\Administrator\.rustup`、`~\.cargo` |
| VS Build Tools 2022 | `C:\Program Files (x86)\Microsoft Visual Studio\2022` |
| 构建期临时下载（cmdline-tools.zip、JDK zip、testcomics 等） | `C:\Users\Administrator\AppData\Local\Temp\cl-setup` |

**保留**：JDK 25/21/17（F 盘）、仓库源码、GitHub 仓库与 Release、手机上的 ComicLens 应用。
