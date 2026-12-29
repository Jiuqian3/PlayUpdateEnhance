# Play更新增强

专一屏蔽指定应用的 Google Play 更新，防止商店版覆盖本地安装的 APK 版本。

LSPosed 现代 API 102 模块，作用域仅 Google Play 商店（`com.android.vending`），
包名 `io.github.jiuqian3.playupdateenhance`，纯 Java 原生 Views，无 Compose、无 DexKit 依赖。

当前版本：**2.4.0**（versionCode 240）

## 下载与安装

1. 在本仓库的 **Releases** 页面下载最新版 APK。
2. 安装后打开 LSPosed 管理器，启用「Play更新增强」。
3. 作用域只勾选 **Google Play 商店**，然后重启商店（或重启手机）。
4. 打开模块，在「列表」页把不想被 Play 更新的应用停用即可。

要求：已 Root 并安装支持现代 API 102 的 LSPosed（2.x），Android 8.0+。
核心屏蔽不需要 Root 授权；Root / Shizuku 只是增强档位。

> 本模块只改变商店对已安装版本号的判断，不修改被屏蔽应用本身，
> 也不拦截应用内的更新提示。停用名单随时可撤销、备份与还原。

## 原理

商店在自身进程内比对已安装版本与服务器版本，决定是否提示或自动更新。
模块在商店进程内把已停用应用的版本号报大，商店便以为已是最新。
另可屏蔽商店自身更新：以 DEX 锚点定位自更新调度器与 AutoUpdate v2，
结果按商店版本缓存（含负结果）。

## 界面

四页底栏：

- **主页**：状态卡、设备信息、工作状态、Google Play 版本、操作指引；
  右上角重启自身并刷新检测。
- **列表**：搜索、双下拉分类与来源筛选、状态徽标、详情开关、临时放行；
  按安装来源识别可能被商店版覆盖的风险应用。
- **功能**：全部操作带二次确认与说明。
- **设置**：权限中心、刷新列表、清除图标缓存、名单备份/还原、
  备份商店版本、关于。名单导出走系统保存弹窗选位置，不直接写入。

## 权限与工作方式

普通 / Shizuku / Root 三档。核心屏蔽不需要 Root。
Root 授权融入工作方式选择：未获取时不能选并提示；
已获取时选择需二次确认今后以 Root 方式运行。

LSPosed 服务连接只在进程启动时建立；回前台未连上时以 Root 核查
启用状态，配置另有 Root 备用通道同步到商店钩子。
应用列表被 HMA 类工具隐藏时，Root 模式自动改走 Root 读取。

## 构建

需要 JDK 17、Android SDK platform 37.0、build-tools 36.0.0、Gradle 9.5.0。

```bash
gradle :app:assembleRelease
```

GitHub Actions 会在推送到 `main`、提交 Pull Request、手动触发和
推送 `v*` 标签时自动构建，产物在对应运行的 Artifacts 里；
打标签时还会发布到 Releases。

### 签名

仓库不包含任何 keystore 或密码。未配置 Secrets 时，CI 产物使用
debug 密钥签名，只能作为测试包，不能覆盖安装正式签名版。

要让 CI 产物能覆盖安装，在仓库
Settings → Secrets and variables → Actions 中配置：

| Secret | 内容 |
| --- | --- |
| `KEYSTORE_BASE64` | 固定签名 keystore 的 base64 |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥密码 |

## 已知未验

- 商店内被停用应用不再显示「更新」待目视确认（心跳与钩子已实测）。
- 屏蔽商店自身更新钩子已装上，实际阻断效果未验。
- Shizuku 执行通道尚未接通（检测与模式框架已就绪）。

## 致谢与说明

本项目是对一款同类模块的轻量重写：去广告功能已彻底移除，
只保留并打磨「按应用屏蔽 Play 更新」这一件事。
使用本模块即表示你理解 Root / LSPosed 环境的固有风险，
作者不对因使用造成的任何问题负责。反馈问题请开 Issue，
并附上机型、系统版本、LSPosed 版本与商店版本。
