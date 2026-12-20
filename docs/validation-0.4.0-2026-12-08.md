# CodeAtlas 0.4.0 验证记录

日期：2026-12-08。环境：Windows、JDK 21.0.13.1、Maven 3.9.9。分析器版本 0.4.0；Maven 工件继续使用 0.1.0-SNAPSHOT 命名。

## 自动验证

- Maven verify：57 项 Java 测试，0 失败、0 错误、0 跳过。包括 6 项真实 Spring HTTP 集成测试、16 项调用解析、12 项依赖分析、14 项 Repository 语义、9 项快照测试。
- Node：3 项调用位置统计与筛选测试通过。
- Repository 测试覆盖多层/重排泛型、继承 CRUD、继承属性、Pageable 参数、查询注解优先、原生查询、查询常量、属性歧义/缺失、参数数量/类型、默认方法/扩展片段、假同名接口、原始类型、冲突泛型、命名查询配置、Transient、旧 JSON 和固定快照证据。
- 额外检查 CRUD 同名方法的不兼容返回类型、基本类型空值条件及无参数条件的 IgnoreCase，避免仅凭名称给出可解释结果。
- 最终构建通过无界面 Edge 的 Repository 页面及既有依赖页面验收：实体关联、CRUD、AND 条件、JPQL/SQL 原文、不支持诊断、属性源码高亮、筛选、错误恢复、仓库切换清理及 390px 窄屏布局；无 pageerror。
- 使用独立 18087 服务及独立快照目录验证最终构建，运行复制后的 JAR，避免 Windows 锁定 Maven 构建产物。截图保存在 target/validation-0.4.0，不提交生成图片。
- 8087 已切换到同一验收构建；HTTP 确认版本 0.4.0、示例包含 5 处数据操作，并成功读取原有 0.3.0 Petclinic 快照。

## 实际源码验证

Petclinic 固定提交：1a87d2987d2cb7bd4247859db286b068cad1c40c。gs-rest-service 固定提交：331517b6d0d187f470523a4386d3ad915cdd5408。

Petclinic 使用 33 个显式本地 JAR，对应其 Spring Boot 4.2.0 BOM 的编译 API 子集，包含 Spring Framework 7.1.0 和 Spring Data 4.2.0。没有执行目标项目构建，也没有以 CodeAtlas 自身依赖替代。

| 样例 | Repository 元数据 | 带数据操作的调用位置 | 符号源码范围 | 入口追踪 |
| --- | ---: | ---: | ---: | ---: |
| Shop | 0 | 0 | 8 | 1 |
| Resolution | 0 | 0 | 14 | 1 |
| gs-rest-service/complete | 0 | 0 | 4 | 1 |
| Petclinic | 3 | 15 | 111 | 17 |
| repository-demo | 2 | 5 | 10 | 1 |

Petclinic 的 3 个接口关联为 OwnerRepository → Owner / Integer、PetTypeRepository → PetType / Integer、VetRepository → Vet / Integer。15 处操作包含 12 处 CRUD、1 处方法名查询、2 处查询注解。方法名查询核对了从 Person 继承的 lastName 属性，并跳过 Pageable；查询注解保存原始 JPQL，操作类别保留 UNKNOWN。

repository-demo 的 2 条元数据包含未绑定泛型的基接口和已绑定实体的具体接口；5 处操作包含 1 CRUD、1 方法名查询、2 查询声明及 1 不支持嵌套属性的诊断。

HTTP 验收核对全部表中符号范围与入口追踪，以及 Petclinic 的 13 处、repository-demo 的 12 处不同语义证据引用，确认可从固定快照读取，并确认 trace 只携带结果使用的 Repository 元数据。

与 0.3.0 基线相比，Petclinic 原有 258 条 CALLS 关系及原因数量保持一致：164 EXTERNAL_DECLARATION、84 JAVA_DECLARATION、10 NO_IMPLEMENTATION_CANDIDATE。新增数据解释没有把动态代理补成确定实现；统计一致不等于准确率证明。

## 能力边界

这是静态声明及候选解释，未确认运行时代理、自定义实现、查询查找策略或 SQL。实体泛型绑定不代表已确认 JPA 持久化映射。只解释有显式接口接收者的调用；具体类和无接收者调用暂不补充。依赖不完整、泛型未绑定、来源有歧义时保留诊断。

方法名语法仅覆盖直接属性及部分操作符，不支持嵌套路径、Or、OrderBy、AllIgnoreCase；不求值注解常量或表达式，不解析查询语法、不建立数据表关联。检测到命名查询注解或 orm.xml 时保守停止名称推导。外部自定义方法没有源码时不推断查询注解。

## 复现与证据

在项目根目录执行：

```powershell
.\dev.ps1 -Task package
node --test scripts/trace-model.test.mjs
$env:CODEATLAS_URL = 'http://127.0.0.1:8087'
node scripts/verify-repositories.mjs
node --preserve-symlinks scripts/verify-repository-ui.cjs
node --preserve-symlinks scripts/verify-ui.cjs
```

浏览器脚本需要 Playwright 与本机 Edge；依赖及外部样例准备见 [dependencies/README.md](../dependencies/README.md)。结构化结果：[repository-validation-0.4.0.json](repository-validation-0.4.0.json)。历史基线保留在 [0.3.0 报告](validation-0.3.0-2026-12-08.md)及 dependency-comparison-0.3.0.json。
