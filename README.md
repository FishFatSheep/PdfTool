# PDF 工具箱（PdfTool）

一个**完全离线**的 Android PDF 处理工具：页面组装、涂鸦贴图、图片转 PDF、白板、水印（加/去）、加密解密、阅读、批量处理，全部在本地完成。

> 无网络权限 · 无账号 · 无广告 · 无埋点 · 不上传任何文件

[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/release-v1.0.1-brightgreen)](../../releases)

---

## 功能

| 功能区 | 能力 |
|---|---|
| **页面组装** | 合并 / 删页 / 取页 / 提取重排，拖拽排序，页面预览 |
| **涂鸦贴图** | 在 PDF 页面上手写（钢笔 / 记号笔 / 荧光笔 / 橡皮）+ 贴图 |
| **图片转 PDF** | 多张图片按顺序合成 PDF，支持缩放、旋转、边距 |
| **白板** | 新建空白 PDF，多页编辑、富文本与图片、支持插入到已有 PDF |
| **水印** | **加水印**：文字/图片，平铺/单个，间距、偏移、透明度、旋转，实时预览<br>**去水印**：自动检测注释 / 重复对象 / 内联文字，支持指定文字 |
| **加密 / 解密** | AES-128/256、权限位设置；解密支持检测已加密 PDF 并中文引导 |
| **PDF 阅读** | 逐页预览、缩放、跳页，可作为系统 PDF 打开方式 |
| **批量处理** | 加水印 / 去水印 / 解密 / 加密，**批次前内存评估 + 内存上限 + 自动降速 + 密码策略** |

### 特色

- **大文件友好**：内存不足时自动切磁盘溢出模式，处理前给出峰值估算与风险等级
- **失败保护**：覆盖写入前先备份、写后回读校验，校验失败自动回滚
- **断点续传**：长任务中断后可从检查点继续
- **统一密码处理**：11 个导入入口对加密 PDF 给出一致的中文提示，并可一键跳转解密
- **内置中文字体**：水印与白板导出使用内置 Noto Sans/Serif SC，不依赖设备字体

---

## 系统要求

| 项 | 要求 |
|---|---|
| Android 版本 | **Android 10（API 29）及以上** |
| CPU 架构 | 任意（APK 无原生库，arm64 / armv7 / x86 均可） |
| 内存 | 建议 ≥ 2 GB（3 GB 更佳） |
| 存储 | 建议预留 ≥ 300 MB |
| Google 服务 | 不需要（无 GMS 依赖，华为/鸿蒙可正常使用） |
| 权限 | **不需要任何权限** |

---

## 安装

1. 在 [Releases](../../releases) 下载最新的 `PdfTool-vX.Y.Z-release.apk`
2. 允许文件管理器/浏览器「安装未知来源应用」
3. 安装即可

> APK 使用固定签名，后续版本可直接覆盖安装，保留设置。

---

## 构建

环境：JDK 17 + Android SDK（compileSdk 34）

```bash
git clone <this-repo>
cd PdfTool

# Debug
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Release 签名需要自行在项目根目录创建 `keystore.properties`（参考 `keystore.example.properties`），然后：

```bash
./gradlew assembleRelease
```

Windows 下用 `gradlew.bat`。仓库不包含任何签名私钥。

---

## 测试

```bash
./gradlew testDebugUnitTest     # 139 个单元测试
```

单元测试覆盖：文本排版、白板分页与命中、涂鸦视口、插入计划、水印配置与引擎参数、批量命名与内存估算、密码异常文案等。

此外应用内「设置 → 运行内存自检」提供 17 项端到端自检（ScratchFile 落盘、合并、重压缩、断点续传、涂鸦导出、加解密、字体、白板、插入 PDF、水印、去水印、批量、统一密码处理），可在真机上一键验证核心链路。

---

## 技术栈

- **语言**：Kotlin 1.9 / JDK 17
- **PDF 引擎**：[PDFBox-Android](https://github.com/TomRoush/PdfBox-Android) 2.0.27.0
- **UI**：AppCompat + Material 3 + ViewBinding + ConstraintLayout
- **数据**：Room
- **图片**：ExifInterface、AndroidSVG
- **异步**：Kotlin Coroutines
- **测试**：JUnit4 + Robolectric

---

## 项目结构

```
app/src/main/java/com/angler/pdftool/
├── core/            # 业务核心（无 UI 依赖）
│   ├── assemble/    #   页面组装
│   ├── batch/       #   批量处理（内存估算 / 运行器 / 输出）
│   ├── checkpoint/  #   断点续传与覆盖回滚
│   ├── font/        #   字体与文字排版
│   ├── image2pdf/   #   图片转 PDF
│   ├── ink/         #   涂鸦
│   ├── io/          #   文件访问与缓存
│   ├── pdf/         #   PDF 读写、渲染、内存自检、密码探测
│   ├── security/    #   加密 / 解密
│   ├── watermark/   #   水印引擎 / 扫描 / 去除
│   └── whiteboard/  #   白板模型与导出
├── ui/              # 各功能区界面
└── ui/home/         # 首页
```

---

## 隐私

- Manifest 中**未声明任何权限**（包括 `INTERNET`），应用在系统层面无法联网
- 所有文件通过 Android 存储访问框架（SAF）由用户选择，不扫描、不上传
- 无第三方统计、无广告 SDK

---

## 已知限制

| 项 | 说明 |
|---|---|
| Android 9 及以下 | 不支持（minSdk 29） |
| 32 位真机 | 未实机验证；APK 无原生库，理论兼容 |
| 混淆 | 首版 Release 未开启 R8（PDFBox 依赖反射），后续版本考虑 |
| 多语言 | 仅中文 |
| 自动更新 | 无，需手动下载新版本覆盖安装 |

---

## 更新记录

见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

---

## 许可证

[MIT](LICENSE)

## 免责声明

本工具仅供个人文档处理使用。请确保你对所处理的文档拥有合法权利；请勿用于去除他人版权水印等侵权用途。