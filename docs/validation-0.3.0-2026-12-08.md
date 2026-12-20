# CodeAtlas 0.3.0 验证记录

日期：2026-12-08。环境：Windows、JDK 21.0.13.1、Maven 3.9.9。分析器版本 0.3.0；后端 Maven 工件暂保留 0.1.0-SNAPSHOT 命名。

## 自动验证

- Maven verify：42 项 Java 测试，0 失败、0 错误；包含真正启动的 Spring Web HTTP 集成测试。
- Node：3 项调用位置统计、原因筛选和链式调用测试通过。
- 使用实际 JDK 编译出的 JAR 验证外部声明、泛型继承返回类型回到项目源码、静态初始化不执行、依赖替换/删除/存储重启、顺序不变性与路径去重。
- 验证重复类、越界/缺失路径、损坏/无类归档、路径穿越、截断 class、超出 Java 21 的字节码、内部类名不匹配、大小写碰撞、压缩文件/class 展开/Manifest 大小限制。
- 验证 Multi-Release 选择 Java 21 版本并忽略 22 层；未启用 Manifest 时只用基础版本；源码同名类优先；旧 JSON 缺少新字段仍可读取。
- 无界面 Edge 浏览器通过依赖分析、来源展示、源码跳转、错误后恢复、空类路径回归及 390px 布局检查，无 pageerror。截图位于 backend/target/validation-0.3.0，不提交生成文件。

验证先使用独立端口 18087 和 target 下的快照目录；默认服务使用 8087。

## 实际源码回归与对照

无依赖模式下，Shop、Resolution、gs-rest-service/complete、Petclinic 合计：

- 137 个符号源码范围、20 个入口追踪。
- 260 个调用位置、270 条 CALLS 关系。
- 每条调用的起始列和结束行有效，调用表达式可在固定快照中对应的源码范围找到。

Petclinic 固定提交：1a87d2987d2cb7bd4247859db286b068cad1c40c。
加载 33 个本地 JAR：使用该项目声明的 Spring Boot 4.2.0 BOM 选取编译 API 子集及传递依赖，其中 Spring Framework 7.1.0、Spring Data 4.2.0。没有执行 Petclinic 构建，没有使用 CodeAtlas 自身旧版本框架依赖替代。

| Petclinic 指标 | 不提供 JAR | 提供 33 个 JAR |
| --- | ---: | ---: |
| 源码符号 | 111 | 111 |
| 调用位置 | 248 | 248 |
| CALLS 关系 | 255 | 258 |
| JAVA_DECLARATION | 74 | 84 |
| EXTERNAL_DECLARATION | 39 | 164 |
| SYMBOL_NOT_FOUND | 135 | 0 |
| NO_IMPLEMENTATION_CANDIDATE | 7 | 10 |

按文件、起始行列、表达式对齐全部 248 个调用位置，135 个位置发生变化：125 个补出外部声明，10 个定位到项目声明。新增的 3 条关系是接口声明对应的“没有实现候选”诊断。输入 JAR 顺序反转仍获得相同快照 ID。加载依赖后的 111 个符号范围、17 个入口追踪和全部调用证据另行验证通过。

这不是 100% 准确率或完整调用链结论。加载后的 164 条外部声明仍没有项目内目标源码，10 条实现诊断仍未解决；二者继续保留 UNRESOLVED。Spring Data 动态代理、运行时分派、反射和 AOP 未被补成确定目标。

## 代表性声明复核

对照实际 JAR 的 javap 输出检查：

- OwnerController.java:79 的 result.hasErrors() → org.springframework.validation.Errors.hasErrors()，来源 spring-context-7.1.0.jar。
- OwnerController.java:84 的 this.owners.save(owner) → org.springframework.data.repository.CrudRepository.save(S)，来源 spring-data-commons-4.2.0.jar。
- OwnerController.java:133 的 paginated.getContent() → org.springframework.data.domain.Slice.getContent()，同样来自 spring-data-commons。
- OwnerController.java:134 的 model.addAttribute(...) → org.springframework.ui.Model.addAttribute(String, Object)，来源 spring-context。

10 个新出现的项目声明均记录了可跳转目标；包括项目分页方法、PetController 异常判断、CacheConfiguration 工厂方法以及 Repository 自有方法声明。接口声明仍附带实现候选缺失诊断，不当作实际代理实现。

完整依赖文件名/SHA-256/类数、快照 ID 和逐位置变化见 [机器可读报告](dependency-comparison-0.3.0.json)。复现入口见 [依赖说明](../dependencies/README.md)。

## 边界

只读取显式本地普通 JAR 或 Multi-Release JAR，不自动发现项目 classpath，不下载依赖，不读取依赖源码，不执行目标类。结构检查为元数据解析前的边界检查，不是完整 JVM 验证。资源限额、字节码版本、重复类型和失败不发布快照等行为见测试及 README。缺少依赖、解析器不支持的语法和运行时行为仍需诊断。
