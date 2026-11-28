# ComicLens

<p align="center">
  <strong>本地漫画阅读器 · 基于 EhViewer 打造</strong>
</p>

ComicLens 是一个**本地漫画阅读器**，界面与核心能力源自 [EhViewer](https://github.com/FooIbar/EhViewer)（主要代码来源），并参考了 [Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) 的本地导入功能。它去掉了全部在线浏览能力，专注做好一件事：**管理、扫描并阅读你硬盘里的漫画**。

## 功能特性

- **扫描目录导入**：指定一个或多个扫描根目录，自动发现其中的漫画（任何包含图片的文件夹即为一部漫画），原地导入、零拷贝
- **漫画阅读**：完整移植 EhViewer 阅读器，多种翻页模式、预加载
- **阅读进度**：自动记录每部漫画读到第几页，列表中可直接显示（可开关）
- **ComicInfo.xml 元数据**：标题、作者（Penciller）、标签、页数全部来自 ComicInfo；没有的文件夹扫描时自动生成；可在列表中直接编辑作者和分类
- **多扫描根**：EhViewer 下载目录和本地漫画目录可以分别配置，重扫时可选择只扫某一个
- **极快扫描**：通过"所有文件访问"权限直读本地文件，上百部漫画的库数秒扫完
- 开源依赖可视化许可证页面

## 快速上手

1. 设置 → CL → 添加扫描目录（首次需要授予"所有文件访问"权限）
2. 主页右上角 ⋮ → 重新扫描（可选择只扫某一个目录）
3. 点击任意漫画开始阅读；阅读进度自动保存并显示在列表中
4. 把新漫画放进扫描目录后，重新扫描即可（几秒钟）

## 构建

环境依赖与一键重建命令见 **[docs/BUILD_ENV.md](docs/BUILD_ENV.md)**，项目结构与功能说明见 **[docs/PROJECT.md](docs/PROJECT.md)**。

```bash
# 官方版（版本号不带 SNAPSHOT，发布到 GitHub Releases 供应用内检查更新）
./gradlew assembleRelease -Prelease
# 调试版
./gradlew assembleDebug
```

应用内"检查更新"读取本仓库的 GitHub Releases（需要仓库保持公开）。

## 路线图

- **在线阅读与下载（计划中）**：计划在保持本地功能不变的前提下，接入更多漫画网站的在线浏览、搜索与下载能力，使 ComicLens 逐步成为"在线获取 + 本地管理"一体化的漫画阅读器。届时现有的扫描/本地阅读体验保持不变。

## 致谢

- [EhViewer](https://github.com/FooIbar/EhViewer)（及其分支 [ZhanZiyuan/EhViewer](https://github.com/ZhanZiyuan/EhViewer)）—— 本项目的主要代码来源
- [Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) —— 本地漫画扫描/导入功能的参考实现
- [Tachiyomi](https://github.com/tachiyomiorg) —— 阅读器组件来源

本项目基于 Apache License 2.0 开源，详见 [LICENSE](LICENSE)。
