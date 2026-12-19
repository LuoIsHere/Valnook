<p align="center">
  <img src="images/valnook.svg" width="96" height="96" alt="Valnook 标志">
</p>

<h1 align="center">Valnook</h1>

<p align="center">本地存储的 Android 个人财务应用。</p>

<p align="center">
  <a href="https://github.com/LuoIsHere/Valnook/releases"><img src="https://img.shields.io/github/v/release/LuoIsHere/Valnook" alt="最新版本"></a>
  <a href="../LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="许可证：MIT"></a>
  <img src="https://img.shields.io/badge/Android-13%2B-3DDC84" alt="Android 13 或更高版本">
  <a href="https://github.com/LuoIsHere/Valnook/actions/workflows/ci.yml"><img src="https://github.com/LuoIsHere/Valnook/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
</p>

<p align="center"><a href="../README.md">English</a> · 简体中文</p>

Valnook 用于管理银行账户、信用卡、定期存款、投资与日常收支，支持 55 种货币。应用无需注册，开发者不运营服务器，数据默认仅保存在本机。仅在开启 OneDrive 备份、自动获取汇率、投资品价格自动更新、AI 功能，或手动检查更新时发起网络请求。

## 主要功能

<table>
  <tr><th>AI 记账</th><th>投资</th><th>卡包</th></tr>
  <tr>
    <td><img src="images/ai-cn.gif" width="240" alt="AI 对话生成账单草稿并确认保存"></td>
    <td><img src="images/investments-cn.gif" width="240" alt="标的汇总页展示现价、持仓与交易记录"></td>
    <td><img src="images/wallet-cn.gif" width="240" alt="卡包信用卡按账期查看资金变动"></td>
  </tr>
</table>

**记账**
- 支持支出、收入与转账。内置 88 个分类，支持重命名、隐藏、排序及新增。
- 每笔账单支持填写优惠、备注、最多 10 个标签，并附加最多 4 张图片；支持不关联账户的收支记录。
- 支持账单标签：可在账单页按标签筛选与搜索，在「设置 › 账单标签」中新建、重命名、修改配色、隐藏、合并及删除。
- 外币账单按当日汇率折算，亦可单独指定汇率；转账支持跨币种与手续费。
- 支出支持全额或分笔退款及待报销标记，可在「报销回款」页管理待收款项。报销回款允许高于原支出，超出部分不计入收支，详情页单独标注「多报销」。
- 快速记账：支持启动应用直达记账页、系统分享文字或图片记账及桌面图标快捷方式。
- 截图记账：控制中心提供「截图记账」控件，授权共享屏幕后截取当前画面用于记账，不写入相册。可在「设置 › 快速记账」中开启「记账后删除原截图」（默认关闭），将 `Screenshots` 目录中的原图移至系统回收站。

**AI 记账**（可选，默认关闭）
- 自备 AI 服务：兼容 OpenAI 对话接口，需填写自有接口地址、模型与 API Key；Valnook 不提供或中转 AI 服务。应用内快速入门以 DeepSeek 为例说明配置流程。
- 支持通过自然语言、系统分享内容或控制中心截图生成账单草稿，确认后保存。开启「自动添加标签」（默认关闭）后，仅从已有未隐藏标签中选取。
- 支持 AI 查询：在本地查询支出统计、信用卡账期及标签汇总，并展示查询依据。
- 可选开启「发送余额和信用额度」（默认关闭，需先启用 AI 查询），用于分析待还金额、可用现金及余额变动。
- 请求由本机直连配置的 AI 服务接口；API Key 在本机加密存储，余额与信用额度默认不发送，账户凭据不发送。发送字段详见 [隐私政策](PRIVACY_POLICY_CN.md#6-ai-功能)。

**账户与资金**
- 主账户下可维护多币种储蓄与信用子账户，支持账户分组管理与折叠。
- 账户页展示近三个月净资产走势；资金变动按日分组并显示变动后余额。
- 信用卡支持记录额度、账单日、还款日及跨账户或跨币种共享额度（按固定比例折算）。
- 信用卡支持按账期查看本期消费、上期账单与待还金额，账单页亦支持按账期筛选。

**投资**
- 支持记录买入、卖出（含手续费）及派息，自动计算持仓均价、已实现盈亏、浮动盈亏与市值。
- 单一标的汇总页整合各账户数据，展示现价、持仓分布、按月交易记录与多周期价格走势（1 个月至全部）。
- 支持按资产类型分类，并提供各标的已实现盈亏明细。
- 支持手动维护价格，亦可在「设置 › 投资品价格自动更新」中接入自有 [Finnhub](https://finnhub.io) 与 [EODHD](https://eodhd.com) API Key：Finnhub 负责美股与美国 ETF 每日收盘价更新（收盘后打开应用获取，无后台联网）；EODHD 按需获取历史收盘价及其他市场价格。缺失收盘价的交易日将在设置页列出。

**定期存款**
- 记录本金、期限与利率，支持联动子账户开立、到期结算及删除。

**汇率**
- 汇总金额按选定主币种折算。默认手动维护，可选开启自动获取，每天首次打开应用时从 [Frankfurter](https://frankfurter.dev) 更新。
- 历史统计按对应日期汇率估值；未设置汇率的币种不计入汇总，并在界面单独标明。

**统计**
- 提供净资产、可用现金与投资市值的日/月走势图，以及按账户、资产类型、币种的资产分布。
- 支出与收入统计按月展示分类环形图、每日柱状图及「按标签」汇总（支持按月、按年及全部查看，并可下钻至明细账单）。

**卡包**
- 支持堆叠卡片视图、内置卡面与自定义图片（统一由卡面库管理）。
- 卡片绑定子账户后可查看余额及资金变动（信用卡按账期展示）。
- 卡背信息（卡号、持卡人、有效期、CVV）在本机通过 Android Keystore 加密存储，须经指纹或锁屏验证方可读取。

**网页端管理**
- 通过二维码或六位配对码将同一局域网内的浏览器与手机配对，管理账户、资金记录与投资，只读查看账单与收支统计。
- 网页端支持查看与按标签筛选账单及查看按标签统计；标签新建与编辑仅限手机端。

**备份与导出**
- 支持本地备份、手动或定时 OneDrive 云端备份及 Excel 导出（账单工作表包含「标签」列）。存储位置支持时，每次写入后执行回读校验。
- 账单图片独立备份至 OneDrive，支持按需取回及手动或定时自动清理本机副本。
- 可选备份加密（**设置 › 加密**，默认关闭）：OneDrive 备份、本地备份及云端账单图片均在本机加密，跨设备或重装恢复时需提供口令或恢复密钥。支持按需勾选「备份包含卡片背面信息」「备份包含 AI 的 API Key」及「备份包含价格数据源的 API Key」（仅写入加密备份）。详见 [备份加密说明](ENCRYPTION.md)。
- 每次 Release 附带离线命令行工具 `valnook-decrypt`，需 Java 11 及以上环境。详见 [备份加密说明](ENCRYPTION.md#opening-backups-without-valnook)。

**启动锁**（可选，默认关闭）
- 打开应用或切至后台超过 30 秒返回时要求生物识别或锁屏验证。锁定期间仍可通过系统分享或桌面快捷方式记账，但不展示余额、信用额度与历史对话。

**界面与更新**
- 支持简体中文与英文，提供浅色、深色与跟随系统主题，内置演示模式。
- 「设置 › 外观」：默认开启液态玻璃效果，提供背景光晕及「省电模式时使用经典效果」开关；系统高对比度下自动启用经典效果。内置轻、标准、强三档预设，并可在「高级设置」中调整 15 项材质与动效参数（实时预览）。外观设置随完整备份保存与恢复。
- 版本更新后首次进入主界面显示「更新内容」弹窗；「设置 › 关于」支持随时重看、手动「检查更新」及默认关闭的「自动检查更新」（每天首次打开应用时连接 GitHub 获取最新版本号）。

## 设计原则

- **本地优先。** 记录仅保存在本机，无账号体系，无开发者服务器。
- **按需联网。** OneDrive 备份、自动汇率、投资品价格自动更新、AI 功能与自动检查更新默认关闭；手动检查更新仅在点击后触发；网页端管理仅限局域网。
- **敏感信息隔离。** 卡背信息经 Android Keystore 加密存储，需身份验证后解密，不进入常规导出及网页端；仅在开启相应选项后写入加密备份。
- **格式开放。** 备份格式公开（[数据库与备份](DATABASE.md)、[加密](ENCRYPTION.md)），主要数据支持导出为 Excel。
- **无广告与追踪。** 不包含广告 SDK 或统计分析库，不将财务数据用于广告或画像。

## 系统要求

- Android 13 或更高版本。

## 安装与升级

1. 从 [Releases 页面](https://github.com/LuoIsHere/Valnook/releases) 下载最新 APK。
2. 在设备上打开安装包，按系统提示授予安装未知应用权限。
3. 启动 Valnook 并完成初始化设置。

**升级：** 使用新版 APK 覆盖安装即可保留现有数据。v0.0.21 采用备份数据版本 22，生成的备份无法在 0.0.20 及更早版本中恢复。

## 快速上手

1. 选择语言并阅读同意隐私政策。
2. 选定主币种；自动获取汇率可在此处或后续在「设置」中开启。
3. 在「账户」页点击 **+** 创建主账户与子账户，填写币种及初始余额。
4. 通过主界面 **+** 录入账单、资金变动、投资交易或定期存款。需启用 AI 记账时，前往 **设置 › AI** 完成配置。
5. 需先行试用时，可在 **设置 › 演示模式** 中切换临时演示数据。

## 注意事项

- 汇率默认手动维护，自动获取数据来自 Frankfurter；投资价格数据源为自备 Finnhub / EODHD 账户，数据仅供参考，并须遵守各服务条款与计费规则。发送字段详见隐私政策 [自动获取汇率](PRIVACY_POLICY_CN.md#4-自动获取汇率) 与 [价格数据源](PRIVACY_POLICY_CN.md#5-价格数据源)。
- AI 生成内容可能存在误差，保存前须自行核对。输入、分享或截取的内容直连所配置的 AI 服务，费用由服务提供方收取。
- 云端备份当前仅支持 OneDrive，Google Drive 备份 [已停用](GOOGLE_DRIVE_BACKUP.md)。
- 未开启备份加密时备份文件为明文，Excel 导出文件始终不加密，请妥善保管。本地备份不含账单图片，账单图片仅同步至 OneDrive。
- 加密备份需使用口令或恢复密钥解密，Valnook 不保存且无法重置凭据；两者同时丢失将导致无法恢复。开启加密前，请将连接同一 OneDrive 的所有设备升级至最新版。
- 卡背信息仅在开启「备份包含卡片背面信息」时纳入加密备份（CVV 另需开启「包括 CVV」）；恢复备份将清除本机原有卡背信息。移除系统锁屏会导致本机卡背密钥失效，开启备份加密期间可从本机加密副本找回。
- 启动锁仅限制界面访问，不对数据库文件加密。
- 网页端管理使用未加密 HTTP/WS 协议，仅限可信局域网与设备使用。
- Valnook 仅作记录与计算工具，不构成投资或财务建议。

## 从源码构建

环境要求：Android Studio、JDK 17 或更高版本及 Android SDK Platform 37。

```bash
./gradlew :app:assembleDebug
```

```bash
./gradlew quickCheck
```

`quickCheck` 将编译所有模块，执行单元测试、Android lint、`detekt`、跨平台代码规则检查（`checkCodeRules`），编译设备测试代码，并使用 Node.js 检查网页端脚本语法。`main` 分支推送与 Pull Request 的 GitHub Actions CI 运行同一命令。

应用采用 Kotlin、Jetpack Compose 与 Material 3 构建，使用 Room、Hilt 与 Navigation 3；网页端界面由 HTML/CSS/JavaScript 编写，经内嵌 Ktor 服务提供。OneDrive 登录与项目签名密钥绑定，使用其他签名密钥构建的版本无法登录 OneDrive。

<details>
<summary>模块说明</summary>

| 模块 | 职责 |
| --- | --- |
| `app` | 启动流程、导航、依赖装配与数据会话。 |
| `core:domain` | 领域模型、财务规则与仓库接口（纯 Kotlin/JVM）。 |
| `core:crypto` | 备份加密、口令规则及密钥文件/加密容器格式。 |
| `core:data` | 数据库存储、仓库实现与备份恢复。 |
| `core:fx` | Frankfurter 自动汇率客户端。 |
| `core:quote` | EODHD 与 Finnhub 客户端及价格更新调度。 |
| `core:webadmin` | 局域网网页端管理服务与配对。 |
| `core:update` | GitHub Releases 最新版本检查客户端。 |
| `core:designsystem` | 公共主题、液态玻璃组件、图标与基础控件。 |
| `feature:*` | 账户、资金、定期、投资、价格数据源、记账、AI、卡包、统计、设置、备份、加密及网页端管理界面。 |
| `tools:decrypt` | `valnook-decrypt` 离线解密命令行工具。 |

</details>

## 文档

- [CHANGELOG.md](../CHANGELOG.md)：各版本变更摘要。
- [docs/CHANGELOG.md](CHANGELOG.md)：各版本完整变更记录。
- [DATABASE.md](DATABASE.md)：数据库结构与备份格式。
- [ENCRYPTION.md](ENCRYPTION.md)：备份加密机制与算法细节。
- [ONEDRIVE_BACKUP.md](ONEDRIVE_BACKUP.md)：OneDrive 备份与图片同步说明。
- [PRIVACY_POLICY_CN.md](PRIVACY_POLICY_CN.md)：隐私政策与免责声明。

## 许可与致谢

Valnook 依据 [MIT 许可证](../LICENSE) 开源。许可范围不包含 Valnook 名称与标志；基于源码分叉或修改分发时，须更换名称与标志，不得以官方名义发布。

第三方库与图标声明见 [THIRD_PARTY_NOTICES](../THIRD_PARTY_NOTICES)。汇率数据由 [Frankfurter](https://frankfurter.dev) 提供；价格数据经自有 [EODHD](https://eodhd.com) 与 [Finnhub](https://finnhub.io) 账户获取。

Microsoft、OneDrive、Google Drive、DeepSeek、OpenAI、EODHD、Finnhub 与 GitHub 均为各自所有者的商标。Valnook 与上述主体无隶属或背书关系。

## 参与贡献

欢迎通过 [Issues](https://github.com/LuoIsHere/Valnook/issues) 提交缺陷报告或功能建议。
