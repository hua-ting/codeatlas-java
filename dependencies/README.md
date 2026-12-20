# 本地分析依赖

该目录是默认允许的 JAR 根目录。二进制和含本机绝对路径的 classpath.json 被 Git 忽略；不提交下载缓存。

简单示例在项目根目录执行：

    .\scripts\prepare-demo.ps1

脚本使用本地 JDK 21，只编译自有 fixture 源码，禁用注解处理器。界面输入源码 ../samples/dependency-demo，JAR 输入 ../dependencies/demo/fixture-library.jar。

## Petclinic 复现

验证的 Petclinic 源码提交为 1a87d2987d2cb7bd4247859db286b068cad1c40c，放在 samples/spring-petclinic。其 POM 声明 Spring Boot 4.2.0；这里使用相同版本 BOM，自有 petclinic-pom.xml 选取源代码所用的编译 API 及传递依赖，不使用 CodeAtlas 自身的 Spring Boot 3.5.x 依赖代替。

    .\scripts\prepare-petclinic-dependencies.ps1

可用 -MavenRepository 参数指定 Maven 缓存。脚本只对本目录的依赖 POM 调用固定版本的 dependency:copy-dependencies，不执行目标仓库插件、构建、测试或 .mvn 扩展。准备阶段需要网络；CodeAtlas 的分析 API 始终只使用本地文件。该依赖集合不构成完整可运行的 Petclinic 类路径。

生成 dependencies/petclinic-4.2.0/classpath.json。要在界面体验，可将以下命令打印的路径整段复制到依赖输入框：

    Get-Content .\dependencies\petclinic-4.2.0\classpath.json -Raw | ConvertFrom-Json

源码路径填写 ../samples/spring-petclinic。依赖版本不可用时脚本报错，不自动替换旧版本。

服务启动后，从项目根目录验证：

    $env:CODEATLAS_URL = 'http://127.0.0.1:8087'
    node scripts/verify-navigation.mjs

当前脚本要求 shop、resolution、repository-demo、mybatis-demo、spring-petclinic、mybatis-jpetstore 及 gs-rest-service/complete 样例在本地；gs-rest-service 验证提交为 331517b6d0d187f470523a4386d3ad915cdd5408。结果写入 docs/navigation-validation-0.6.0.json，验证符号搜索、每个方法的反向查询、入口证据连续性和源码引用，并与 0.5.0 历史报告比较调用关系、Repository 和 Mapper 数量。重复运行会更新本版本报告时间。新增页面验收运行 node --preserve-symlinks scripts/verify-navigation-ui.cjs。

scripts/verify-dependencies.mjs、scripts/verify-repositories.mjs 和 scripts/verify-mybatis.mjs 分别是针对 0.3.0、0.4.0、0.5.0 的历史脚本，仅用于对应版本；保留固定版本检查及历史 JSON，避免覆盖旧证据。

界面验收脚本 scripts/verify-ui.cjs 需要 Playwright 和本机 Edge；可通过 NODE_PATH 指向已有包，运行 node --preserve-symlinks scripts/verify-ui.cjs。它校验依赖输入、来源显示、源码跳转、错误恢复、空依赖回归和窄屏布局。

0.4.0 页面验收另运行 node --preserve-symlinks scripts/verify-repository-ui.cjs，检查实体关联、CRUD、AND 条件、JPQL/SQL 原文、属性证据跳转、诊断筛选、窄屏布局和切换仓库后的状态清理。

## 0.8.0 异步任务复现

本版继续使用上述本地源码及依赖。新页面通过任务 API 分析，原同步 API 保留兼容；单个分析器忙碌时同步请求会返回 429，请等待任务结束或使用异步 API。

完整构建运行 .\dev.ps1 -Task package；前端模型测试运行 node --test scripts/trace-model.test.mjs。浏览器验收使用 18087 隔离服务，数据目录为 backend/target/validation-080-<时间>；CODEATLAS_URL 指向 http://127.0.0.1:18087，CODEATLAS_HISTORY_TEST_DATA 指向该数据目录。已有 Playwright 可通过 NODE_PATH 指定，WindowsApps 中的包使用 node --preserve-symlinks。

依次运行 scripts/verify-history-ui.cjs、scripts/verify-tasks-ui.cjs，以及原 verify-ui.cjs、verify-navigation-ui.cjs、verify-mybatis-ui.cjs、verify-repository-ui.cjs。任务脚本包含真实成功、失败与重试；通过浏览器响应控制测试长任务显示和迟到响应，不将模拟延迟当作真实解析性能指标。重启验收单独保存 task-restart-validation-0.8.0.json。所有服务数据和截图放在被 Git 忽略的 target 目录。

## MyBatis 真实样例

0.5.0 验收只读取 MyBatis 官方 jpetstore-6 的源码，不下载其依赖，也不执行构建。源码提交固定为 20055b5b15e353bd8c91551589266136069993c3，下载目录已被 Git 忽略：

```powershell
git clone https://github.com/mybatis/jpetstore-6.git samples/mybatis-jpetstore
git -C samples/mybatis-jpetstore checkout --detach 20055b5b15e353bd8c91551589266136069993c3
```

界面填写 ../samples/mybatis-jpetstore，依赖输入留空。界面脚本另运行 node --preserve-symlinks scripts/verify-mybatis-ui.cjs；原有两个页面脚本继续用于回归检查。结构化报告保存第三方调用及证据元数据，不复制其 SQL/XML 正文；完整原文可在本机固定快照查看。
