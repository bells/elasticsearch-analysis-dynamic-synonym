# 架构与行为

当前源码针对 ES 9.3.4 与 9.5.4，默认构建 9.5.4；两者各自产生精确匹配宿主版本的经典插件 ZIP。原生替代方案见 [版本与定位](ELASTICSEARCH_SUPPORT.md)，测试命令见 [开发指南](DEVELOPMENT.md)，变更证据见 [项目审查](PROJECT_REVIEW.md)。

## 组件边界

| 组件 | 职责 |
| --- | --- |
| `DynamicSynonymPlugin` | 注册两种 filter，按 ES Index 跟踪工厂，索引移除/插件关闭时释放资源 |
| `DynamicSynonymTokenFilterFactory` | 读取配置，按分析链创建独立解析 Analyzer、词库源和快照；调度轮询 |
| `DynamicSynonymGraphTokenFilterFactory` | 复用基础工厂，只改变 TokenStream 类型 |
| `SynonymFile` / 两个实现 | 检查源版本，读取完整词库，成功解析后提交版本标记 |
| `SynonymRuleParser` | 复用 Lucene 的 Solr/WordNet parser；宽容模式按 Solr 行或 WordNet synset 组跳过不可解析规则 |
| `AbsSynonymFilter` | 在 `reset()` 时取快照，管理一次分析周期的 delegate 生命周期 |
| `DynamicSynonymFilter` / `DynamicSynonymGraphFilter` | 委托宿主 Lucene 的 `SynonymFilter` / `SynonymGraphFilter` 算法 |

```mermaid
flowchart TD
    P[插件 / Index 生命周期] --> F[工厂]
    F --> C[每条分析链独立 ChainState]
    C --> A[专用解析 Analyzer]
    C --> S[本地或远程 SynonymFile]
    F --> W[单线程 fixed-delay 轮询]
    W --> S
    S --> B[完整读取 / 解析新 SynonymMap]
    B --> V[volatile 发布完整快照]
    V --> R[TokenStream reset 获取版本]
    R --> L[Lucene delegate 完成当前分析]
```

## 热更新一致性

元数据校验、临时 `_analyze` 和索引创建时的临时 `IndexService` 只读取一次词库，随即释放 source/Analyzer。正式 `IndexService` 在 `afterIndexCreated` 回调中启动轮询，避免 ES 的临时服务使用同一个索引 UUID 时留下任务。工厂内按 tokenizer、char filters 和前置 token filters 的配置名称区分解析链，规则解析使用实际链的 `getSynonymFilter()`。

每个工厂通过单线程 `scheduleWithFixedDelay` 串行检查各链。ES 的原生重载和临时分析都用 `RELOAD_ANALYZERS`。在当前支持的版本中，原生重载从组件表按名称查回同一个工厂实例，临时分析的查找会新建工厂。原生重载先用新分析链解析词库。ES 接受整条链后，新链首次分析时才接管现有轮询并释放旧资源。如果旧链在这期间轮询到了较新的词库，新链会立即安排一次刷新，使用新链的前置分析组件重新解析。构建失败保留旧快照。轮询告警包含 filter 名、脱敏失败原因和最近成功加载时间。

新 map 通过 `volatile` 发布，不枚举或改写活跃过滤器。过滤器在 `reset()` 读取当前 map，在同一次 TokenStream 周期的 `incrementToken()` / `end()` 中保持该版本。下一次 reset 使用新版本；Lucene Analyzer 的 TokenStream 复用仍能感知更新。

空词库是成功加载的一种状态：delegate 直接使用输入流，但 wrapper 始终存在，因此空→非空→空都可更新。旧 delegate 与新 delegate 共享 input/attributes；更换时不能关闭旧 delegate，否则会提前关闭输入；最终 `close()` 关闭当前链。

两个特化工厂统一返回 identity `getSynonymFilter()`，构建后续同义词规则时不会把前一个同义词 filter 的堆叠输出带入 parser。Graph 多词路径保留位置长度；用于索引时仍需考虑 `flatten_graph`，推荐用于搜索分析。

## 配置

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| `type` | 必填 | `dynamic_synonym` 或 `dynamic_synonym_graph` |
| `synonyms_path` | 必填，非空白 | HTTP(S) URL，或可访问的本地路径 |
| `interval` | `60` | 正整数秒；每轮结束后等待的时间，非正数在构造时拒绝 |
| `remote_reload_timeout` | `90` | 正整数秒，远程检查、下载和重试共享的整轮时限 |
| `remote_max_bytes` | `33554432` | 正整数，HTTP 解压后的词库字节上限，默认 32 MiB |
| `ignore_case` | `false` | 匹配输入时忽略大小写；规则规范化仍受解析分析链影响 |
| `expand` | `true` | parser 的等价规则展开选项 |
| `lenient` | `false` | 宽容解析选项；不代表吞掉网络错误 |
| `format` | 空字符串 | `wordnet`（不区分大小写）使用 WordNet，其他值使用 Solr parser |
| `updateable` | `false` | true 返回 `SEARCH_TIME`，false 返回 `ALL`；两者都轮询 |

## 源版本与失败处理

本地路径使用 `env.configDir().resolve(location)`。相对路径基于 ES config 目录；ES 9 默认允许插件读取 config，当前打包的 entitlements 不授予 config 外绝对路径读取。无工作目录/classpath 回退。UTF-8 读取；比较修改时间、长度及 file key，因此时间回退和原子替换也能触发更新。读取前后版本标记不一致时丢弃本次加载，下轮重试。只有解析成功后提交标记；删除/读取失败保留旧 map，恢复后重试。同一文件原地改写且修改时间与长度均不变的情况不保证检测，发布词库应更新 mtime 或使用原子替换。

远程首次直接 GET。之后 HEAD 带上一次成功 GET 的 ETag/Last-Modified：304 不更新；200 且标记变化或两个头都缺失则 GET；405/501 回退本轮 GET；其他状态视为检查失败。HEAD 标记不提前提交。

GET 仅接受 200。响应使用 Content-Type 声明的 charset，缺省为 UTF-8，非法字节按源读取失败处理，`lenient` 只对规则解析起作用。字节上限在解压后、解码前应用。空内容是有效空词库。GET 失败后下轮继续 GET，即使校验头没有再次变化。完成读取和解析且处于期限内时，提交本次 GET 的版本标记。

HTTP 保留 10 秒建连/连接池获取超时、HEAD 最长 15 秒响应超时和 GET 60 秒响应超时。HttpClient 对可重试请求最多额外尝试一次。插件共享一个调度器执行整轮截止时间，超时会取消当前 HTTP 请求。进程内不可中断的 DNS 或 Lucene 构建可能在截止后才返回，超期结果会被丢弃。

## 资源生命周期

工厂关闭时先停止后续调度、标记链关闭并关闭 source（远程 client close 中断在途 HTTP），再等待该链加载临界区结束并关闭解析 Analyzer。已关闭链不会发布新 map。关闭可重复调用；插件监听 `afterIndexRemoved`，清理删除、关闭或移除索引对应的工厂；插件退出作最终兜底。

同一工厂的不同解析链分别持有 map/source/Analyzer。原生重载复用轮询任务，插件退出时还会关闭 HTTP 超时调度器。各节点异步更新，request cache 按需清理。热更新影响之后的分析。

## 交付

POM 的 `revision` 默认 9.5.4，可通过 `-Drevision=9.3.4` 选择另一个明确目标；ES 依赖和插件描述符跟随该版本。Java 使用 `--release 21`。ES 9.x 不再依赖未发布的 CodeLibs `analysis-common` 与 `cluster-runner`；assembly 将描述符、策略、LICENSE/NOTICE、项目及必要 HTTP 依赖 JAR 放入 ZIP 根目录，不打包宿主 ES/Lucene/Log4j 或测试 JAR。

打包的 `entitlement-policy.yaml` 只向插件非模块化代码授予 `manage_threads`（定时轮询）和 `outbound_network`（HTTP(S) 词库）。不再打包旧 `plugin-security.policy`；官方 9.5.4 安装器会显示上述两项 entitlement 请求。config 目录读取由 ES 默认授权，未扩大到任意文件路径。

本地 `Dockerfile` 以 JDK 21 执行完整 Maven 测试，运行镜像由 `ES_VERSION` 精确选择。Actions 为 9.3.4、9.5.4 分别生成并检查 ZIP；两条容器构建路径均调用对应 ES 镜像内的官方安装器安装该 ZIP。标签仅允许支持清单中的精确版本，发布前等待两个矩阵验证通过，然后推送该标签的镜像、附加对应 ZIP 到 GitHub Release。
