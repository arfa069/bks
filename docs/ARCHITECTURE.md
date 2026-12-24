# 当前架构设计 (Current Architecture)

## 1. 系统形态

本产品是一款**本地优先 (Local-first)** 的 Android 应用，配有一个后端，用于处理统一标识认证、设备注册、云端配置、账户级账本同步、短信/邮件验证、账号注销以及 AI 分类代理/日志记录。

Room 是设备端离线真实源；用户明确启用后，后端按账号保存可读的正式同步范围，并作为多设备共享中心。待确认、已忽略和采集证据仍只属于设备端；默认资金账户作为独立账号配置同步。

```mermaid
flowchart LR
  Apps["第三方应用当前活动窗口"] --> A11y["Assists 可见节点文字"]
  Toggle["用户开启自动记账"] --> A11y
  A11y --> Capture
  Capture --> Dedupe["去重匹配"]
  Dedupe --> Pending["待确认队列 (Pending Entries)"]
  Pending --> Review["待确认/审核界面 (Review Queue)"]
  Pending --> Overlay["支付页底部确认框"]
  Overlay --> Ledger
  Review --> Ledger["当前账本 (Room)"]
  Manual["手动录入"] --> Ledger
  Ledger --> Reports["当前账本报表"]
  Ledger --> CSV["当前账本 CSV 导出"]
  Books["所有账本 + 共享本地数据"] --> Backup["加密备份"]
  Ledger -. "属于" .-> Books
  App["Android 应用"] --> Backend["Ktor 后端"]
  Ledger --> Sync["账户同步 outbox / 增量"]
  Sync <--> Backend
  App --> WechatSdk["微信 OpenSDK"]
  Backend --> WechatOauth["微信开放平台 OAuth"]
  Backend --> PG["PostgreSQL"]
  Backend --> SMS["短信服务商"]
  Backend --> AI["云端 AI 服务商"]
```

## 2. Android 全局 MVVM 结构

Android 保持单一 Gradle 模块，生产源码在 `com.bks` 下严格使用三个顶层包；业务名称位于层级之后：

```text
com/bks/
├── model/
│   ├── domain/{account,beta,billsync,categorization,compliance,diagnostics,ledger,review,settings,sync}/
│   ├── application/{account,billsync,review,sync}/
│   ├── data/{local,remote,security}/
│   └── platform/{app,account,billsync,sync}/
├── viewmodel/{account,categorization,diagnostics,ledger,monitoring,review,settings,sync}/
└── view/{app,navigation,common,account,beta,categorization,compliance,diagnostics,home,ledger,monitoring,profile,review,settings}/
```

依赖方向固定为：

```text
View → ViewModel → Model Domain
                       ↑
       Model Data / Application / Platform
```

- `model/domain` 是纯 Kotlin 业务边界，保存领域模型、规则、命令、结果与 Repository/Gateway 接口；不依赖 Android、Room、Compose、ViewModel 或 Shared API wire DTO。
- `model/application` 保存 Session、Cloud Settings、Bill Sync、Review 与 Ledger Sync 协调器，只面向领域接口。
- `model/data` 保存 Room Entity/DAO/Database、Repository/HTTP 实现、wire mapper、备份与加密；Entity/DTO 必须映射为领域类型后才能向上返回。
- `model/platform` 保存 `BksApplication`、`BksAppContainer`、无障碍 Service、WorkManager Worker 与微信 SDK adapter。容器只向 UI composition 暴露领域接口、application coordinator 和必要 platform gateway。
- `viewmodel` 保存 AndroidX ViewModel、UiState/UiModel、UI command/result、reducer 与 Domain → UI mapper；不依赖 Compose、Context/Intent/URI、Room、具体 data 实现或 wire DTO。
- `view` 保存 Activity、Compose、Route、Navigation、Dialog 和界面侧平台操作；普通 Screen 只接收 UiState、actions 与必要平台回调，不访问 Database、DAO、具体 Repository 或 Container。

当前 Android 组件 FQCN 为 `com.bks.view.app.MainActivity`、`com.bks.model.platform.app.BksApplication`、`com.bks.model.platform.billsync.BillSyncAccessibilityService` 和 `com.bks.model.platform.sync.LedgerSyncWorker`。各构建变体的 `${applicationId}.wxapi.WXEntryActivity` 是微信 SDK 要求的唯一包结构例外。

Room 数据库仍为 `bks.db`、schema 版本为 14；schema 历史位于 `apps/android/schemas/com.bks.model.data.local.database.BksDatabase/`。同步使用 v2 WorkManager 唯一名称，Runtime 启动时取消旧名称后再按 Session/eligibility gate 调度。

本地账本由 `RoomLedgerRepository` 直接实现领域 `LedgerRepository` 并只向上返回 `LedgerSnapshot` 与领域模型；`RoomLedgerBookStore`、`RoomLedgerEntryStore`、`RoomFundingAccountStore` 是仅在 data 层协作的 Entity Store。待确认生命周期由独立的 `RoomReviewQueueRepository` 拥有，它直接执行 Pending/Ignored/ledger/outbox 跨表事务，只复用必要 Store，不依赖账本聚合实现。

微信授权的纯契约、授权结果与 callback 位于 `model/domain/account/WechatAuthGateway.kt`；协议同意检查由 `model/application/account/WechatAuthCoordinator.kt` 协调。OpenSDK 启动、回调 Intent 和 purpose-bound 单次 state/relay token 持久化分别留在 `model/platform/account`，ViewModel 不依赖 platform 类型。`AccountSessionCoordinator` 仍是业务 Session 的唯一 owner。

账号入口、账号管理与诊断日志由 `view/app` Route 获取 ViewModel、生命周期感知收集状态并处理平台 callback/effect；对应 Screen 只接收 state、actions 与头像读取等必要 View 平台输入。诊断导出 writer、后台取消和 `FLAG_SECURE` 由诊断 Route 管理，Screen 不再提供 ViewModel 注入或 factory 回退。ViewModel factory 统一位于 `BksViewModelFactories.kt`，`BksApp` 只调用具名 factory 完成根装配。

账本与资金账户管理入口分别与 `LedgerBookManagementScreen.kt`、`FundingAccountManagementScreen.kt` 同名；跨账本列表与两个管理页共用的稳定测试标识集中在 `LedgerTestTags.kt`。Dialog、Snackbar 和保存恢复状态仍由对应 View owner 持有。

`MvvmPackageArchitectureTest` 由 Gradle 注入主源码与测试源码根目录，检查路径/package 一致、三顶层约束、依赖方向、框架类型归属和旧包零残留；同时禁止 ViewModel 引用 platform、Domain 执行文件 I/O，并检查 Screen 入口参数和文件内业务 owner 装配。规则检查 import 与代码中的全限定引用，忽略注释和字符串，并由独立的违规/合法样例自测防止规则退化。`src/test` 镜像被测生产层，测试替身只存在于测试源码。

### 历史演进记录（目录名称已失效）

以下条目记录历次重构决策与当时验证结果；其中旧 `feature`、`data/local` 和根包路径仅是历史名称，现行目录与依赖规则以上述结构为准。
- **领域仓储 (Domain Repositories)**：数据持久化划分为严格的领域接口：
  - `LedgerBookRepository`: 账本的增删改查 (CRUD) 及活动选择。
  - `LedgerEntryRepository`: 活动与软删除条目的生命周期管理及保留期清理。
  - `FundingAccountRepository`: 跨账本共享资金账户管理。
  - 当时的 `LocalLedgerRepository` 实现上述接口；该适配器/门面结构已在 2026-09-06 收敛为当前 `RoomLedgerRepository` 与独立 `RoomReviewQueueRepository`。
- **UI 状态与服务协调器**：
  - `BksAppState`: 统一管理顶层 Tab、个人中心子页面、手动录入入口、列表滚动状态及 `SnackbarHostState`；`MainActivity` 只保留系统生命周期、外部 Intent 转换和 `setContent`。
  - `BksAppBindings` 承载系统权限、设置跳转、外部导航及微信回调，`BksAppOverrides` 仅承载测试替身；生产依赖、Session 恢复、同步副作用和本地状态持久化继续由应用根组合层统一装配。
  - 审核编辑器、账本列表、账本表单模型和账号管理对话框分别位于独立文件，Screen 入口只负责页面状态与事件编排。
  - `BillSyncAccessibilityService` 是 `AssistsService` 的薄 Android adapter，只转发连接、事件、解绑和销毁回调；Application-owned `BillSyncCaptureCoordinator` 唯一持有开关观察、Service capture session、generation、事件调度和取消，`AccessibilityPageReader` 负责根节点选择/遍历/可读文本采集，`CaptureWindowTracker` 负责窗口去重及 in-flight/deferred 状态，`BillSyncCaptureHandoff` 负责识别后的异步持久化交接。同一窗口成功页面仍只创建一次。
- **Application composition root 收口（2026-08-25）**：`BksAppContainer` 是唯一生产 Composition Root，持有 Room、Repository、Gateway 及真正的 Application-level Coordinator/Runtime；测试 override 通过 Container 的 lifecycle resolver 创建相互匹配的 Session、Cloud Settings 和 Sync owner，不存在额外 dependency facade。
  - `BksApp` 是唯一根组合入口，只直接收集现有 owner/Repository state、派生路由所需只读值、转发 `ON_RESUME`、装配 Feature ViewModel/Route 和显示真正全局 Dialog；不持有 Account、Categorization、Review、Ledger、Sync 或 Backup 的镜像状态。
  - 分类规则直接以 `RoomPreferencesRepository.categorizationRules` 为持久真实源；AI 设置由 `AccountSessionCoordinator` 与 `AccountCloudSettingsCoordinator` 共同决定，长期同步任务仍由 Application scope 中的 `LedgerSyncRuntime` 执行。
  - `BksRouteHost` 仅持有 Navigation shell；各 Route 接收 owner、state 与平台 callback 后装配 Screen，Route/Screen 不直接访问 Database、DAO 或 Container。
  - `BksLedgerSyncAccountSwitchDialog` 必须在 `BksTheme` 组合结束后调用。这样账本同步发现账号与本地 Profile 不一致时，AlertDialog 继续使用重构前的主题作用域，不会因结构拆分意外继承应用自定义颜色、字体或组件主题。
- **第四轮 Ledger + Review UI 职责拆分（2026-08-02）**：保持产品交互、Room/同步、OCR、后端契约和数据语义不变，将核心页面拆成可独立核对的渲染与编排边界：
  - Ledger 表单字段与配置位于 `LedgerEntryFormFields.kt`、`LedgerEntryFormConfig.kt`；最近删除、账本管理和资金账户管理分别位于独立 Screen 文件，`LedgerScreen` 只负责路由和 action holder 装配。
  - Review 列表、忽略项弹窗和编辑器工具分别位于 `ReviewQueueListContent.kt`、`ReviewIgnoredEntriesDialog.kt`、`ReviewEditorTools.kt`；`ReviewQueueScreen` 与 `ReviewQueueEditor` 保留页面状态和事件编排。
  - 账本和资金账户删除操作由管理页的长生命周期 Compose scope 启动；删除对话框只发送确认事件。删除完成或失败后，Snackbar 不会因为对话框移出组合而被取消，成功/失败路径由 `LedgerReportsScreenTest` 覆盖。
  - Android Detekt baseline 从 128 项减少到 112 项，已移除 16 个本轮解决或搬迁的问题；`ReviewQueueScreen` 的公开入口参数债务为兼容现有调用方暂时保留。
- **第五轮账本同步后端职责拆分（2026-08-02）**：保持 HTTP/JSON、共享 API、数据库 schema、事务边界、账号删除门控和同步数据语义不变，收缩后端同步内部职责：
  - `LedgerSyncValidation.kt` 集中请求参数和 mutation 合同校验；`LedgerSyncService` 只保留删除门控、Store 编排和领域结果映射。
  - `LedgerSyncMutationNormalizer.kt` 由 JDBC 与 InMemory Store 共用业务唯一键规范化和引用重映射；`InMemoryLedgerSyncMutationOperations.kt` 承担内存 mutation、冲突、幂等结果与 revision 操作，外层 `@Synchronized` 方法继续持有唯一同步锁。
  - `LedgerSyncRoutes.kt` 只负责五个同步 endpoint 的注册与认证/解析边界；`LedgerSyncRouteResponses.kt` 统一成功和错误 JSON envelope；`JdbcLedgerSyncStore` 使用 `AcceptedRecordWrite` 聚合写入参数，SQL 和事务实现保持不变。
  - 后端 Detekt baseline 移除本轮已解决的 8 条同步问题；同步专项 16 项、Backend 全量 212 项（3 项环境门控跳过）和 Android 全量 556 项均无失败，`coverageReport detekt build` 通过。
- **第六轮 Provider 与 AI 服务职责拆分（2026-08-02）**：保持账号验证码、AI 分类、HTTP/JSON、环境变量、数据库 schema、日志隐私边界和失败语义不变，只收缩后端内部职责：
  - `SmtpEmailProviderConfig` 与 `AliyunPnvsSmsConfig` 承载 SMTP/阿里云 PNVS 的不可变配置；`SmtpEmailProvider`、`AliyunPnvsSmsProvider` 保留原 public 构造器作为兼容转发入口，环境变量名称、短信 Provider 选择值、凭据回退顺序、TLS/超时和失败映射均不变。
  - `AiCategorizationService` 只负责请求编排、Provider 调用和成功日志写入；`AiCategorizationValidation.kt` 负责请求与增强上下文授权校验，`AiCategorizationResponseValidation.kt` 负责响应白名单、脱敏解释和异常映射。取消异常继续向上传播，未知运行时异常稳定映射为 `PROVIDER_ERROR`，任何失败都不写成功日志或泄露 Provider 文本。
  - 本轮未新增路由、共享 API、环境变量、数据库表或用户流程。Backend 全量测试 213 项（3 项环境门控跳过）和 backend Detekt 通过；baseline 现仅保留 `AccountRoutesTest` 的 `LargeClass` 历史项。Android 全量、`coverageReport`、根构建和真机验收未因本轮 backend-only 改动重复执行。
- **通用页面识别（2026-08-21）**：自动采集使用 `BillPageParser`，要求完成态、唯一金额、无冲突方向和交易上下文；当时移除了旧平台分类器、OCR 和手动会话。2026-09-10 恢复的历史补录采用下述独立流程，不恢复旧 feature-first 结构。
- **第八轮 分类规则页面职责拆分（2026-08-03）**：保持规则匹配语义、规则持久化、AI 同意状态与可见 UI 行为不变，只拆分 `CategorizationRulesScreen` 的页面职责：
  - 规则列表、规则编辑对话框和 AI 设置区段分别位于 `CategorizationRuleListContent.kt`、`CategorizationRuleDialog.kt`、`CategorizationAiSettingsSection.kt`，`CategorizationAiUiState.kt` 承载 AI 设置状态；`CategorizationRulesScreen` 保留页面状态与装配。
  - 本轮未新增共享 API、数据库表或后端路由，Detekt baseline 无变化。
- **第九轮 微信账号管理 UI 职责拆分（2026-08-03）**：保持账号 Profile 持久化、微信身份绑定/换绑/合并、注销冷静期与可见 UI 行为不变，只拆分 `AccountManagementScreen` 的微信账号管理职责：
  - `WechatAccountManagement.kt` 保留微信账号管理面板的状态与事件编排；昵称/头像 Profile 内容、头像编辑、身份对话框宿主及对话框操作分别位于 `WechatAccountProfileContent.kt`、`WechatAccountAvatarEditor.kt`、`WechatAccountIdentityDialogHost.kt`、`WechatAccountIdentityDialogOperations.kt`。
  - Android Detekt baseline 移除 5 条已解决的 `WechatAccountManagement.kt` 问题；账号专项测试（含新增微信 UI 覆盖）通过。
- **第十轮 账号入口职责拆分（2026-08-03）**：保持 `AccountScreen` 公开签名、页面返回层级、Session 持久化失败撤销、微信回调单次消费、短信倒计时与 Snackbar 生命周期不变，只拆分账号入口文件职责：
  - `AccountScreen.kt` 保留 Compose 状态、微信 Controller 装配、跨页面 Effects、返回处理和子组件装配；认证操作（`isReadyFor`、短信请求、登录、注册、找回及 `completeAuthentication`）机械搬移至 `AccountAuthOperations.kt`。
  - 页面模型、Flow 页 Scaffold 与 Landing/Login/Register/Recovery/LocalMode 内容位于 `AccountAuthContent.kt`；表单字段组件因 Detekt 文件级 `TooManyFunctions` 阈值独立为 `AccountAuthFormFields.kt`；微信登录分支 Scaffold 包装 `WechatLoginFlowPage` 归入 `WechatLoginScreens.kt`。
  - Android Detekt baseline 从 101 项减少到 98 项，移除 3 条已解决的 `AccountScreen.kt` 问题，公开入口的 `LongParameterList` 兼容债务保留。账号专项测试、Android 全量单元测试、`assembleDebug`、`coverageReport detekt build` 均通过，未执行真机操作。
- **第十一轮 数据与备份页面职责拆分（2026-08-03）**：保持账户同步模式与冲突规则、备份格式与恢复事务、CSV 契约与删除语义不变，只拆分 `DataAndBackupScreen` 的账户同步与本地备份职责：
  - `LedgerSyncSettingsSection.kt` 拥有同步区稳定生命周期内的 `syncBusy`、首次同步预览与确认 Dialog、冲突展示；`LocalBackupSection.kt` 拥有文件 Launcher、导出/导入密码、`PendingRestore` 与恢复确认；`DataAndBackupScreen.kt` 保留公开签名、页面标题/返回、共享 `SnackbarHostState` 与危险区。
  - 协程 scope 由 Section 持有，Dialog 关闭后成功/失败 Snackbar 不会被取消；Android Detekt baseline 从 98 项减少到 96 项，移除两条已解决的 `CyclomaticComplexMethod`/`LongMethod`，公开入口与 `BackupPasswordDialog` 的 `LongParameterList` 兼容债务保留。
  - settings 专项、Android 全量单元测试、`assembleDebug`、`coverageReport detekt build` 均通过，未执行真机操作。
- **第十二轮 诊断日志页面职责拆分（2026-08-03）**：该轮只拆分 `DiagnosticLogsScreen` 的页面内容与 Dialog 职责；现行存储、展示与导出语义已更新，以第 10 节为准：
  - `DiagnosticLogsContent.kt` 拥有事件列表、搜索/级别/组件筛选、状态与操作行及直接明文展示的 `DiagnosticEventCard`，只接收状态和事件回调；`DiagnosticLogsDialogs.kt` 承载 Release 开启确认、清空确认与导出结果 Dialog。
  - 导出 Job 继续由页面级 scope 持有，取消不创建文件；`FLAG_SECURE` 边界保留在根函数，并覆盖诊断页从进入到离开的完整生命周期。
  - Android Detekt baseline 从 96 项减少到 94 项，移除两条已解决的 `CyclomaticComplexMethod`/`LongMethod`，公开入口的 `LongParameterList` 兼容债务保留；新增导出失败后结果仍稳定可见的 UI 回归测试。
  - diagnostics/compliance 专项、Android 全量单元测试、`assembleDebug`、`coverageReport detekt build` 均通过，未执行真机操作。
- **第二十四轮全项目收口重构（2026-08-05）**：保持产品 UI、Room/PostgreSQL schema、Shared API、HTTP/JSON、备份格式、同步事务与识别规则不变，只删除重复基础逻辑并收缩职责边界：
  - `AppVisuals.kt` 将壁纸与装饰图片缓存收敛为同一私有实现，容量和对外行为分别保留；`BackendTransportPolicy.kt` 让 AI 设置、AI 分类和 Ledger Sync 共用同一私网 HTTP 测试主机判定。
  - `ReportsScreen.kt` 保留路由与 Overview；分类圆环/排行和现金流面板分别位于 `ReportsCategoryBreakdown.kt`、`ReportsCashFlow.kt`，入口签名、绘制算法、语义节点和布局参数不变。
  - `LocalDataBackupRepository.kt` 保留 Snapshot/Repository 和恢复事务；校验、加密口令、版本 Codec、实体/元数据编码分别位于 backup 下的职责文件，V2/V3/V4 读取、字段顺序和错误语义不变。
  - `LedgerSyncLocalStore.kt` 保留既有 Facade 和事务边界；记录应用、快照/outbox 操作、payload 映射和排序分别外提，`LedgerSyncCoordinator` 将同步拆为 push/pull 步骤，canonical remap、冲突、cursor 和调用顺序不变。Facade 的既有 `TooManyFunctions` 兼容 suppression 保留，未新增其他 suppression。
  - Backend `AccountRoutesTest` 按 Session/Profile、限流、注销、微信和 Identifier 拆为五个路由测试类；未新增测试 Harness，生产代码不变。
  - Android Detekt baseline 从 71 项降至 66 项，Backend 从 1 项降至 0 项；Shared API 7 项、Macrobenchmark 2 项保留，合计从 81 项降至 75 项。本轮专项测试、Android/Backend Detekt、根 `detekt build` 均通过；Android 全量 577 项、Backend 全量 213 项（3 项环境门控跳过）无失败，未执行真机操作。
- **第二十五轮微信账号服务收口重构（2026-08-05）**：保持产品 UI、Room/PostgreSQL schema、Shared API、HTTP/JSON、备份格式、同步事务和微信账号结果语义不变，只收缩单一调用方职责：
  - `WechatAccountService.exchangeWechatCode()` 保留配置/输入校验、OAuth code 交换、用户资料回退、UnionID/OpenID 查找和结果分派；已验证 Session、无 Session 已有身份登录、新身份 `WECHAT_AUTH` 一次性票据及 MergeRequired 处理收口到同文件私有 helper，Session、设备、资料更新和身份 claim 顺序不变。
  - `PersistedLocalDataBackupValidationSupport.kt` 的校验小逻辑回并到 `PersistedLocalDataBackupValidation.kt`；`LedgerSyncSnapshotOperationsSupport.kt` 的 push result 与 business-key canonicalization 逻辑回并到 `LedgerSyncSnapshotOperations.kt`，outbox、metadata、canonical remap、冲突和排序语义不变。
  - 本轮未新增路由、Shared API、环境变量、数据库 schema、UI、事务外壳、Detekt baseline 或 suppression；未执行真机操作。
- **静态代码质量检查**：
  - 通过自动化 Detekt 静态分析 (`config/detekt/detekt.yml`)，在所有 Kotlin 模块中强制约束类最大长度（600 行）、圈复杂度上限及空 catch 块检查。
  - 各叶子模块保存已知问题 baseline，`maxIssues=0`，因此历史问题可逐步消除而任何新增问题都会使构建失败。

## 3. 本地数据模型

核心数据表：
- `pending_entries`: 已捕获但等待审核的候选条目。
- `ledger_books`: 具有稳定 ID 和创建时间戳的具名本地账本。
- `ledger_entries`: 活动及软删除的账本条目，每个条目精准属于一个账本，包含流向、当前用户字段、不可变的捕获溯源信息（若存在）及生命周期时间戳。
- `capture_events`: 来源证据、捕获原因、置信度状态、原始文本引用或加密原始文本。
- `dedupe_links`: 重复候选对象与合并条目之间的关联关系。
- `categories`: 用户分类。
- `categorization_rules`: 商户关键词到分类的匹配规则；当前 Room 表暂留标题、来源和交易类型列作为旧备份与跨版本同步兼容槽，新写入统一置空且领域匹配不再读取。
- `funding_accounts`: 跨账本共享的可复用资金账户（来源透出或用户创建）；手动账户的支付来源可为空。
- `ignored_entries`: 已忽略的待确认条目，保留 30 天可恢复。
- `local_settings`: 当前账本 ID、AI 同意状态、增强上下文同意状态及连续同步设置。
- `account_sync_state`、`account_sync_metadata`、`account_sync_outbox`、`account_sync_conflicts`: 账号绑定、游标、记录版本、持久化待上传变更及人工冲突；不包含 Token。
- `backup_metadata`: 备份时间戳与恢复历史记录。

敏感本地数据处理：
- 将账本、原始证据、商家/标题、金额、分类、资金账户及 AI 请求 Payload 均视为**敏感交易信息**。
- 账本备份离开应用沙箱前必须加密。诊断日志是受用户开关控制的明确例外：设备内分段位于应用私有 `noBackupFilesDir`，但以 UTF-8 明文 `.log` 保存，明文导出后由用户自行管理。

账本生命周期约束（Invariants）：
- 手动导入的候选对象在进入账本前始终先进入全局待确认队列；用户手动撰写的条目在表单校验通过后可直接写入当前账本。
- 当前账本 ID 持久化保存。手动创建与确认待确认条目在开始写入前即锁定目标账本 ID，防止并发切换账本导致条目写入错位。
- 报表、CSV 导出、活动账目查询及最近删除查询均以当前账本为作用域。待确认条目、已忽略条目、分类和去重保持全局作用域。
- 报表只为有收支的月份累计金额，每个月份只解析一次。账目列表与时区都未改变时，ViewModel 复用上次映射和报表。本机数据替换期间清空这份投影。
- 每个账本条目都有一个指向某个账本的非空外键约束。从单账本 Schema 升级的设备会自动创建固定“默认账本”记录，并将活动与软删除条目均归属于它。
- 应用始终至少保留一个账本。仅当账本既无活动条目也无软删除条目时才允许删除；在同一个事务中删除当前空账本会自动选择最早创建的剩余账本。
- 分类和资金账户在所有账本间共享。更新资金账户不会变更其标识符；只有当没有活动/已删除的账本条目、待确认条目或已忽略条目引用它时，才允许删除。
- 确认待确认条目会保留现有的资金账户 ID；否则仅复用名称规范化匹配且支付来源精准一致的账户，绝不自动创建新账户。
- 金额保持为正数最小单位整数（分）。独立的资金流向决定流入、流出或中性报表行为。
- 编辑修改当前用户可见字段时，不得覆盖原始捕获来源、条目来源、待确认条目引用、首次确认时间或保留的捕获证据。
- 溯源信息与生命周期字段保持持久化，但 Release 版 UI 不组装调试元数据区域；Debug 版条目详情可在上下文展示它。
- 软删除条目排除在当前账本的活动查询、CSV 及报表之外，在 30 天内可在该账本中恢复，过期后永久移除。
- Room v5 到 v6 迁移与加密备份 V4 会保留账本归属。V2/V3 备份导入会将旧条目映射入“默认账本”；账本 ID 与引用校验在任何恢复事务修改本地数据前完成，且恢复时优先于依赖条目插入账本。
- 清除本地数据将重新创建一个空的“默认账本”，并将其设置为当前账本。

快照和拉取按实际 JSON 的 UTF-8 字节数分页。后端按顺序累计元素和数组内逗号的字节数，用对应游标和分页标志的空数组响应核算其余字节。拉取优先保留记录，再容纳冲突。每种游标只推进到实际返回的最后一项。

同步资源上限：单实体编码后 UTF-8 不超过 16 KiB；账本/分类/资金账户名称至多 256 字符，商户及备注至多 4096 字符；请求仍为 1 MiB、100 mutation，快照和拉取每次响应不超过 256 KiB。未解冲突每账号至多 1000 条、累计候选及历史 canonical 加固定开销至多 8 MiB；同一实体的等价候选复用冲突，不反复复制当前 canonical。JDBC 用分页 JOIN 读取当前 canonical，SQL 字节长度投影与有界读取在解析前拒绝历史超限字段。实体字节检查也作用于规范化引用与账号合并重映射后的最终编码，任何超限完整回滚。配额也作用于账号合并，并在失败时完整回滚；未解冲突和历史超限数据不自动删除。超限分别返回 `SYNC_CONFLICT_QUOTA_EXCEEDED`、`SYNC_STORED_PAYLOAD_TOO_LARGE`（账号合并为 `SYNC_DATA_LIMIT_EXCEEDED`），Android 在上传因配额失败后仍完整分页下载现有冲突，保留失败及未上传 outbox，不记整次同步成功；游标恢复期间也保留本机候选，解决部分冲突后可恢复上传。用户先处理现有冲突，历史超限记录由维护人员在保留原数据后修复。16 KiB 覆盖常规文本实体，256 KiB 限制单次移动端响应，8 MiB/1000 条限制累计积压。

本地备份入口按实际读取字节限制为 16 MiB，读取固定头部后立即核验 V2-V5，再按上限加一字节识别超限。打开 Provider 使用 CancellationSignal，取消后在 IO 线程关闭底层流；30 秒无结果作为可恢复读取失败。任一时刻至多一个尚未结束的读取，避免不响应取消的 Provider 累积线程。Base64 解码前再次校验长度/ASCII，导出在加密前限制明文尺寸，避免生成无法导入的备份；完整校验后才进入原恢复事务。CSV 所有文本列中和公式前缀及前导控制字符，金额列保持数值，CR/LF/逗号/引号保留 CSV 结构转义。

账户同步合并约束：
- 全新安装生成、且仍与当前内置模板一致的系统分类和初始分类规则只作为启动数据。首次绑定已有云端 Profile 时直接采用云端规范记录，不把安装时间戳或内置模板版本差异排入 outbox 或人工冲突。
- 拉取到旧客户端已产生的同类冲突时，若本机候选仍是未编辑的内置模板，则应用云端版本并清除本机冲突；用户实际修改过的内置记录仍按普通并发修改保留人工冲突。
- 该例外只适用于可验证的系统分类和初始分类规则，不扩展到默认账本或其他正式数据，避免覆盖已有账目关系。

## 4. 捕获流水线 (Capture Pipeline)

流水线阶段：
1. `AssistsService.listeners` 接收窗口状态、内容或窗口集合变化事件。
2. 500 ms 后通过 `AssistsCore.getAccessibilityRootNodes(ActiveWindow)` 复核包名与窗口，并受限采集可读节点文字。
3. `BillPageParser` 在内存中执行通用完成态、金额、方向和上下文准入；商户优先取显式标签值，标签缺失时只在独立完成状态之后、首个交易上下文字段之前跳过金额并提取首个有效独立文本，且统一折叠空白。
4. `BillSyncPipeline` 生成经已验证采集根节点包名映射的支付来源（当前支付宝采集生成 `ALIPAY`，保留 `OTHER` 回退）/ `ACCESSIBILITY_AUTO` / `NEEDS_REVIEW` 候选并执行既有去重。
5. 本地分类规则应用后，`RoomReviewQueueRepository` 仅插入不存在的稳定 ID，并返回实际新增的领域条目。
6. `BillSyncCaptureProcessor` 在入库串行区退出后，将实际新增结果交给 `ReviewNotificationSink` 的非阻塞队列。`ReviewNotificationRuntime` 独立批处理并重读待确认状态；`ReviewNotificationPublisher` 管理系统通知分组、锁屏隐私和撤销。失败是旁路结果，不改变采集成功与去重状态。进程重启只校正已有活动通知，不重放历史记录；没有新增通知 outbox 或数据库迁移。
7. 用户确认后仍由 `RoomReviewQueueRepository` 在单个 Room transaction 内写入当前账本并记录同步 outbox。

通知第二阶段使用独立的 `AttentionReminderRuntime`：`BookkeepingHealthObserver` 订阅已有 `BillSyncServiceHealth` 和系统无障碍授权设置，结合持久化自动记账开关，经 30 秒异常等待/5 秒恢复稳定期控制中断提醒。健康回调仅投递状态变化，通知不进入采集锁。`AttentionReminderCoordinator` 串行管理中断标记、积压冷却与通知撤销；积压创建仅由唯一小时任务 `pending-backlog-reminder-v1` 的 `BacklogReminderWorker` 发起，Room/设置观察只校正现有通知。所有投递均复核最新偏好和队列；冷却时间、故障标记与队列摘要在本地 SharedPreferences 保存，先预约再投递，以最佳努力语义避免重启重复提醒。不新增 Room schema、网络请求、前台服务或精确闹钟。

核心规则：
- 捕获流水线**绝不直接写入**已确认的账本条目。
- `BillSyncCaptureProcessor` 通过领域 `ReviewQueueRepository`（生产实现为 `RoomReviewQueueRepository`）持久化，应用 UI 从 Room Flow 实时刷新。
- 原始页面文字不进入 Room、账本备份、同步或上传链路。诊断日志开启时，每个实际支付宝采集批次会按诊断契约在设备内保存完整采集正文；非支付宝批次只保存元数据。
- 初始本地规则作为可编辑的 Room 记录预置；Room v12 到 v13 仅补入新增的“麦当劳 -> 餐饮”和“中国电信 -> 通讯”规则，不恢复已删除的旧默认规则，也不覆盖用户后续的修改。
- 用户创建或修改的规则优先于未修改内置规则；规则只匹配商户，不重新判断支付来源或交易类型。英文逗号分隔的多个商户关键词采用“任一包含即命中”，并忽略首尾空白、空项、大小写及重复项；相同规范化关键词集合再次纠正会覆盖旧规则。
- 旧规则读取时，商户字段为空则将旧标题关键词提升为商户关键词；旧来源和交易类型仅保留在兼容存储/传输边界，不参与领域匹配。缺少任何商户关键词的旧规则不生效，新保存规则会清空三个旧兼容字段。
- 无商户规则命中退款候选时，交易类型识别结果直接提供“退款”分类建议；商户规则命中时仍优先采用规则分类。
- 分类建议写入待确认前必须解析到当前分类表中的真实 ID，系统分类和自定义分类采用同一约束；目标分类已不存在时不应用建议。

## 5. 去重匹配 (Deduplication)

高置信度合并条件：
- 相同的来源订单号（若存在）。
- 来源、金额、商家/标题、交易时间及交易类型强匹配。

低置信度重复候选对象：
- 金额与时间相近，但商家/标题较弱。
- 同一笔支付产生了不同的来源文本。
- 类似于支付对的退款或转账模式。

低置信度重复项进入待确认队列由用户判断。

## 6. AI 分类 (AI Categorization)

客户端行为：
- 本地规则优先。
- 云端 AI 默认关闭。
- 需要用户登录并明确提供 AI 同意。
- 默认采用最小化 Payload。
- 仅在用户选择开启后才提供增强 AI 上下文。

后端行为：
- Android 应用仅通过 `BuildConfig.BKS_BACKEND_URL` 调用本项目的 `POST /ai/categorize`，Bearer Token 不得转发给第三方 Provider。
- 路由先验证 Session、云写入状态、已保存的 AI 同意及独立的增强上下文同意；注销冷静期账号在读取 payload 前即被阻断。
- 运行时环境工厂通过 `BKS_AI_PROTOCOL=openai-responses|openai-chat-completions|anthropic-messages` 选择协议。三种协议共用 `BKS_AI_ENDPOINT`、`BKS_AI_API_KEY`、`BKS_AI_MODEL`、认证方式和超时配置；Endpoint 必须包含完整请求路径。旧的厂商专属环境变量不再读取。空值、`rule`、未知协议或配置错误均失败关闭。`RuleBasedAiProvider` 仅可由测试代码直接注入，不得通过环境配置选择。所有外部请求仅允许 HTTPS，HTTP 仅限 localhost 测试。
- 认证方式限定为 `bearer`、`x-api-key` 或 `api-key`。结构化输出支持协议允许的 `json-schema`、`json-object` 或 `prompt-only`；Chat Completions 还可显式启用或关闭推理模式。服务端始终再次校验响应长度、字段集合、置信度枚举及分类候选白名单。
- 只有完整验证成功的建议才写入最小化 AI 日志；Provider 缺失、超时、限流、HTTP/解析失败及白名单失败均不写成功日志。
- AI 日志仅保存账号关联、最小请求字段、建议及时间；使用增强上下文时，Provider explanation 也不持久化，改存固定脱敏说明。备注和原始证据不落库，也不进入普通日志、错误响应或 Provider 异常文本。
- AI 日志不等于云端账本同步，日志留存策略必须在公开发布前经过复核。

建议的最小化 AI Payload：
- 商家/标题。
- 交易类型。
- 支付来源。
- 金额区间（非精准金额）。
- 现有的分类候选清单。

若用户开启增强上下文，可包含更完整的标题、备注、来源细节或相邻交易线索。

## 7. 后端服务 (Backend Services)

Ktor 服务构成：
- **认证服务 (Auth Service)**：内部账号 ID、公开账号 UUID、账号 Profile、用户名/邮箱/手机号共享密码、微信 OAuth、身份绑定/换绑与合并、安全解绑、Session 校验及当前 Session 退出登录。Session 默认有效期为 30 天；刷新 Token 不包含在本版本中。
- **验证码服务 (Verification Service)**：按手机号或邮箱分发短信/SMTP 验证码，并统一处理用途隔离、过期、错误次数及限流。
- **设备服务 (Device Service)**：已注册设备及设备状态管理。
- **云端配置服务 (Cloud Config Service)**：同意状态、功能开关、AI 设置及注销冷静期状态。
- **AI 分类代理服务 (AI Categorization Service)**：向 AI 服务商转发请求并保留内测日志。
- **账本同步服务 (Ledger Sync Service)**：提供初始化、分页快照、幂等推送、游标增量拉取和冲突解决，并按 `accountId` 隔离。分页快照首页固定 revision 游标，后续页按该游标读取历史记录；完成快照后从同一游标拉取增量。服务端同账号同步写入与账号合并共用账号行锁，保证 revision 的提交顺序。旧客户端未传快照游标时仍可按原请求读取最新页。冲突通过独立 `conflictCursor` 按 conflict ID 分页，空字符串表示支持分页并开始本轮完整读取；`nextConflictCursor` 与记录 `nextCursor` 分别推进，`hasMore` 包含两种未完成页。Android 普通同步和游标恢复都完成全部页后才标记成功；旧客户端缺少冲突游标且无法在一次响应完整取回冲突时，服务端返回 `SYNC_CLIENT_UPGRADE_REQUIRED`，不返回不完整成功。
- **账号注销服务 (Account Deletion Service)**：注销申请、冷静期状态管理、取消注销及最终清理任务。
- **合规服务 (Compliance Service)**：提供隐私政策、收集清单、第三方清单及权限说明。

账号持久化边界：
- `AccountStore` 保持统一兼容门面，并组合账号生命周期、标识/Profile、验证码、Session/设备、微信身份和跨账号事务能力。
- `AccountService` 保持 Routes 使用的公共门面，内部委派给验证码、标识账号、微信账号、Session 和生命周期五个服务；公开方法、默认参数、环境工厂和错误映射保持兼容。
- `JdbcAccountStore` 保持稳定构造门面。内部能力组件共享 `JdbcAccountStoreContext`；账号密码认证、注册 Session、微信登录/绑定/解绑及敏感票据签发使用共享连接事务，按账号 ID 排序取得账号行锁。内层关闭、提交和 autoCommit 切换不提前结束外层事务，内层回滚传播到外层。内存 Store 使用同一状态锁并在异常时恢复本次状态。微信注册/绑定/解绑和账号合并由事务组件创建唯一连接，并把同一个 `Connection` 显式传给身份、设备、账本同步和云配置迁移 SQL。
- JDBC 仅将确认的唯一键冲突映射为领域冲突；其他 `SQLException` 在事务回滚后继续抛出。
- `InMemoryAccountStore` 作为与 JDBC 语义一致的测试实现，所有能力组件共享一个 `InMemoryAccountState` 和同一把锁，复合身份操作不会使用分离的数据副本。

PostgreSQL 数据表：
- `accounts`：内部自增 `account_id` 与对外稳定 `public_id` UUID。
- `account_profiles`：账号级昵称、头像值及更新时间。
- `account_password_credentials`
- `account_identifiers`
- `account_wechat_identities`
- `account_one_time_tickets`
- `verification_codes`
- `verification_code_send_logs`
- `account_sessions`
- `registered_devices`
- `cloud_config`
- `ai_categorization_logs`
- `ledger_sync_profiles`、`ledger_sync_records`、`ledger_sync_changes`、`ledger_sync_mutations`、`ledger_sync_conflicts`

## 8. 账号与安全 (Account And Security)

密码策略：
- 8-32 个字符。
- 必须包含大写字母、小写字母、数字和符号。
- 使用现代密码哈希算法存储密码。

Session 与传输边界：
- Android 应用在构建时获取后端 URL。Debug 默认使用 `http://10.0.2.2:8080`；Debug 与 Release 均可使用显式配置的 HTTP 或 HTTPS URL，Release 未配置 URL 时保持账号网络不可用。HTTP 仅用于受控测试网络和专用测试账号，因为账号凭据、验证码与 Session Token 不具备传输加密。
- 账本同步、AI 分类及云端 AI 设置同步默认拒绝 HTTP；仅当本地忽略配置 `BKS_ALLOW_HTTP_LEDGER_SYNC=true` 且目标为回环或 RFC1918 地址时允许受控测试。账本同步界面持续显示明文风险；生产网络调用必须使用 HTTPS。
- Android 网络请求在 IO 调度器上使用 `HttpURLConnection`，连接超时 10 秒，读取超时 15 秒。注册、登录、验证码、退出登录及注销操作不会自动重试。
- 受保护路由仅通过 `Authorization: Bearer` 解析身份；客户端提交的标识或表单 Token 绝不用于选取受保护账号。
- 验证码哈希包含标识类型、规范化值、用途和验证码，并以 `BKS_AUTH_PEPPER` 为密钥使用 HMAC-SHA-256 存储；随机 Session Token 仅以 SHA-256 哈希值存储。密码与验证码比较采用恒定时间字节比较。
- Android 在专用偏好设置中使用 Android Keystore AES-GCM 保存 Session v5：业务 Token、公开账号 UUID、主标识、全部登录标识、微信绑定状态、注销状态、昵称和头像值；继续读取旧 v1-v4 Session，并在下一次保存时升级。密文排除在 Room、账本备份、诊断和日志之外。随机持久化的安装 UUID 取代硬件标识符。
- 启动时在后台校验前先恢复加密凭据。网络/配置故障保留离线未校验 Session 和本地账本访问权；仅当显式收到无效 Session 时才清除密文并返回持久化本地模式。
- 微信 OpenSDK 仅使用可公开 AppID。AppSecret、微信 access/refresh token、OpenID、UnionID 和 Provider 原始响应不进入 APK、Android Session、日志或诊断导出；授权 code 只发送自有后端并立即从回调 Intent 移除。
- 生产账号服务默认读取实时 UTC Clock；仅测试显式注入 MutableClock。Session、验证码、票据、登录锁定和注销截止时间都使用该时钟。
- 登录失败/成功仅原子更新计数及锁定状态，并校验所验证密码凭据仍为当前凭据；不会用陈旧凭据覆盖密码。认证验证与 Session/身份副作用处于同一账号事务，密码重置不能被迟到登录越过。
- 微信授权、标识绑定及账号合并票据有效期均为 5 分钟、只能消费一次，数据库只保存 SHA-256 哈希。绑定、合并和解绑轮换业务 Session；Android 保存新 Session 失败时尝试撤销新 Token 并回到本地模式。

身份与合并边界：
- 账号内部以数据库自增 `accountId` 关联 Session、设备、云配置和 AI 日志；对外使用不可变 `accountUuid` 供展示和复制。两者都不能替代 Bearer Token 进行认证。
- 每个账号至多绑定一个用户名、一个邮箱、一个手机号和一个微信身份，所有密码标识共享一份密码与锁定状态。补绑与换绑共用验证码和五分钟单次票据；换绑必须显式标记并在事务中替换同类型旧标识。
- 用户名、邮箱和手机号按统一解析规则规范化；v6 在单事务中将 v5 手机号凭据迁移为账号级密码凭据和 `PHONE` 标识。
- 微信身份优先用 UnionID 识别，缺失时使用唯一 `(appId, openid)`；每次成功授权刷新昵称和 HTTPS 头像 URL。
- 账号级 `account_profiles` 优先于微信资料提供显示昵称和头像。`POST /account/profile/nickname` 与 `POST /account/profile/avatar` 只接受 Bearer 身份；昵称最多 20 个字符，头像仅接受签名和大小均合法、解码后不超过 256 KiB 的 JPEG/PNG Data URL。
- Android 相册与相机入口共用单源 `ImageDecoder`，在 IO 调度器上缩放为最长边 256 像素并压缩为 JPEG；相机临时文件只通过未导出的 `FileProvider` 授予单次 URI 权限，读取后删除。
- 合并仅用于微信纯账号与已有密码账号的互补凭据，并始终保留当前账号；密码账号之间发生标识冲突时禁止转移或合并。当前配置优先、来源独有开关补入、设备按安装 UUID 去重、来源 AI 日志删除；同步记录迁移到目标账号，同一记录的不同版本保留为冲突；双方旧 Session 撤销并删除来源账号。
- 密码及 OAuth 两种合并票据都绑定源/目标账号单调 `authorization_version`；密码重置、解绑和合并原子推进版本并撤销相关未消费敏感票据，旧无版本票据拒绝兑换。JDBC v15 增加该版本及票据关联源账号字段。OAuth 登录在账号锁内重查身份归属及版本，资料刷新仅条件 UPDATE；并发解绑不允许旧身份被资料刷新重新插入。初次未绑定时的并发 claim 最多退出事务后重新取得一次排序账号锁并核验，同账号完成登录、其他账号返回合并预览；已存在绑定的归属或授权版本变化直接拒绝。
- 解绑微信要求账号仍有密码凭据及至少一个登录标识，可使用共享密码，或选择已绑定手机号/邮箱接收专项验证码。身份操作不删除 Android Room 账本；只有用户确认换账号时才原子替换正式同步范围。

登录失败处理：
- 从任一绑定标识连续 5 次密码错误后，账号级密码凭据临时锁定 15 分钟，并建议使用手机号或邮箱找回。
- 登录错误信息绝不透露标识是否存在。

验证码限制：
- 同一规范化手机号或邮箱：60 秒内 1 条，1 小时内 5 条，24 小时内 10 条。
- 同一设备/IP：1 小时内 5 条，24 小时内 10 条。
- 验证码有效期：5 分钟。
- 同一验证码：尝试失败 3 次后作废。

账号注销：
- 7 天冷静期。
- 冷静期内：允许登录、同步读取和取消注销，暂停云端 AI、设备配置及账本同步写入；本机 outbox 继续保留。
- 执行清理时：以幂等方式先删除 AI 日志、云端配置和全部同步 Profile/记录/增量/幂等结果/冲突；仅当清理成功后，才删除账号、设备及 Session。清理失败将保留等待中账号以便后续重试。
- 清除所有本地账本仍属于独立的受保护本地数据操作。

设备端在上传前核对正式数据、同步元数据和待上传队列。连续上传普通账目时，若当前批次全部成功且没有新编辑、永久删除或标识重映射，可在最后一个可上传批次确认时统一复核。其他批次在处理回执的同一事务中立即复核。处理单条冲突时按实体类型与 ID 查询当前值，账目关联的资金账户仍使用稳定同步 ID。

设备端同步 outbox 冻结已排队的 mutation ID、payload 与 base version，用同一内容进行失败重试；后续本机编辑保存在正式表及 Room v14 的 newer-change 标记。服务端确认后按确认版本重排新 mutation；冲突期间保留新编辑作为候选，用户选择候选后再按已解决版本上传。拉取期间已有待上传编辑或删除时，旧云端记录不覆盖本机意图。关闭同步后导入旧版加密备份仍会补齐资金账户稳定 sync ID，默认资金账户的本机选择在账号未验证或离线时进入对应账号 pending cache，恢复验证后重试云端写入。

## 9. 权限架构 (Permission Architecture)

自动记账页面分别追踪用户意图开关、无障碍授权状态、服务实时连接状态和公开 API 可读取的系统电池优化豁免状态。Activity 恢复时刷新系统状态；权限或连接断开不反写用户开关。厂商自启动没有可靠公开查询 API，因此页面只提供诚实的未知状态和受限系统设置跳转；不使用隐藏 API，也不直接请求电池优化白名单。

重要边界：
- 现行判断条件统一记录在[通用交易识别规则](./PAYMENT-RECOGNITION-RULES.md)。
- Service 排除 BKS 自身，只读取可见、非密码、非可编辑文字，限制 512 节点、24 层和 16 KiB。
- Service 不点击、不滚动、不启动应用。候选事件与最终活动根节点接纳支付宝和微信；微信通过 `WechatPaymentWindowGate` 验证同一窗口的原生支付 UI 状态或精确 Lite 支付宿主，聊天、未知窗口和通用 WebView 不因包含支付文字而放行，服务会话结束时清除准入状态。自动采集仅在精确 Lite 支付宿主文字为空且无输入框、未锁定时，通过 `WechatPaymentOcr` 复用本机截图识别；每个验证修订最多三次，前后复核会话、开关、活动窗口与修订，拒绝迟到结果，仅完整微信成功页结构进入原有持久化链路。图片及微信 OCR 原文不落盘或上传，微信批次只保存元数据。新增候选通过 View 层无障碍浮层确认，沿用待确认入账事务。详细边界见交易识别规则；手动补录采用下面的独立会话和读字优先流程。
- 浮层 host 只消费新插入的自动候选，按稳定 ID 去重并逐笔展示；不恢复历史弹框。`BillReviewForegroundReader` 只查询当前窗口类型、层级、父窗口和根包名，不遍历正文；无待展示/编辑请求时不查询窗口。窗口事件仅触发核实，IME、自身浮层和其分类菜单子窗不覆盖来源 application 判断，无法读取最高 application 时不回退到下层支付窗口。暂未知状态单段最多等待 2 秒，保留已展示编辑；明确离开、锁屏、禁用或断连终止本次提示。异步加载与 attach 前以同一请求身份重新核实门禁及待确认有效性，阻止陈旧结果复活；确认仍复用稳定 ID 的既有入账事务。

### 历史账单补录

- `BksBillBackfillRoute → BillBackfillViewModel → BillBackfillGateway / BillBackfillCoordinator` 管理用户选择、开始、结束、计数和十分钟时限。会话仅存于应用进程内，无障碍断连即结束，不修改自动记账用户开关。
- `BillBackfillCaptureRuntime` 属于服务生命周期，每 800 ms 检查当前所选来源窗口，优先使用 `BillBackfillParser` 解析可见文字。微信在读取任何正文之前，须由同一活动窗口的原生账单详情类名和窗口 ID 取得准入；聊天、未知类名与 WebView 即使包含完整账单文字也不读取、不截图。支付宝仍使用原有补录准入。已能解析时绝不调用 OCR；不足时仅安全账单详情可调用 `BillBackfillOcr`，最多每五秒一次，同一页面修订成功识别后不重复截图。
- 截图前后及 OCR 完成后检查会话、来源、窗口和页面修订；锁屏、可见输入框、非账单页面和安全窗口均不进入 OCR。Android 14+ 使用窗口截图，11–13 使用屏幕截图，10 仅读字。Bitmap / HardwareBuffer / TextRecognizer 在结束或异步任务完成时释放，图片和原文不落盘。
- `BillBackfillParser` 必须取得真实交易时间、完成状态、商户、金额和无冲突方向，生成稳定 `backfill-` SHA-256 ID 和 `BILL_SYNC` 来源原因。`BillSyncCaptureProcessor.persist` 复用分类、串行采集锁、Room 去重和通知派发；结果只进入待确认。
- 结束操作先关闭新采集准入，再等待已开始的持久化完成并汇总计数。旧 session 的识别结果不会写入新 session；本机数据替换开始前结束补录。补录所选来源暂不进入自动采集入口，避免两个流程同时采集同一页面。
- 付款发起、密码输入、待支付、处理中、失败、取消以及金额/方向冲突优先拒绝。
- Manifest 保持 `exported=false`，无障碍配置不设置 `packageNames`，通过 `canTakeScreenshot=true` 声明受上述严格门禁限制的截图能力；微信包查询仅供微信登录。
- 微信原生详情类名列表基于当前原生钱包/商城包命名及本地回归样例；未知类名和 WebView 保守拒绝。真实微信安装版本的历史详情页兼容性仍需真机核实，单测仅验证读取前准入和 OCR/重连时序。

## 10. 敏感诊断日志 (Sensitive Diagnostic Logging)

运维指南见 [DIAGNOSTIC-LOGS.md](./DIAGNOSTIC-LOGS.md)。

- 诊断模块（`model/domain/diagnostics`、`model/data/local/diagnostics`、`viewmodel/diagnostics`、`view/diagnostics`）拥有事件契约、认证秘密脱敏、256 KiB 事件上限、普通事件 5 秒抑制、UTF-8 明文 `.log` 分段、查询、清除及无口令明文导出能力；自动记账批次和浮层生命周期事件不参与 5 秒抑制。浮层只记录候选 ID 摘要、来源、耗时、固定原因及异常类型，等待轮询不逐次记录，不保存交易字段或异常 message。
- 自动记账模块（`model/domain/billsync`、`model/application/billsync`、`model/platform/billsync`）将同一包名/窗口在 500 ms 稳定窗口内收到的无障碍事件合并为一次实际采集批次，并在采集或处理得到最终结果后只写一条诊断事件。事件包含秒级时间、各事件类型次数、实际遍历节点数和新增成功/未新增/失败原因。
- 支付宝实际采集批次携带现有 512 节点、24 层、16 KiB 采集边界内的完整可读正文；非支付宝批次的正文为空，只保存元数据。两类事件均在写入前清除认证秘密。
- 每个事件以一行 JSON 编码写入 `noBackupFilesDir/diagnostics` 下的 UTF-8 明文 `.log`。每段最多 1 MiB，现行分段总量最多 10 MiB；仅在超过总上限时滚动删除最旧分段。
- Debug 在 Profile 总览中组装独立诊断入口和页面，入口紧随“合规与隐私”；页面加载最新 1000 条并直接显示与明文导出一致的单行内容，从进入到离开全程启用 `FLAG_SECURE`，不再使用内容遮罩或二次显示确认。
- Debug 默认开启。Release 默认关闭，并在 Profile 入口过滤与诊断路由两层都禁止显示按钮或页面。关闭开关保留历史；清空会删除现行 `.log`、遗留 `.aadlog` 与遗留诊断密钥。旧 `.aadlog` 不读取、不迁移。
- 导出无需口令，在 Downloads 生成 UTF-8 明文 `.log`，且不会随本机数据删除。账本 V5 备份仍独立使用 PBKDF2-HMAC-SHA256/AES-256-GCM 加密，机制前缀保持 `AUTO_ACCOUNTING_BACKUP_V5:`。
- 生产 Logcat 仅接收元数据、稳定原因、计数及相关性 ID。页面正文及完整异常消息绝不出现在生产 Logcat 中。

## 11. 构建与验证目标 (Build And Verification Targets)

Android 端检查：
- 解析器、规范化器、去重逻辑与分类规则的单元测试。
- Room 数据库迁移测试。
- 可行时对关键界面进行 Compose UI 截图测试。
- 实用条件下的权限状态与本地数据库流程仪表化测试。

后端检查：
- 统一标识、密码策略、短信/邮件验证码限流、注销状态机的单元测试。
- 基于 PostgreSQL 测试容器或本地测试数据库的集成测试。
- 应用/后端 API Payload 的契约测试。

内测手动检查：
- 自动记账四种页面状态、授权入口和开关/权限分离。
- 通用页面准入、拒绝条件、待确认持久化，以及支付宝/非支付宝诊断正文留存边界。
- 诊断日志开关、认证秘密脱敏、UTF-8 明文分段、全程 `FLAG_SECURE`、无口令 `.log` 导出、旧 `.aadlog` 忽略/清空和 Downloads 留存语义。
- 备份导出与导入。
- 账号注销冷静期与取消注销流程。
- Session 持久化失败、离线重启、显式无效 Session、当前 Session 退出登录失败、Bearer 防冒充及哈希凭据迁移。
