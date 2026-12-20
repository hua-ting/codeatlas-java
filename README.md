# CodeAtlas

面向 Java / Spring 源码的本地架构导航原型。关联 HTTP 入口、类与方法、调用关系和固定快照中的源码。

**当前应用版本为 0.11.0，分析器版本为 0.7.0。** 本版增加构造器索引与调用边、Record/Enum 类型及显式成员索引；分析器索引语义变化后版本由 0.6.0 升至 0.7.0，同一源码重新分析会得到新快照 ID，旧快照仍可直接读取（跨分析器版本比较会标记不可比）。支持本地索引、显式本地 JAR 依赖、快照历史、符号搜索、双向调用导航、HTTP 入口影响候选、Repository 数据操作解释、MyBatis Mapper/XML 关联、分类诊断和源码定位；AI 问答、向量检索、MCP、远程克隆和公网服务尚未实现。


![从接口沿调用链查看方法和源码](docs/workbench.png)

源码采用 [MIT 许可](LICENSE)。从 backend 目录运行 `mvn test` 可复现单元与集成测试。分析结果表示有源码证据的调用候选，运行时代理、反射和动态分发可能产生不同的实际路径。

## 启动和测试

需要 JDK 21、Maven 3.9+，当前不需要数据库或模型 API Key。

IDEA：以 Maven 项目打开 backend/pom.xml，Project SDK、运行配置 JRE、Maven Runner JRE 均设为 Java 21。运行 dev.codeatlas.CodeAtlasApplication，Working directory 设为项目的 backend 目录。看到 Started CodeAtlasApplication 后打开 http://127.0.0.1:8087/。

Windows PowerShell：在项目根目录运行以下命令。IDEA 已占用 8087 时不要再启动一个服务。

    .\dev.ps1 -Task test     # 测试
    .\dev.ps1 -Task package  # 测试并打包
    .\dev.ps1 -Task run      # 测试、打包、启动

脚本自动切换工作目录；若项目旁存在 .tools/java21/，优先使用其中 JDK，否则使用 JAVA_HOME。run 会复制构建包到 target/runtime 的独立目录后启动，避免 Windows 占用下一次构建的 JAR。工具、运行副本和下载缓存不提交 Git。

通用 Maven 方式：

    cd backend
    mvn verify
    java -jar target/codeatlas-backend-0.1.0-SNAPSHOT.jar

集成测试真正启动 Spring Web 应用，使用随机端口及 target/integration-snapshots，不占用开发中的 8087 服务。

前端统计与筛选测试使用 Node.js 自带测试运行器：在项目根目录运行 node --test scripts/trace-model.test.mjs。Node.js 只用于这项测试，启动应用不需要 Node.js。

## 第一次体验

保留默认路径 ../samples/shop，点击“分析仓库”，选择 create(long, int) 入口，再点击调用关系查看源码高亮。文件下拉框可以打开 StockMapper.xml。

Shop 是手写的源码样例，不是可运行的电商应用。0.5.0 在 StockMapper.decrease 的调用中增加 SQL 声明及 XML 证据链接，可以直接跳转到 StockMapper.xml 第 3–6 行。调用关系为：

    OrderController.create
      ├─ RESOLVED → OrderService.place（接口声明）
      └─ INFERRED → DefaultOrderService.place（实现候选）
                      └─ RESOLVED → StockMapper.decrease

| 状态 | 含义 |
| --- | --- |
| RESOLVED | 定位到 Java 声明，不保证运行时分派目标 |
| INFERRED | 根据当前支持的注入规则推断出的实现候选 |
| AMBIGUOUS | 多个候选，保留歧义 |
| UNRESOLVED | 未找到项目内声明，保留调用表达式、位置和原因 |

方法 ID 包含文件路径与参数签名，区分重载。内容快照不可变，原文件修改后旧引用仍然有效。快照 ID 包含分析器版本、Java 运行时版本、源目录身份、源码内容和依赖文件名/内容 SHA-256，不等于 Git commit SHA。补齐依赖后，原先无法解析的参数签名可能变化；跨快照比较应按文件、行列和调用表达式对齐。

## 异步分析任务

点击“分析仓库”后立即提交任务，无需保持一次长时间 HTTP 请求。页面显示排队、路径检查、源码扫描、依赖加载、代码解析和快照保存等阶段；阶段不代表百分比。当前查看的任务每 900ms 查询一次，终态或读取失败后停止轮询。成功后自动打开快照，失败时显示错误并提供重试。

地址参数 ?task=<任务ID> 支持刷新后恢复；切换到历史快照不会停止后台工作，也不会被旧任务的迟到响应覆盖。可点击“刷新任务”，从最近 100 条记录中选择“查看进度”或“打开快照”。更早的记录可以通过分页 API 读取。提交任务时保存路径参数，源码与依赖在任务实际执行时才冻结；排队期间修改输入文件会影响最终分析内容。

任务状态为 QUEUED、RUNNING、SUCCEEDED、FAILED。一个本地 worker 执行，最多 8 个等待任务；活动任务中规范化路径与依赖列表相同的请求复用任务 ID。队列满返回 HTTP 429 / QUEUE_FULL。失败重试创建新任务并记录 retryOf；同输入已有活动任务时复用活动任务。相同内容仍复用固定快照。

记录原子写入数据目录 tasks/<任务ID>.json；同一任务目录只允许一个服务持有写锁。服务重启保留已完成任务，将未完成记录标记为失败，不自动重新执行，可以手动重试。任务最多保存 1000 条，损坏记录保留诊断且占用限额。任务面板可归档旧记录（或调用 `POST /api/v1/repositories/tasks/archive`，参数 `keepRecent` 默认 100、范围 0–1000）：最近的终态任务保留，其余已完成/失败记录和不可读记录文件移入 `tasks/archive/<时间戳>/`，进行中的任务不会被归档；归档后记录数下降即可继续提交。归档记录不再出现在列表与查询接口中、不能重试，重启也不会加载 `tasks/archive/` 子目录；需要恢复时在服务停止后把文件移回 `tasks/` 再启动。快照不会随任务归档而删除，归档没有自动清理或超期删除策略。

本版适用于单机本地工作台，不提供分布式队列、取消任务、自动重试或进程级解析隔离。原 POST /api/v1/repositories/analyze 兼容保留；分析器占用时返回 HTTP 429 / ANALYZER_BUSY。异步 API：

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| POST | /api/v1/repositories/tasks | 接收 sourcePath、dependencyPaths，HTTP 202 返回任务记录 |
| GET | /api/v1/repositories/tasks?offset=0&limit=20 | 分页查询，limit 为 1–100 |
| GET | /api/v1/repositories/tasks/<id> | 查询状态、阶段、snapshotId 或错误 |
| POST | /api/v1/repositories/tasks/<id>/retry | 重试失败任务，HTTP 202 返回新任务或已有活动任务 |
| POST | /api/v1/repositories/tasks/archive | 归档旧任务记录；JSON `{"keepRecent":100}`（可选，0–1000），移入 `tasks/archive/` 可恢复目录 |

非法参数返回 400，不存在的任务返回 404，任务存储不可用返回 503。任务接受后发生的源码/依赖错误记录在 FAILED 任务中。终态任务不能重试时返回 429 / TASK_NOT_FAILED。

验收见 [0.8.0 验证报告](docs/validation-0.8.0-2026-12-09.md)。

## 快照历史与恢复

页面的“快照历史”按每页 10 项展示仓库名、快照 ID、分析器版本、文件数、依赖数量及已有的分析时间和来源路径。点击记录直接加载其图谱和固定源码，无需重新分析；即使原源码或依赖已改变、删除，已有快照仍可打开。来源路径仅用于展示，打开历史不会读取该路径，也不会自动修改新分析表单。

选中的快照 ID 保存在地址参数 ?snapshot=... 中。刷新、浏览器前进和后退会恢复对应快照；回到不含该参数的地址时清空工作台。恢复范围是快照，方法选择、搜索词和追踪深度不持久保存。书签只在保存了对应快照的服务上有效。加载不存在、损坏或非法 ID 时，页面清除旧内容并提供错误提示，可从历史列表重新选择。

新快照在数据目录的 history/<snapshotId>.json 单独保存首次分析完成时间（UTC）和规范化来源路径，不修改图谱 JSON 或参与快照 ID 计算。重复分析相同输入复用原记录，不更新首次时间。旧快照没有可靠时间、来源时明确显示“未知”，不采用文件修改时间推算，不按同名仓库合并；可用完整快照 ID 区分。

列表按已知时间倒序，未知时间排在最后，同一时间按快照 ID 排序。损坏的元数据回退为未知并给出诊断；损坏、缺失的快照不妨碍其他记录使用，残留元数据不会成为可打开记录。读取历史不重写快照。当前每次列表请求会扫描并读取本机快照，用于校验记录；适用于本地原型，尚未提供数据库索引、大规模历史性能保证或删除功能。

历史列表中的快照可单独归档（或调用 `POST /api/v1/repositories/snapshots/<快照ID>/archive`）：快照 JSON 与历史元数据分别移入数据目录 `archive/<时间戳>/snapshot/` 与 `history/` 子目录，归档后该快照不再出现在历史中，打开、图谱和比较接口返回 404，引用它的已完成任务记录仍保留但打开其快照将失败。归档在分析锁内执行，不会与新快照写入竞态；损坏快照也可归档清理，响应以 `snapshotReadable: false` 标明。恢复方式是停服务后把两个文件分别移回数据根目录与 `history/` 再启动；页面归档有二次确认，归档没有自动清理或永久删除策略。

接口兼容验收运行 node scripts/verify-history.mjs。页面验收 scripts/verify-history-ui.cjs 需在 18087 的隔离服务运行，并设置 CODEATLAS_HISTORY_TEST_DATA 为该服务的 backend/target/validation-070-* 数据目录；脚本创建自有临时样例及损坏快照测试，拒绝在 8087 正式服务运行。Playwright / Edge 准备与原页面脚本相同。测试产物位于被 Git 忽略的 target 目录。

## 快照比较

在“快照比较”面板选择基准和目标快照后，只读取已有固定快照，不重新分析原目录；原文件被修改或删除后，旧/新源码证据仍来自快照内部保存的内容。文件按相对路径和内容比较，列出新增、删除和已修改文件（带行数与内容 SHA-256 指纹），可在页面查看基准或目标源码（沿用源码接口每次最多 500 行）。

符号变化使用稳定匹配键，不直接比较包含文件路径的快照内符号 ID 或行号：类型使用全限定名，方法使用“归属类型全限定名 + 签名文本”。方法正文未变化、仅因上方代码增删而行号移动时，计为未变化。无法可靠匹配的情况不猜测：同键重复声明、签名缺失或符号范围不可读的项列入“不确定项”；重命名、签名变化或参数类型写法变化（如 `String` 与 `java.lang.String`）显示为删除加新增，不自动配对。

对新增、删除和已变更的方法，分别在旧、新图谱中按所选深度（默认 4 层，范围 0–8）查询反向调用者和 HTTP 入口候选，保留既有解析状态、原因代码与歧义标签；未发现入口不代表没有影响，也不构成运行时影响保证。每方法影响计算上限 200 项，超限明确标记而不是静默省略。

可比性单独提示：分析器版本不同时 `comparable` 为 false，方法匹配可能不可靠；依赖集合（名称与 SHA-256）、仓库名和来源路径的差异以诊断列出，文件级结果仍会返回。同快照与自身比较时所有变化为空；快照不存在返回 404，损坏返回 422（`SNAPSHOT_UNREADABLE`），非法 ID 或深度返回 400。页面将基准与目标保存在 `compareBase`、`compareTarget` 参数中，刷新和浏览器前进/后退可恢复，迟到的旧响应不覆盖当前选择；比较不会提交分析任务。

接口：`GET /api/v1/repositories/compare?base=<快照ID>&target=<快照ID>&depth=4`，返回基准/目标（时间、来源与依赖）、可比性、诊断、文件与符号汇总和逐项变化（含旧/新影响候选）及不确定项。验收见 [0.9.0 验证报告](docs/validation-0.9.0-2026-12-12.md)；页面验收脚本为 `node --preserve-symlinks scripts/verify-compare-ui.cjs`，需在 18087 隔离服务运行并设置 `CODEATLAS_COMPARE_TEST_DATA` 为其 `backend/target/validation-090-*` 数据目录。

## 本地依赖分析

在“本地依赖 JAR（可选）”中每行填写一个本地文件路径。默认只允许项目 dependencies 目录下的文件；路径相对于后端启动目录。留空保持源码/JDK 分析。分析结果显示每个 JAR 的文件名、SHA-256、类数，外部调用显示声明签名和依赖来源。

可直接体验依赖示例：

    .\scripts\prepare-demo.ps1

将源码路径设为 ../samples/dependency-demo，依赖路径填 ../dependencies/demo/fixture-library.jar，再点击分析。Library.hello() 将由 SYMBOL_NOT_FOUND 变为 EXTERNAL_DECLARATION。此时能确认外部声明，但依赖源码不在快照中，所以仍不提供项目内目标跳转，状态仍为 UNRESOLVED。

应用只读取调用者显式提供的本地 JAR，不自动执行 Maven/Gradle，也不下载依赖。支持普通 JAR 和启用 Multi-Release 的 JAR（选取不超过 Java 21 的最高版本）。源码优先于同名依赖类型并给出诊断；重复类型/版本冲突拒绝整次分析，不静默选择一个版本。相同路径去重，输入顺序不影响快照。

JAR 在分析时冻结并计算内容哈希，只读取元数据，不加载或执行目标类。改变同路径 JAR 的内容会生成新快照；旧快照在原 JAR 删除后仍可读取。源码 JAR、无类 JAR、嵌套 fat JAR 和 Java 22+ 类不在支持范围。

依赖上限：64 个输入路径；单 JAR 64 MiB；压缩输入总计 256 MiB；class 展开总计 256 MiB；单 class 4 MiB；100,000 个归档条目；50,000 个类；Manifest 64 KiB。错误返回 HTTP 400 和 code、dependency、message。校验包含真实路径允许范围、结构边界、类名一致性、重复条目和大小写冲突，但不是完整 JVM 字节码验证器或进程隔离沙箱。

Petclinic 的依赖准备及复现实验见 [dependencies/README.md](dependencies/README.md)。

## 调用诊断与证据

调用面板支持按原因筛选。点击调用表达式或“调用位置”查看调用方源码；点击“目标源码”查看声明或实现候选。每条关系包含原因代码、解释、已识别的声明签名，以及调用起始行/列与结束行。

调用位置数与关系数不同：一次接口调用可能对应接口声明、实现候选或一条分派诊断。页面分别统计，不将关系数量当作准确率。

| 原因代码 | 含义 |
| --- | --- |
| JAVA_DECLARATION | 项目内 Java 声明已定位 |
| EXTERNAL_DECLARATION | 已识别声明，但目标源码不在当前快照 |
| SYMBOL_NOT_FOUND | 类型、变量或方法符号不可用；不能直接断定缺少哪个依赖 |
| AMBIGUOUS_OVERLOAD / DUPLICATE_DECLARATION | 重载选择有歧义，或快照存在同签名声明 |
| UNSUPPORTED_DECLARATION / UNSUPPORTED_SYNTAX / RESOLUTION_ERROR | 声明未被索引、语法暂不支持或解析器未完成分析 |
| SPRING_CANDIDATE / MULTIPLE_BEAN_CANDIDATES | 当前注入规则下的单个或多个实现候选 |
| NO_IMPLEMENTATION_CANDIDATE / UNSUPPORTED_IMPLEMENTATION | 未找到直接实现组件，或其实现方法尚未支持 |
| UNSUPPORTED_INJECTION | 注入规则不在支持范围内，保留声明，不猜测实现 |
| LEGACY_UNCLASSIFIED | 旧快照保留原说明；重新分析会生成带分类的新快照 |

支持字段 @Autowired / @Inject、单构造器或唯一标注构造器的直接参数赋值，以及非空字符串字面量 @Qualifier 和 @Primary 候选筛选。构造器参数限定符参与筛选；常量限定符、@Resource、条件/重复赋值和多个注入构造器会显式保留诊断。继承方法的 Java 声明定位与继承 Bean 的运行时实现选择是不同能力，后者尚未完整支持。

新增 ../samples/resolution 诊断样例，包含重载、继承、构造器限定符、外部声明、缺失依赖和歧义调用。样例故意包含不可编译的语句，仅供分析验证。

## Repository 数据操作解释

提供匹配版本的本地 Spring Data 依赖后，分析器沿 Repository 泛型继承链关联实体类型与主键类型。页面的“Repository / 实体”及调用关系中的数据操作区域展示标准 CRUD 类别、部分方法名查询条件、源码 @Query / @NativeQuery 原文，以及可点击的接口、实体、属性和注解证据。

使用 ../samples/repository-demo 和 Petclinic 的依赖集合可体验全部展示方式。支持直接属性（含继承字段/公开 getter）、AND、等值、字符串前缀/后缀/包含、大小比较、空值、布尔条件和单属性 IgnoreCase；Pageable / Sort 不作为绑定参数。属性、参数数量和类型无法核实时保留诊断。

数据操作状态与调用边的解析状态独立：DECLARED 表示源码中的查询声明，INFERRED 表示静态候选，UNSUPPORTED 表示当前无法解释。查询注解优先于方法名；查询常量或表达式不求值；发现命名查询或 orm.xml 时停止方法名推导。查询原文不执行，也不解析 SQL 或确认数据库表。泛型实体关联不代表已核实 JPA 映射。

当前只处理具有显式接口接收者的调用。自定义实现、默认方法、扩展片段、未绑定/冲突泛型、嵌套属性、Or、OrderBy、AllIgnoreCase 等保留不支持说明；具体类接收者和无接收者调用不增加数据操作信息。外部自定义声明缺少源码注解时不按名称猜测。代理实现、查询查找策略和运行时 SQL 仍未确认，原调用边的目标、状态和原因保持不变。

graph 新增 repositories，CALLS 边可包含 dataAccess；trace 只返回当前结果使用的 Repository 元数据。旧快照可继续读取，重新分析才会生成新语义。

## MyBatis Mapper / XML 关联

首版依据接口全名、XML namespace 和语句 id，将直接声明的唯一接口方法关联到快照中的 select / insert / update / delete。无需运行数据库或目标项目；本地接口可解析时无需额外 MyBatis JAR。没有匹配 XML 时，仅对已确认的命名空间或显式 MyBatis Mapper 注解给出缺失诊断，不凭接口短名猜测。

在 ../samples/shop 查看入口追踪，或者分析 ../samples/mybatis-demo，体验四种操作标签及动态 SQL、include、变量替换、数据库分支冲突和语句缺失说明。Mapper 信息保存在 CALLS 边新增的 mapperAccess 字段，graph 和 trace 都会返回；原有目标、解析状态和代理诊断不改变。

DECLARED 表示方法与 XML 声明对应，不保证已注册 Mapper 或实际执行该 SQL。SQL 声明保留 #{...} 占位符并解码 XML 转义；XML 原文另行保留。UNSUPPORTED 时不生成最终 SQL：动态子标签、include、${...}、databaseId、lang、CALLABLE、affectData、重载、继承接口、默认/静态方法及方法注解等均保留明确限制。重复 namespace/id 不选择赢家，证据列表列出所有候选位置。参数绑定、结果映射、SQL 语法、表关系及运行时插件未分析。

XML 使用 JDK 解析器核对结构，并独立保存原始声明范围。标准 MyBatis 外部 DOCTYPE 只接受声明，不下载 DTD；内部 DTD、实体声明和其他 DTD 被拒绝。单文件仍受快照大小限制，XML 层数最多 128、词法标签最多 50,000、单条原文预览最多 65,536 个 Java 字符、单次证据范围最多 500 行；超限/截断均标注。任一候选 Mapper XML 无效会使本轮 Mapper 索引不完整，停止确定关联，Java 分析仍可返回。

0.5.0 历史复现脚本 node scripts/verify-mybatis.mjs 检查样例与调用基线；当前版本使用下节的 verify-navigation.mjs。node --preserve-symlinks scripts/verify-mybatis-ui.cjs 继续验证入口追踪、SQL 展示和 XML 高亮。依赖与外部样例准备见 [dependencies/README.md](dependencies/README.md)。

## 符号搜索与反向调用导航

分析后，在符号搜索框输入方法名、类名或完整签名。搜索不区分大小写，可筛选方法或类型，分页保留重载签名。点击结果查看固定快照源码；方法结果的“谁调用它”向上追踪调用者，导航区可切换向下追踪及 1、2、4、8 层深度。例如在 shop 搜索 StockMapper.decrease，可以看到 DefaultOrderService.place 和 OrderController.create 的两步证据路径，以及原有推断标签和 Mapper SQL 声明。

构造器以与方法相同的方式出现在搜索结果中（名称如 `Work(long)`），可对其查询“谁调用它”以查看创建点；Record/Enum 的显式方法同样可搜索和反向追踪。反向查询仅沿已有 CALLS 目标查找，保留原方向、调用位置、解析状态、Repository / Mapper 元数据；不凭同名方法补边。每个已识别 HTTP 入口展示一条最短证据路径，列表表示静态影响候选，不代表所有路径或运行时影响。未知目标、未索引的外部方法及尚未支持的框架关系无法归入调用者；未发现入口不代表没有影响。重复符号和悬空边明确跳过并诊断。达到深度、200 节点或 500 边上限时返回截断标志及原因。

旧快照可直接搜索和反向查询，无需迁移；其原有解析能力和证据保持不变。0.6.0 验收运行 node scripts/verify-navigation.mjs 和 node --preserve-symlinks scripts/verify-navigation-ui.cjs；历史版本脚本保留原版本检查。

## 配置与限制

配置位于 backend/src/main/resources/application.yml：

- 只监听 127.0.0.1:8087。
- 允许目录为 ../samples，相对于启动工作目录。数据保存在 ./data。
- 上限：2,000 个匹配文件、单文件 1 MiB、总源码 50 MiB、20,000 个目录项。
- 读取 UTF-8 Java、XML、YAML、properties、SQL，忽略构建输出、测试目录及符号链接。
- 不执行被分析仓库的构建或应用。
- 源码每次最多返回 500 行；追踪深度最多 8，结果最多 200 节点 / 500 边。

FileSystemPathConverter 明确把配置字符串转换成本地 Path，修复 Web 资源路径转换误处理 ../samples 的启动错误。集成测试覆盖该问题。

构造器（含 `new X(...)`、`this(...)`/`super(...)` 调用）与 Record/Enum 类型、其中显式声明的方法和构造器会被索引；没有显式声明的隐式默认构造器、隐式 Record accessor 与规范构造器、紧凑构造器以及 Enum 常量体仍未建模，相关调用保留“项目内但未索引”的诊断边。当前不自动推导 Maven/Gradle 类路径；需要显式提供匹配版本的本地 JAR。反射、AOP、继承的 Bean 解析、@Bean 工厂、条件配置和组合注解未完整支持。除本页明确列出的 Mapper XML 关联外，其他配置文件暂只作为快照源码保存。

状态数量不是准确率。详见 [0.6.0 验证报告](docs/validation-0.6.0-2026-12-09.md)；[0.5.0 报告](docs/validation-0.5.0-2026-12-08.md)、[0.4.0 报告](docs/validation-0.4.0-2026-12-08.md)、[0.3.0 报告](docs/validation-0.3.0-2026-12-08.md)、[0.2.0 报告](docs/validation-0.2.0-2026-12-08.md)和[第一阶段报告](docs/validation-2026-12-08.md)保留历史结果。

本版快照管理与交付证据另见 [0.7.0 验证报告](docs/validation-0.7.0-2026-12-09.md)。

## REST 接口

前缀：/api/v1/repositories。查询参数应 URL 编码。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | /analyze | JSON：{"sourcePath":"../samples/shop","dependencyPaths":[]}；依赖字段可省略 |
| GET | /snapshots?offset=0&limit=20 | 快照历史；offset ≥ 0、limit 为 1–100；返回 total、snapshots、nextOffset、diagnostics |
| POST | /snapshots/<id>/archive | 归档单个快照及历史元数据到 `archive/` 可恢复目录；不存在返回 404，非法 ID 返回 400 |
| GET | /compare?base=<id>&target=<id>&depth=4 | 两快照比较；depth 为 0–8；返回变化汇总、逐项变化、旧/新影响候选与不确定项 |
| GET | /{snapshotId}/graph | 符号、边、诊断 |
| GET | /{snapshotId}/files | 文件列表及行数 |
| GET | /{snapshotId}/symbols?query=...&kind=ALL&offset=0&limit=30 | 搜索符号；kind 为 ALL/METHOD/TYPE，limit 为 1–100，query 为 1–200 字符；返回 total、symbols、nextOffset |
| GET | /{snapshotId}/callers?symbolKey=...&depth=4 | 反向调用者及入口证据；depth 为 0–8；返回 root、graph、entryPaths、truncated、limits |
| GET | /{snapshotId}/trace?symbolKey=...&depth=4 | 向外调用候选链 |
| GET | /{snapshotId}/source?filePath=...&startLine=1&endLine=20 | 固定快照源码 |

当前是本地同步原型，没有登录、多租户、持久任务队列和完整资源隔离，不能直接开放到公网。

## 建议阅读顺序

1. CodeAtlasApplication：启动。
2. AtlasProperties / FileSystemPathConverter：配置绑定。
3. RepositoryController：HTTP 请求。
4. SnapshotStore：目录范围、源码快照与存取。
5. JavaAnalyzer：AST、符号解析、调用边。
6. static/app.js：页面请求与源码高亮。
7. ApplicationIntegrationTest / SnapshotStoreTest：测试与边界条件。

## 协作约定

助手负责实现、测试、诊断、文档和 GitHub 交付，仅在账号授权或无法自行解决的阻塞时请求用户参与。每批修改通过验证后提交并推送，分别报告本地提交和远程推送结果。详见 [AGENTS.md](AGENTS.md)。
