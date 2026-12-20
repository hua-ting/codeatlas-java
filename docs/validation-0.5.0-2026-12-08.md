# CodeAtlas 0.5.0 验证记录

日期：2026-12-08。环境：Windows、JDK 21.0.13.1、Maven 3.9.9。分析器版本 0.5.0；Maven 工件继续使用 0.1.0-SNAPSHOT 命名。

## 自动验证

- Maven verify：77 项 Java 测试，0 失败、0 错误、0 跳过。其中 HTTP 集成 7 项、调用解析 16 项、依赖分析 12 项、Mapper 语义 19 项、Repository 语义 14 项、快照 9 项。
- Node：3 项调用位置统计与筛选测试通过。
- 新增 Mapper 测试覆盖四种操作标签、多行声明/CRLF/CDATA/转义/注释、标准外部 DOCTYPE、动态标签、include、变量替换、databaseId、lang、CALLABLE、affectData、重复 id、缺失语句、错误 namespace、重载、继承、默认方法、SQL 注解、具体类接收者及同名假注解。
- 边界验证包含损坏 XML、内部实体和未知外部 DTD、命名空间 XML、深度限制、长预览/长证据范围、旧 JSON 及源文件删除后的固定快照。解析不执行 SQL，也不读取外部 DTD 或实体资源。
- 最终构建在独立 18087 服务与独立快照目录验收，启动复制后的 JAR，不占用 Maven 构建产物。
- 无界面 Edge 通过三组页面验收：MyBatis 新功能、Repository 回归、依赖分析回归；无 pageerror。MyBatis 覆盖 Shop 入口追踪、XML 第 3–6 行高亮、原因筛选、四种操作标签、动态 XML 作为文本显示、重复声明的两个证据、390px 布局与仓库切换清理。
- 截图保存在 backend/target/validation-0.5.0，不提交生成图片。
- 8087 已切换为同一验收构建；HTTP 确认版本 0.5.0、Shop 的唯一 Mapper 关联及 XML 第 3–6 行内容，并成功读取原有 0.4.0 Repository 快照。

## 样例与真实项目

| 样例 | CALLS 关系 | Mapper 关联位置 | 声明关联 | 不支持 | 原有 Repository 操作 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Shop | 4 | 1 | 1 | 0 | 0 |
| Resolution | 8 | 0 | 0 | 0 | 0 |
| gs-rest-service/complete | 3 | 0 | 0 | 0 | 0 |
| Petclinic | 258 | 0 | 0 | 0 | 15 |
| repository-demo | 9 | 0 | 0 | 0 | 5 |
| mybatis-demo | 9 | 9 | 4 | 5 | 0 |
| MyBatis JPetStore | 361 | 27 | 25 | 2 | 0 |

前五个样例与 0.4.0 固定报告比较，CALLS 数量、原因分布及 Repository 操作数量/类别一致。Petclinic 沿用 33 个匹配其 Spring Boot 4.2.0 BOM 的本地依赖，15 处 Repository 解释保持不变。

Shop 的入口追踪仍为 4 条调用关系；只在 StockMapper.decrease 的 Java 声明调用上附加 Mapper 信息，代理实现诊断仍保留。SQL 声明中 &gt; 解码为 >，完整 XML 原文和快照证据保留转义。

自有 mybatis-demo 展示 4 个直接语句；另外 5 处分别为动态条件、include、${...}、重复数据库分支和缺失语句，均不生成最终 SQL。重复语句列出所有 XML 证据。

真实样例来自 MyBatis 官方 jpetstore-6，固定提交 20055b5b15e353bd8c91551589266136069993c3，只读取源码，不执行目标构建，不提供额外 JAR。27 处 Mapper 调用中 25 处可关联直接声明；AccountMapper.insertProfile 和 updateProfile 因嵌套动态内容保留 UNSUPPORTED。没有把 361 条调用关系视为完整或准确的运行时调用链。

HTTP 核对 Shop 的 3 处、自有 MyBatis 示例的 19 处、JPetStore 的 57 处不同 Mapper 证据引用可读取；同时回归 Repository 证据。JPetStore 的 22 个已识别入口追踪返回有效结果。完整统计和调用元数据见 [mybatis-validation-0.5.0.json](mybatis-validation-0.5.0.json)；第三方 SQL/XML 正文仅保存在本机快照，不复制到报告。

## 实现边界

DECLARED 只表示显式接口方法与快照内 XML namespace/id 的声明关联。Mapper 注册、参数绑定、返回类型与 resultMap、SQL 语法、表关系、插件及实际运行行为未确认。方法名本身不决定 SQL 操作；操作类别来自 XML 标签。

仅支持直接声明、名称唯一、无方法体的接口方法和显式接口接收者。继承接口、重载、方法注解、默认/静态方法、重复资源/数据库分支不选择执行声明；具体类接收者或无接收者调用不补充此信息。原有 CALLS 目标、状态和原因不改变，新信息置于独立 mapperAccess 字段，旧 JSON 缺失此字段时读取为 null。

动态标签、include、变量替换及配置分支只展示 XML 原文与限制。不运行表达式，不拼接最终 SQL。标准 MyBatis 外部 DOCTYPE 仅保留声明且关闭获取；其他 DTD、内部声明和实体拒绝。每个 XML 最多 128 层、50,000 个词法标签，单条预览最多 65,536 个 Java 字符，证据范围最多 500 行。任一候选 Mapper XML 无效会让本轮索引标记为不完整，停止确定关联，避免从残缺输入选择语句。

## 复现

```powershell
.\dev.ps1 -Task package
node --test scripts/trace-model.test.mjs
$env:CODEATLAS_URL = 'http://127.0.0.1:8087'
node scripts/verify-mybatis.mjs
node --preserve-symlinks scripts/verify-mybatis-ui.cjs
node --preserve-symlinks scripts/verify-repository-ui.cjs
node --preserve-symlinks scripts/verify-ui.cjs
```

浏览器检查需要 Playwright 与本机 Edge；依赖和真实样例准备见 [dependencies/README.md](../dependencies/README.md)。0.3.0、0.4.0 的验证脚本和报告保留为历史基线，不覆盖历史结果。
