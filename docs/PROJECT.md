# ComicLens 项目说明

ComicLens 是基于 EhViewer 的本地漫画阅读器。本文档说明项目的功能、架构与关键实现，供后续维护/恢复开发时参考。

## 功能总览

| 功能 | 说明 |
|---|---|
| 扫描目录导入 | 一个或多个扫描根目录；任何直接包含图片文件的文件夹 = 一部漫画；原地注册、零拷贝 |
| 阅读器 | EhViewer 完整阅读器（Tachiyomi 移植组件），支持压缩包（CBZ/ZIP）与图片文件夹 |
| 阅读进度 | 存于漫画文件夹内 `.ehviewer`（SpiderInfo CBOR），跨设备迁移文件夹即迁移进度；列表显示可开关 |
| ComicInfo.xml | 元数据源：Series=标题、Penciller=作者、页数、标签；缺失时扫描自动生成；作者/分类可在列表内直接编辑 |
| 多扫描根 | 设置 → CL → 添加扫描目录（支持多个）；重扫时可选范围（全部/单根） |
| 分类体系 | 沿用 EhViewer 分类位标志（MISC/DOUJINSHI/MANGA/…），列表点击修改 |
| 应用内更新 | 读取 GitHub Releases（`REPO_NAME` 由构建时 git remote 推导，需 `-Prelease` 正式构建） |

## 界面结构

应用只有三组界面（compose-destinations 自动生成导航）：

- **主页**（`DownloadsScreen`，start destination）：下载列表即漫画库列表；搜索框仅过滤本地列表；右上角菜单 = 重新扫描 / 下载标签 / 重置阅读进度；FAB = 随机阅读 / 排序
- **设置**：CL（主题、扫描目录、阅读进度开关、媒体扫描）、隐私（应用锁）、高级（崩溃日志、缓存、语言、数据库导入导出）、关于（版本、检查更新、许可证）
- **阅读器**（`ReaderScreen`）：本地文件夹与压缩包共用

抽屉仅两项：主页 / 设置。

## 关键实现

### 扫描导入（`app/src/main/kotlin/com/hippo/ehviewer/download/LocalComicsScanner.kt`）

- `ComicScanner.scan(roots)`：递归遍历每个扫描根，发现包含图片的文件夹（排除 `thumb.*`），并行（concurrency=8）处理
- **gid 稳定策略**：优先采用文件夹内 `.ehviewer` 的原始 gid/token（兼容历史 EhViewer/SXJ 下载，保留进度）；新文件夹用相对路径 SHA-256 派生
- **dirname 绝对路径**：漫画文件夹按绝对路径注册进 `DOWNLOAD_DIRNAME` 表；`downloadDirFor()`（DownloadManager.kt）对绝对 dirname 直接返回、相对 dirname 相对下载位置拼接——新旧格式并存兼容
- **封面**：优先复用文件夹内 `thumb.<任意图片扩展名>`；否则用 BitmapFactory（`openFileDescriptor` + `inSampleSize`）把第一页缩小成 `thumb.jpg`（仅封面生成场景解码图片）
- **进度上报**：`ComicScanner.state`（Discovering / Importing(done,total)）驱动主页进度条

### 本地读取链路（复用 EhViewer 原生机制）

`ReaderScreen` → `EhPageLoader` → `SpiderQueen(MODE_READ)` → `SpiderDen`：
- 文件夹从 `DOWNLOAD_DIRNAME` 解析（`getGalleryDownloadDir` → `downloadDirFor`）
- `PageFileIndex` 接受 1-8 位数字前缀的图片文件名（兼容 `1.jpg` / `00001.jpg` / `00000001.jpg`）
- 页面存在本地文件时完全不触网；pToken 仅对缺失页面的网络补页有意义

### 行级刷新

`DownloadManager.notifyDownloadInfoChanged(info)` → `notifyFlow` → 卡片的 `updatedDownloadInfo { }` 收集器 → 单行即时重组（作者/分类/进度实时刷新）。

### 图片请求

Coil + `DownloadThumbInterceptor`：thumbKey 形如 `gid.jpg|webp`，拦截器从漫画文件夹读 `thumb.<ext>`，全格式支持。

## 模块结构

```
app/            主应用（界面、下载、扫描器、阅读器、更新器）
core/common     通用工具（文件系统抽象 Paths/FileSystem、模型）
core/data       Room 数据库（EhDatabase）+ DataStore 偏好
core/i18n       moko-resources 多语言字符串
core/ui         通用 Compose 组件（卡片、图标、共享元素）
native/         Rust 核心（图片解码/压缩包）+ C 第三方库（xz/libarchive/libwebp）
benchmark/      （已移除）
```

## 与上游的关系

- 代码基座：ZhanZiyuan/EhViewer @ aa1670eb1（Compose 多模块 + Rust native）
- 本地扫描/导入：参考 Ehviewer_CN_SXJ 的 `DownloadAlbumImporter`（图片扩展名列表、自然排序）改造为"原地扫描"
- 已移除：全部在线浏览/登录/更新检查界面、E-Hentai 域名深度绑定；`client`（网络引擎）包保留编译但界面不再触达
- Windows 构建差异：`native/third-party/CMakeLists.txt` 移除了 nettle（上游靠 WSL 编译），代价是加密压缩包不可读

## 数据与迁移

- 漫画本体文件永不复制/移动/改名；应用只写：`.ehviewer`（进度）、`ComicInfo.xml`（元数据）、`thumb.jpg`（缩略图）
- 卸载应用后重装：重新添加扫描目录并重扫即可完整恢复库；阅读进度随文件夹走
- 数据库备份：设置 → 高级 → 导出数据
