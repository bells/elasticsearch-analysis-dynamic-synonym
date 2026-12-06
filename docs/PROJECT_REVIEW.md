# 项目审查与修复记录

## Dependabot 依赖核查（2026-12-06）

- 告警 #17 涉及插件打包的 `httpclient5 5.2.1`。上游从 `5.6.3` 起修复该问题，本项目升级到稳定版 `5.6.5`，其传递依赖 HttpCore 为 `5.4.4`。[GitHub 公告](https://github.com/advisories/GHSA-hjcp-jmpx-g3qm) · [Apache 发布记录](https://lists.apache.org/thread/xn9pgglqcrdgfr5zh20ztsqm311zo708)
- 告警 #14、#15、#16、#18、#19 涉及宿主的 Log4j。移除 POM 中独立固定的 `2.25.3` 后，编译与测试使用目标 Elasticsearch 声明的 Log4j 版本。官方容器内的 Log4j API、Core 和 1.x 桥接组件在 9.5.4 均为 `2.26.1`，已包含这五条公告所对应的修复。在 9.3.4 均为 `2.19.0`，其中 #14、#16、#18、#19 仍落在公告的受影响版本范围内。实际影响取决于宿主的日志配置。要从依赖版本层面解决这些告警，应使用包含修复的 Elasticsearch 和与之精确匹配的插件包。[Apache Log4j 安全公告](https://logging.apache.org/log4j/2.x/security.html)
- JDK 21 / Maven 3.9.5 下，两个版本各通过 34 项测试，0 失败、0 错误、0 跳过。两个 ZIP 均通过 `verify-package.py`，包含 HttpClient 5.6.5、HttpCore 5.4.4，未包含 Log4j。通过官方安装器装入匹配的 Docker 镜像后，各通过 4 项冒烟检查，覆盖两种过滤器的本地与 HTTP 词库。

## 热更新与安装验收（2026-12-06）

- 将正式索引的轮询启动移到 `afterIndexCreated`。临时 `_analyze` 和创建索引时的临时 `IndexService` 只读取一次词库。原生搜索分析器重载复用轮询，整条分析链成功构建后才接管新快照。回归覆盖了后续 filter 构建失败以及旧轮询与新解析器交错的情况。
- 远程词库严格解码，整轮共享截止时间，限制解压后的字节数。回归覆盖非法 UTF-8、压缩词库边界、HEAD 与慢速 GET 共用截止时间以及失败后恢复。
- CI 的容器构建通过 `elasticsearch-plugin install --batch` 安装 Maven 验证好的 ZIP。真实节点 smoke 增加临时分析、原生重载、检查重复轮询及索引删除后的清理。

| 验证 | ES 9.3.4 | ES 9.5.4 |
| --- | --- | --- |
| 本地 `mvn clean verify`，Oracle JDK 21.0.12 / Maven 3.9.5 | 34 通过，0 失败，0 错误，0 跳过 | 34 通过，0 失败，0 错误，0 跳过 |
| `verify-package.py` | 通过，9 个 ZIP 根条目 | 通过，9 个 ZIP 根条目 |
| 本地 Docker 官方安装与真实节点 smoke | 通过，两种 filter 的本地和 HTTP 各 1 项 | 通过，两种 filter 的本地和 HTTP 各 1 项 |

容器验收使用 `make build_image_from_zip`，与 CI 安装路径相同。默认 9.5.4 也通过 `make build_image` 在 Docker 内从源码完成 34 项测试、打包和官方安装。验证发生在本地，远端 workflow 和标签发布仍待实际触发。

## ES 9.x 适配（2026-09-25）

当前源码以 ES 9+ 为主，明确构建 **9.3.4** 与 **9.5.4**，默认 9.5.4；旧版继续使用已有 release 包。JDK 21 编译经典插件，POM `revision`、描述符、Docker ARG、ZIP 检查和 Actions 矩阵按精确版本对齐；Docker 插件目录使用与描述符一致的 `analysis-dynamic-synonym`。CodeLibs 没有相应 9.x `analysis-common` / `cluster-runner` 包，规则解析改用 Lucene Solr/WordNet parser，保留 chain-aware 分析、两种 filter、失败保留和宽容解析。`entitlement-policy.yaml` 只声明定时器所需的 `manage_threads` 与远程词库所需的 `outbound_network`，移除了旧 SecurityManager policy。

真实节点检查发现：ES 9 索引创建会为 `METADATA_VERIFICATION` 使用临时 Index UUID；若在工厂构造时登记，临时工厂启动的轮询不会在正式索引删除时收到回调。现仅在正式链特化时登记与轮询，元数据验证只解析一次词库并释放 source/Analyzer。复测删除索引后，两个版本的轮询线程数均为 0；HTTP 服务在删除后也不再收到请求。

| 验证层 | 9.3.4 | 9.5.4 |
| --- | --- | --- |
| `mvn -o -Drevision=<版本> clean verify`（Oracle JDK 21.0.12 / Maven 3.9.5） | 27 tests，0 failures，0 errors，0 skipped | 27 tests，0 failures，0 errors，0 skipped |
| `scripts/verify-package.py --version <版本>` | 9 个根条目，描述符与 Java 21 字节码通过 | 9 个根条目，描述符与 Java 21 字节码通过 |
| 官方 macOS arm64 发行包 | SHA-512 校验、ZIP 安装成功；本地/HTTP 两种 filter 的更新、失败保留、恢复与删除后清理通过 | SHA-512 校验、ZIP 安装成功；相同 smoke 通过 |

安装器会提示这两项 entitlement，需要运维在安装时了解其用途。本机 Docker daemon 未启动，因此未实跑容器构建；Actions 矩阵和标签发布尚未由远端运行。两份真实节点验收使用官方 tar 发行包及自带 JDK 26，区别于本地 Java 21 编译测试。未验证其他 9.x、Windows/Linux 原生环境或集群级长时间负载。

以下章节记录 8.7.1 阶段的历史审查，不代表当前源码的构建版本。

## GitHub Actions 流水线补强（2026-09-25）

`verify.yml` 将 Maven/ZIP 验证与隔离容器 smoke 分成两个有依赖关系的 job；支持手动触发、同分支/PR 旧运行取消、JUnit 汇总与报告/ZIP 附件。容器 job 下载 Maven job 验证的 ZIP，使用 `Dockerfile.package` 安装同一份产物。标签发布先检查标签与 POM 版本，再调用完整 verify；通过后用同一 ZIP 构建并推送明确版本镜像，同时创建或更新 GitHub Release 附件。发布 job 才获得 `contents: write`，普通验证只需读权限。

本地证据：Oracle JDK 17.0.8 / Maven 3.9.5 下 `mvn -o --batch-mode --no-transfer-progress clean verify` 成功，28 项通过、0 failures、0 errors、0 skipped；`python3 scripts/verify-package.py` 检查 10 个 ZIP 根条目和版本/JDK/依赖；JUnit 汇总脚本输出 28/0/0/0；Ruby YAML 解析、Python 语法检查、Make 发布命令预览及 `git diff --check` 通过。沙箱内首次 Maven 运行因临时端口监听被拒绝而报 6 项环境错误，允许本地监听后按相同命令重跑通过。本机 Docker daemon 未启动，未执行容器 smoke；GitHub Actions 尚未从本次未推送修改触发，不能宣称远端发布或运行成功。

日期：2026-09-19。初次审查基线 `d185d39`。本次按用户要求核实 ES 原生方案后，修复当前 ES 8.7.1 分支；未升级插件版本，也未宣称兼容 ES 9.x。

## 定位结论

ES 7.3 起支持原生文件搜索分析器重载，8.10 起支持 Synonyms API 管理集合并自动重载，9.x 继续支持。新项目优先使用原生能力；插件保留直接 HTTP(S) 词库接入和自动文件轮询的价值。官方来源及迁移示例见 [ELASTICSEARCH_SUPPORT.md](ELASTICSEARCH_SUPPORT.md)。

## 修复与证据

| 原发现 | 当前处理 | 验证 |
| --- | --- | --- |
| Docker JDK 8 与目标 17 冲突 | builder 改 JDK 17；POM 使用 `--release 17`；Docker 包含完整测试源码 | Maven 编译与版本/ZIP 检查通过；Docker 本地运行未完成 |
| 空词库初始化绕过后续更新，运行中空 map 破坏 filter | 始终创建 wrapper，空 map 透传；下次 reset 可切换任意有效版本 | 两类 filter 的空→非空→空及 ES 节点实际更新通过 |
| 后台更新线程直接改写活跃 TokenStream | volatile 发布不可变 map，reset 固定版本；委托 Lucene 原生算法，移除复制算法和弱引用登记 | 双类型稳定快照测试、并发读写测试、多词位置长度/偏移及 reset 复用通过 |
| HTTP/本地读取错误被转成空规则或 `1=>1` | 首次失败拒绝初始化；刷新失败保留旧版本并重试 | HTTP 503、断连/超时、非法规则、本地删除与恢复测试通过 |
| 版本标记在解析前提交，失败后不重试 | 成功完成读取与解析后才提交；远程使用同一次 GET 的校验头；失败保持 retry | 同版本失败→恢复、HEAD/GET 之间版本变化测试通过 |
| 一个工厂复用多个分析链的 parser | 每个特化链独立 source、Analyzer 和 map，初始化由工厂锁串行化 | 同工厂不同前置 lowercase 链、并发特化测试通过 |
| 工厂/Analyzer/定时任务生命周期不完整 | 初始失败释放并注销；索引移除关闭工厂；终止 HTTP、协调加载、关闭解析 Analyzer；重复关闭安全 | 失败初始化回调、重复关闭、在途 HTTP 取消、实际 ES 索引删除后的 monitor 退出通过 |
| Graph 特化工厂未提供 identity 同义词过滤器 | 两类特化共用实现，统一返回 identity | 两类链式能力契约验证通过 |
| 远程测试跳过、相对路径名不副实 | 改成自动控制 HTTP 服务；ES config 下真实相对路径验证；使用 JUnit 断言 | 当前全部 28 项执行，无跳过 |
| HEAD 不支持的服务无法更新 | HEAD 405/501 回退 GET；保留 304 与校验头优化 | 受控 HTTP 回归通过 |
| HTTP 资源和超时边界 | 显式建连/连接池/响应超时；标准 charset 解析；最多一次额外重试；限制 Retry-After 等待；关闭终止请求 | 超时恢复、连接关闭、UTF-8 charset 测试通过 |
| 旧 HttpClient 4 assembly 坐标、虚构 MainClass | 移除旧 dependencySet 和无效 manifest，固定 assembly 版本 | ZIP 结构/依赖验证通过，旧坐标警告消失 |
| Docker 排除测试，缺 PR 门禁 | 完整 src 进入构建；新增 PR/分支 Maven、ZIP、容器 smoke workflow | YAML 语法及本地 Maven/ZIP 已验证；远端 CI 尚未触发 |
| 旧发布 action / set-output / 未定义镜像变量 / 全标签推送 | 升级 action；从 github.ref_name 取版本；显式 Docker 命名空间；只发布所选标签；发布依赖 verify | YAML 和 make dry-run 已验证；未执行发布 |
| 非法 interval、陈旧注释、周期 info 噪声 | 非空路径及正数 interval 校验，更新实现/文档；成功刷新 debug、失败简短 warning | 配置测试与源码审查通过 |
| 缺根许可及归属材料 | 按原 POM Apache 2.0 声明补 LICENSE，保留 Lucene 归属 NOTICE；加入 ZIP | 产物检查通过；第三方 JAR 自带许可未改写 |

## 实测基线

环境：macOS 26.6.2 / arm64、Oracle JDK 17.0.8、Maven 3.9.5，使用已缓存依赖离线运行。测试在允许本地监听的环境执行。

- `mvn -o clean verify`：成功，28 项测试、0 failures、0 errors、0 skipped，约 21 秒。
- 实际启动 ES 8.7.1 单节点，通过 `_analyze` 验证本地/HTTP 自动热更新、失败保留/恢复、索引删除后的线程清理。该节点由 ClusterRunner 加载类路径插件，不等价于官方发行包的安全策略/安装验收。
- `python3 scripts/verify-package.py`：检查 ZIP 根条目、描述符属性、依赖、版本及 Docker 工具链配置。
- ZIP 根目录 10 个条目：描述符、策略、LICENSE、NOTICE、项目 JAR、analysis-common 8.7.1、httpclient5 5.2.1、httpcore5 5.2、httpcore5-h2 5.2、slf4j-api 1.7.36。不包含 ES/Lucene/Log4j/JUnit JAR。
- 工作流 YAML 语法解析和 `make -n build_image push_image image_host=example/` 通过；未实际推送镜像。
- 本次修改路径的文档链接、脚本语法和 diff 空白检查通过。提交时按用户要求纳入根 `.gitignore` 的 `.codegraph` 忽略规则，并统一为 LF 换行。
- 源码变更后执行 CodeGraph sync；索引用于导航，不作为运行证明。

本地构建日志为 `/tmp/dynamic-synonym-fixed-verify.log`，测试报告位于 `target/surefire-reports/`。后续 clean/构建会覆盖报告，以上是本次结果快照。

## 仍需环境验收或后续适配

- 本机 Docker CLI 存在，但 daemon 未启动，故未实跑 Docker 构建和容器 smoke。已提供 `verify.yml` 及 `scripts/smoke-test.py`，不能称远端 CI 已通过。
- 尝试下载官方 ES 8.7.1 macOS 发行包，在 180 秒超时后只收到约 21 MB/385 MB；未完成独立发行包 ZIP 安装或其 SecurityManager、模块 classloader、宿主 Log4j 兼容验证。POM 的 Log4j 仍为 provided，由实际宿主提供。
- 未进行 Windows/Linux 原生运行、ES 其他 8.x 或 9.x 适配、集群级长时间负载/内存测量、远端 CI 或发布。
- 快照一致性是单次分析周期内保证；节点间轮询异步、不自动清理 request cache、不重写旧索引。大词库规模上限与整个下载的绝对总时限尚未新增产品配置。
- 本地同尺寸且原地写入后恢复相同 mtime 的修改不保证检测；词库发布应更新时间或原子替换。已有分析链状态保留至工厂随索引移除关闭。

## 历史审查范围

初次审查覆盖生产 Java 类、测试、POM、描述符/策略/assembly、Docker、Makefile、workflow 和 README；大型 `ti_synonym.txt` 仅核对规模和引用，未逐条校验、改写。修复前自动测试为 3 项通过、1 项远程测试跳过，CodeGraph 初始索引 15 文件/369 节点/631 边。
