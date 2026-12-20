# CodeAtlas 0.11.0 验证报告

本版补强解析边界：构造器被索引为符号，`new X(...)`、`this(...)`/`super(...)` 产生带解析状态的调用边，构造器体内的调用可追踪；Record/Enum 建立类型节点（`RECORD`/`ENUM`），其中显式声明的方法与构造器被索引。应用版本为 0.11.0，分析器版本由 0.6.0 升至 **0.7.0**：索引语义变化必须升版，因为快照 ID 摘要包含分析器版本，否则同一源码会命中旧图缓存而返回过期图。旧快照仍可直接读取、搜索与反向查询；同一源码以新分析器重新分析会得到新快照 ID，跨分析器版本比较会标记 `comparable=false`。

## 行为边界

- 只索引显式声明的构造器。没有显式构造器的隐式默认构造器、Record 隐式 accessor 与未显式声明的规范构造器、紧凑构造器（compact constructor）、Enum 常量体中的方法未建模；相关调用保留 `UNRESOLVED`/`UNSUPPORTED_DECLARATION` 诊断边（外部/JDK 声明为 `EXTERNAL_DECLARATION`），不合成目标。
- 构造器符号以 `METHOD` kind 与方法共用搜索、反向调用和比较匹配基建，名称为签名文本（例如 `Work(long)`）；`entryPoint` 恒为 false。创建表达式的文本证据为表达式原文（如 `new Work(1L)`）。
- Record 的规范构造器若被显式声明为普通构造器则被索引；仅有紧凑构造器时创建调用仍落入未索引诊断。Enum 的显式方法（含抽象方法声明）与显式构造器被索引，常量体内的重写方法不索引。
- 接口 `IMPLEMENTS` 边对 Record/Enum 声明的接口同样适用（与类一致，先解析接口全名再匹配快照内类型节点，失败保留诊断）。
- 既有边界不变：不执行目标代码、不自动推导构建类路径；反射、AOP、继承 Bean 解析、@Bean 工厂、条件配置、组合注解仍未完整支持。

## 自动化检查

- Java 21 / Maven verify（`dev.ps1 -Task package`，隔离 worktree `codeatlas-0.9.0`、分支 `feature/0.9.0-snapshot-diff`）：120 项测试通过，无失败或跳过。
- 构造器专项测试覆盖：显式构造器节点与名称、`new` 调用解析到构造器、`this(...)` 调用、构造器体内方法调用归因到构造器、隐式默认构造器为 `UNSUPPORTED_DECLARATION`、JDK 构造器为 `EXTERNAL_DECLARATION` 且来源 `JDK`、图上分析器版本为 0.7.0。
- Record/Enum 专项测试覆盖：`RECORD`/`ENUM` 类型节点、显式方法节点与解析边、隐式 accessor 与隐式规范构造器的 `UNSUPPORTED_DECLARATION`、作用域诊断 `RECORD_ENUM_SCOPE`；既有枚举显式方法用例由“未支持”更新为解析成功。
- 受索引变化影响的既有断言已按新语义更新并逐项核对：Shop 图节点数由 8 增至 10（两处显式构造器）、匿名类创建新增边且其体内调用不归因外层方法。
- Node 前端模型测试 3 项通过；`app.js` 语法检查通过（本版无前端逻辑改动）。

## 真实服务检查

在隔离服务（端口 18087，独立数据目录 `backend/target/validation-110-20261212-155717`）打包启动后经真实 HTTP 核对：Shop 分析结果 `analyzerVersion` 为 0.7.0、节点数 10 且包含 `OrderController(OrderService)`、`DefaultOrderService(StockMapper)` 两个构造器节点；临时 Record 夹具经同一服务分析后图谱包含 `RECORD` 类型节点，显式方法 `doubled()` 调用为已解析，隐式 accessor `x()` 与未显式声明的规范构造器 `new Point(2)` 为 `UNSUPPORTED_DECLARATION`。已解析的 `new` 创建边由自动化专项测试覆盖。验收后服务停止，未触碰 8087 与原始数据目录。

## 构建产物

- 打包 JAR SHA-256：`0004e07bf99408815064b35030d710ada694d349cbc09ed6c16572970981962a`（`backend/target/codeatlas-backend-0.1.0-SNAPSHOT.jar`，Maven 制品版本仍为 0.1.0-SNAPSHOT，提交前以 `Get-FileHash` 复核）。

## 已知边界（未实现）

- 紧凑构造器、Record 隐式成员、Enum 常量体方法仍未索引（见上“行为边界”）。
- 方法引用（`X::method`）、反射创建、AOP 代理目标仍无调用边或仅保留既有诊断。
- AI 问答、向量检索、MCP 仍未实现，需另行确定模型接入方案。
