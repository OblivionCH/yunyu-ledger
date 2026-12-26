# 云屿记账

> 快记为主、树为回顾的家庭记账 App —— 记录为家人购置物品、备孕备产、生病住院的开销与医疗档案。数据只存在你自己的设备上。

- 单文件 H5 成品：[`云屿记账.html`](云屿记账.html)（零依赖、不联网也能用，双击浏览器打开即可体验）
- Android APK：[Releases](https://github.com/OblivionCH/yunyu-ledger/releases/latest)（`yunyu-ledger-<版本>.apk`）
- 本机云屿软件中心：[`http://127.0.0.1:8787/a/club.yunyu.ledger`](http://127.0.0.1:8787/a/club.yunyu.ledger)

![icon](assets/icon-512.png)

## 功能

**记账台（主形态：快）**
- 大数字键盘 + 10 类目格（🛒日常 🍼备产 💊医疗 🏥住院 🧾检查 👶宝宝 🏠居家 🎁人情 📚学习 ✨其他），选中即高亮
- 成员 / 事务 / 快捷名称（纸尿裤、产检、住院押金、奶粉…）一点即填
- 拍照或从相册选图，记录物品与价格、检查单照片
- 今日卡片：今日笔数、月预算余量与日均可用、已连续记账天数
- 跨天自动回到今天；可补记昨天 / 前天 / 自选日期（不晚于今天）
- 保存 / 编辑 / 删除均带「撤销」

**完整的记录字段**
- 金额、日期、成员、事务、类别、名称、商家、支付方式、备注
- 医疗：医院、医生、诊断 / 结果、医嘱、药品名录（名称 / 规格 / 数量 / 单价）、医保报销（自动不超过金额）、自付

**回顾（树为展示）**
- 时光树：按年 / 月的成长树，每天一个枝桠与果实，可自绘
- 汇总：按月 / 按年 / 分类 / 按人 / 按事务；KPI 含较上月 / 较上年、笔均、日均；分类占比条与下钻；事务预算按全周期累计
- 明细：按日分组（日期 + 笔数 + 当日合计）
- 医疗档案时间线：检查、住院、医嘱与药品一目了然
- 全局搜索：药名、医生、备注、商家、金额都能查

**数据与隐私**
- 账本存本机 `localStorage`，照片存 IndexedDB，不联网、不上传
- 导出 / 导入 JSON 备份；「合并另一台」按 id 去重，两台手机各记各的也能合到一起
- 导出 CSV 表格（Excel / WPS 可直接打开，含报销、医嘱、药品、备注），UTF-8 带 BOM
- 首次打开可载入示例数据体验

## 应用内升级（后续维护不依赖电脑）

APK 内置「我的 → 版本与更新」：

1. 依次检查更新源：**云屿软件中心**（同一局域网，若已填写地址）→ **GitHub 镜像**（gh-proxy.com、gh-proxy.org、jsDelivr）→ **GitHub Release 直连** → **raw 直连**。不在同一局域网（软件中心不可达）或国外访问慢时，自动落到镜像，无需手动切换
2. 发现新版本后，由**前台服务 `UpdateService`** 在后台下载 APK（持有部分唤醒锁 + WifiLock，应用切到后台、锁屏后仍继续；通知栏实时显示进度，Android 13+ 首次会请求通知权限）：**同一时间只用一个源、只写一份临时文件**（不并行下载两份，不浪费流量）——按候选顺序尝试（gh-proxy.com / gh-proxy.org / ghproxy.net / hk.gh-proxy.com 镜像，最后 GitHub 直连；软件中心发现时先试软件中心下载）；某个源连接失败或 10 秒收不到数据，就断开并换下一个源，带 `Range` 从**已下载的字节处断点续传**（只有源不支持续传时才从头下）；下载完成后整包做 SHA-256 与大小校验，不通过则丢掉重下；一轮源全部无进展则报错。界面实时显示百分比、速度、约剩时间、已下载大小与源序号，下载中可随时「取消下载」；回到前台时从原生状态快照恢复进度/完成/失败界面
3. 校验通过后通过 FileProvider 调起系统安装，覆盖安装保留本机账本与照片；应用在前台时自动调起安装，在后台时发「已下载完成，点此安装」通知（点按由 `MainActivity` 自动调起安装，避免 Android 10+ 后台启动 Activity 限制）；已校验的安装包保留在本机（`Android/data/club.yunyu.ledger/files/updates/`），未装成功时按钮为「立即安装 / 重新安装」，**不会重复下载**
4. 首次安装需允许「安装未知应用」，应用会引导到系统设置页；已下载过的升级包不会再下第二次

原生桥 `LedgerNative`（`android/app/src/main/java/club/yunyu/ledger/LedgerNativePlugin.java`）：`getVersion`、`hasCached`、`installCached`、`startDownload`、`getDownloadState`、`cancelDownload`、`canInstall`、`openInstallSettings`、`downloadAndInstall`（兼容）；事件 `downloadProgress`（percent / received / total / speed / index / count）与 `downloadState`（状态快照）。后台下载、通知与唤醒锁在 `UpdateService.java`，全局状态在 `UpdateState.java`，安装工具在 `UpdateInstall.java`；权限：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`、`WAKE_LOCK`、`ACCESS_WIFI_STATE`；返回键先交给网页层 `window.__handleBack()` 关闭弹层 / 回到上一分段 / 回到记账台，再由系统处理。

## 开发与构建

```bash
npm install                 # 安装 Capacitor 依赖
bash tools/build-apk.sh     # 同步 H5 → web/、cap sync、Gradle 构建签名 Release APK → dist/yunyu-ledger.apk
python tools/make-icons.py  # 重新生成图标与启动图（Pillow）
node tools/release.mjs      # 由 APK 生成 releases/version.json 与 Release 说明
npm run publish:mchub       # 把 dist/ 下的 APK 上架到本机云屿软件中心
```

工具链：JDK 21、Android SDK 35（platforms;android-35、build-tools;35.0.0）、Node 22。构建脚本优先使用环境变量 `JAVA_HOME` / `ANDROID_HOME`，也可放在 `.tools/` 或在 `.tools/tools.env` 写 `YUNYU_LOCAL_TOOLS=<工具目录>`。

签名：`.tools/yunyu-release.jks` + `.tools/signing.env`（不入库）；CI 使用仓库 Secrets `YUNYU_KEYSTORE_BASE64`、`YUNYU_STORE_PASSWORD`、`YUNYU_KEY_ALIAS`、`YUNYU_KEY_PASSWORD`。证书 SHA-256：`1ede1210e48115e2446eb58f270ab980fef676c4077232fe19d9b187c43ece44`。

## 发版流程

```bash
node tools/bump-version.mjs 1.0.1 --notes "本次更新说明"
git add -A && git commit -m "release: v1.0.1"
git tag v1.0.1 && git push origin main --tags
# GitHub Actions 自动：构建签名 APK → 生成 releases/version.json → 创建 Release（APK + version.json）→ 提交清单
npm run publish:mchub       # 可选：同步到本机云屿软件中心（局域网升级更快）
```

## 目录结构

```
云屿记账.html            单文件 H5 成品（唯一需要维护的网页源码）
web/index.html           构建时由 tools/sync-web.mjs 复制生成
assets/                  图标（README / 软件中心用）
releases/version.json    当前版本清单（应用内更新读取）
releases/notes/<ver>.md  各版本更新说明
tools/                   构建、图标、版本、发布、软件中心上架脚本
android/                 Capacitor Android 工程（含 LedgerNative 原生插件）
.github/workflows/       tag 触发的自动发布流水线
```

## 版本

当前版本见 [`releases/version.json`](releases/version.json)。
