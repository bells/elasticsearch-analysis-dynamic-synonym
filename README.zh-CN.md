# Elasticsearch 动态同义词插件

[English](README.md) | **简体中文**

本插件提供 `dynamic_synonym` 和 `dynamic_synonym_graph` 两种词元过滤器，定期检查本地文件或 HTTP(S) 词库，并在词库变化后自动重新加载。默认轮询间隔为 60 秒。

## 什么时候需要这个插件？

Elasticsearch 7.3 起支持通过接口重新加载搜索分析器。8.10 起，使用同义词管理 API 更新同义词集时，Elasticsearch 会自动重新加载相关搜索分析器。Elasticsearch 9.x 继续提供这两项能力，新部署可以优先使用原生 API。[重载搜索分析器 API](https://www.elastic.co/docs/api/doc/elasticsearch/operation/operation-indices-reload-search-analyzers) · [创建或更新同义词集 API](https://www.elastic.co/docs/api/doc/elasticsearch/operation/operation-synonyms-put-synonym)

如果已有 HTTP(S) 词库服务，或希望 Elasticsearch 自动轮询本地词库文件，可以使用本插件。[版本评估与迁移指南](docs/ELASTICSEARCH_SUPPORT.md)

## 版本兼容性

默认构建目标为 **Elasticsearch 9.5.4**，Java 编译目标为 **21**。本项目使用 Elasticsearch 经典插件 API，每个 ZIP 必须与宿主 Elasticsearch 的版本精确匹配。

| 构建命令 | Elasticsearch | 验证方式 |
| --- | --- | --- |
| `mvn clean verify` | 9.5.4 | 单元测试与 ZIP 检查，CI 在 9.5.4 容器内安装验证 |
| `mvn -Drevision=9.3.4 clean verify` | 9.3.4 | 单元测试与 ZIP 检查，CI 在 9.3.4 容器内安装验证 |

构建 9.3.4 后，运行 `python3 scripts/verify-package.py --version 9.3.4` 检查对应 ZIP。当前源码明确支持表中列出的两个版本，旧版 Elasticsearch 请使用对应的历史发布包。分析链感知的规则解析与索引生命周期管理目前依赖 Elasticsearch 内部 API，稳定分析插件 API 仍是后续适配方向。

| 插件版本 | Elasticsearch 版本 |
| --- | --- |
| 当前源码 | 9.3.4、9.5.4 |
| 历史发布包 | 8.7.1 |
| 7.4.2 | 7.4.2 |
| 6.1.4 | 6.1.4 |
| 5.2.0 | 5.2.0 |
| 5.1.1 | 5.1.1 |
| 2.3.0 | 2.3.0 |
| 2.2.0 | 2.2.0 |
| 2.1.0 | 2.1.0 |
| 2.0.0 | 2.0.0 |
| 1.6.0 | 1.6.X |

## 安装

1. 使用 JDK 21 和 Maven（推荐 3.9.x），按宿主 Elasticsearch 版本选择上表中的构建命令。生成的 ZIP 位于 `target/releases/`。
2. 在 Elasticsearch 安装目录执行以下命令，将路径和 `{version}` 替换为实际值。安装后重启节点，插件目录为 `plugins/analysis-dynamic-synonym`。

   ```sh
   bin/elasticsearch-plugin install file:///absolute/path/to/elasticsearch-analysis-dynamic-synonym-{version}.zip
   ```

## 配置示例

```json
{
    "index" : {
        "analysis" : {
            "analyzer" : {
                "synonym" : {
                    "tokenizer" : "whitespace",
                    "filter" : ["remote_synonym"]
                }
            },
            "filter" : {
                "remote_synonym" : {
                    "type" : "dynamic_synonym",
                    "synonyms_path" : "http://host:port/synonym.txt",
                    "interval": 30
                },
                "local_synonym" : {
                    "type" : "dynamic_synonym",
                    "synonyms_path" : "synonym.txt"
                },
                "synonym_graph" : {
                    "type" : "dynamic_synonym_graph",
                    "synonyms_path" : "http://host:port/synonym.txt"
                }
            }
        }
    }
}
```

### 配置项

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `type` | 必填 | `dynamic_synonym` 或 `dynamic_synonym_graph`。 |
| `synonyms_path` | 必填 | 相对于 Elasticsearch 配置目录的文件路径，或 HTTP(S) URL。Elasticsearch 9 默认允许插件读取其配置目录内的文件。访问目录外的绝对路径需要额外的宿主权限，插件安装包未授予该权限。 |
| `interval` | `60` | 每轮轮询结束后到下一轮开始的等待时间，单位为秒，取正整数。 |
| `remote_reload_timeout` | `90` | 远程词库每轮更新的总时限，包含 HEAD、GET 和重试，单位为秒。 |
| `remote_max_bytes` | `33554432`（32 MiB） | HTTP 解压后的词库字节数上限。 |
| `ignore_case` | `false` | 匹配输入词元时忽略大小写。规则的规范化也受前置分析链影响。 |
| `expand` | `true` | 展开等价同义词规则。 |
| `lenient` | `false` | 跳过无效的 Solr 规则行或 WordNet 同义词集。词库读取失败仍会导致本次加载失败。 |
| `format` | 空字符串 | 设置为 `wordnet` 时按 WordNet 格式解析，其他值按 Solr 格式解析。 |
| `updateable` | `false` | 设为 `true` 时仅允许在搜索时使用。两种取值都按配置间隔轮询。 |

对于包含多个词元的同义词规则，建议在搜索分析器中使用 `dynamic_synonym_graph`。在索引阶段使用图过滤器时，需要用 `flatten_graph` 展平词元图。热更新只影响后续分析，已写入索引的词元保持原样。

## 更新机制

- **本地词库**。检查文件修改时间、大小和文件标识。发布词库时应更新修改时间或原子替换文件，以便检测变化。原地修改时如果大小和修改时间均未变化，轮询可能检测不到。
- **远程词库**。首次通过 GET 下载，后续通过条件 HEAD 检查。HEAD 返回 200 且校验标记变化或全部缺失时重新 GET，返回 304 时跳过更新，返回 405 或 501 时回退到 GET。其他错误会保留上一次成功加载的词库。
- **加载与重试**。完整读取并成功解析后才发布新版本。刷新时遇到读取失败、非法编码、远程内容超过大小限制或规则解析失败，会保留当前版本并重试。首次加载失败会阻止分析器创建。刷新告警包含失败类别和最近一次成功加载的时间。
- **分析快照**。空词库是有效版本，可与非空词库相互切换。每个 TokenStream 在 `reset()` 时获取最新快照，已经开始的分析继续使用原有版本。
- **轮询生命周期**。索引分析器定期轮询词库，临时 `_analyze` 分析链只加载一次。调用 `_reload_search_analyzers` 可刷新适用的索引搜索分析器并复用轮询任务。移除索引或关闭插件时会释放资源。

词库默认使用 UTF-8，远程响应可以声明其他字符编码。各节点异步更新。如需让缓存的请求结果反映新词库，应在更新后清理相关请求缓存。

早期版本会使用空规则或 `1=>1` 作为失败回退，当前版本采用上述失败处理。轮询按每轮完成后的固定延时调度，避免慢请求结束后集中补跑。

## 开发文档

- 仓库协作约定与变更边界。[项目协作指南](AGENTS.md)
- 组件职责、配置与热更新行为。[架构与行为](docs/ARCHITECTURE.md)
- 构建命令、测试覆盖与打包检查。[开发与验证](docs/DEVELOPMENT.md)
- 有日期的审查发现与验证记录。[项目审查](docs/PROJECT_REVIEW.md)

交付前运行 `mvn clean verify` 和 `python3 scripts/verify-package.py`。GitHub Actions 在推送、拉取请求和手动触发时执行验证，并在对应版本的 Elasticsearch 9.x 容器里通过 `elasticsearch-plugin install --batch` 安装 ZIP，执行冒烟测试。打包验证成功后可下载 ZIP，测试失败时仍可查看 JUnit 报告与测试汇总。

推送 `v9.3.4` 或 `v9.5.4` 标签时，发布流程会在验证通过后将对应 ZIP 附加到 GitHub Release，并发布对应版本的 Docker 镜像。镜像发布需要仓库配置 `DOCKER_USERNAME` 和 `DOCKER_PASSWORD` secrets。本地容器验证需要启动 Docker 服务。[开发与验证](docs/DEVELOPMENT.md)
