# 第一阶段验证报告

验证日期：2026-12-08（Asia/Shanghai）。环境：Windows、JDK 21.0.13.1、Maven 3.9.9、Spring Boot 3.5.16、JavaParser 3.28.2。

## 自动化验证

通过 dev.ps1 -Task package 执行构建及验证，共 12 项测试通过，失败 0，错误 0。

- SnapshotStoreTest：9 项，覆盖方法重载、接口实现推断、多 Bean 歧义、字段 Qualifier、同名参数遮蔽、旧快照持久化与重新读取、越界路径和文件大小、解析失败诊断和资源保留、递归追踪终止。
- ApplicationIntegrationTest：3 项，使用真实 Spring Web 应用和随机端口，覆盖相对 Path 配置绑定、首页及静态资源、HTTP 索引和调用链、源码区间、SQL 文件、重复索引、非法路径/行号/追踪深度及未知快照。

之前的启动失败来自 YAML 字符串转 Path 时错误采用 Web 资源路径转换；用户补入 FileSystemPathConverter 后启动成功。本次将该修复纳入项目，并增加真实 Web 环境中的绑定回归测试，避免仅手动构造配置对象造成漏测。

## 真实样本检查

通过打包后的独立 8088 服务运行 verify-samples.ps1。每个符号的 API 源码内容均与原始文件的对应行逐字比较，每个已识别入口均请求 depth=4 追踪并检查入口存在。

| 样本 | 符号/已核对源码区间 | 已检查入口 | CALLS 边 | 已解析 | 推断 | 未解析 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Shop 手写样例 | 8 | 1 | 3 | 2 | 1 | 0 |
| Spring Petclinic | 111 | 17 | 248 | 74 | 0 | 174 |
| Spring REST 指南 complete | 4 | 1 | 3 | 0 | 0 | 3 |

合计核对 123 个源码区间、19 个入口追踪。Shop 另有 1 条 IMPLEMENTS 边，不计入 CALLS。原始统计见 [smoke-results.json](smoke-results.json)。

固定样本来源：

- spring-projects/spring-petclinic：1a87d2987d2cb7bd4247859db286b068cad1c40c。
- spring-guides/gs-rest-service：331517b6d0d187f470523a4386d3ad915cdd5408；只分析 complete 子目录。
- Shop：项目自带源码夹具，不具备运行或业务正确性保证。

以上是可用性和源码定位检查，不是人工标注调用图准确率或召回率。未验证动态分派、事务/并发业务结论及 AI 回答。未解析计数包括外部声明和不支持的情况，不直接等价于错误。

## 浏览器操作

在实际页面完成 Shop 分析、HTTP 入口定位、推断实现点击、方法源码高亮、XML 文件选择；确认 DefaultOrderService 的高亮为第 10～14 行，SQL 原文可见。已检查桌面 1440 像素和窄屏 390 像素布局，没有页面级横向溢出。图谱与源码面板内部允许横向滚动。

修复了缺失 favicon 的 404，并在新快照载入时清空旧源码面板，避免无有效节点时残留上一个仓库的代码。新版 Shop 页面控制台无错误。

![工作台截图](workbench.png)

## 已知缺口和下一阶段

1. 当前未加载目标依赖类路径，Petclinic 的 Spring 框架类型和继承仓库方法产生大量未解析调用。
2. REST 指南的 Record 类型仅保留源码并报告限制，尚未提取 Record 方法。
3. 当前调用边和 Bean 判断存在明确的静态分析边界，必须保持置信状态，不能补造确定调用。
4. UI 文件选择最多显示前 500 行；尚无完整文件分页。大图按层最多显示 100 个类，调用列表最多 100 条。
5. 尚无人工标注的 20 题答案集、AI 问答、向量检索、MCP、异步任务和公网访问防护。

下一批优先建立人工标注用例与符号/关键词检索；依赖类路径支持和构造器限定符解析应分别建测试后推进。

## 复现

从两个官方仓库检出上述提交，放入 samples/spring-petclinic 和 samples/gs-rest-service（均被 Git 忽略），启动本地服务后执行：

    .\verify-samples.ps1 -BaseUrl http://127.0.0.1:8087

重新导出报告：

    .\verify-samples.ps1 -OutputPath .\docs\smoke-results.json

开发验证用 8088 和 target/smoke-snapshots 隔离，用户 IDEA 的 8087 进程保持运行。
