# 空调记账本 主版

主用版：桌面名「空调记账本」。

- 应用 ID：`com.kongtiao.app`
- 版本：1.18.204（versionCode 528）
- 签名：仓库内 `keystore/release.jks`（SHA-256 `7073BEFF…`），以后每次编译签名都不变，新版可直接覆盖安装、账本记录不丢
- 仓库必须选 **Private**（带签名文件，不能公开）

## 编译出 APK

1. 打开仓库顶部 **Actions** → 左侧 **Build APK** → 右侧 **Run workflow** → 绿色按钮
2. 等 2～4 分钟刷新，点进这次运行 → 页面底部 **Artifacts** 下载 `主版-apk.zip`
3. 解压得到 `app-debug.apk`，传到手机安装（允许「未知来源」）

## 以后改页面 / 改代码

改完 `app/src/main/assets/index.html`（或 Java 代码）→ Commit → Actions 再跑一次 → 下载新 APK 覆盖安装。

## 首次上传要点

- 上传这些内容：`app/`、`keystore/`、`.github/`、`build.gradle`、`settings.gradle`、`gradle.properties`、`.gitignore`、`README.md`
- **不要**上传 `local.properties`（里面是本机 SDK 路径，GitHub 上会报错）
- `.github` 是隐藏文件夹，浏览器可能漏传 → 用 **Add file → Create new file**，文件名填 `.github/workflows/build-apk.yml`，把同名文件内容粘进去
