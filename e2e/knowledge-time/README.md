# 核对制度适用日期和数量条件

使用 JDK 21，在仓库根目录运行以下命令。将路径换成需要验收的 Starter JAR。程序只执行该 JAR 中的日期解析器，不读取知识库，不连接数据库或模型。

```sh
java -Dfile.encoding=UTF-8 -cp ai-assistant-server/target/ai-assistant-spring-boot-starter-1.0.1.jar e2e/knowledge-time/CalendarCases.java e2e/knowledge-time/cases.tsv
```

使用 PowerShell 时可将 `-Dfile.encoding=UTF-8` 放在双引号中。程序在出现不符项时返回非零退出码，错误流只记录行号、组别和变体。比较多个构建时，使用同一份源码、TSV、JDK 和时钟，仅替换 JAR。

固定时刻为 UTC 2026-12-31 16:00，对应上海时间 2027-01-01 00:00。用例均为合成的中文回归样例，不能代替独立人工审核的保留集。每个变体不是独立用户样本。

| 分组 | 唯一短语 | 检查方式 |
| --- | ---: | --- |
| window | 153 | 句首、句中、句尾分别搭配无旧日期、显式旧日期、继承旧日期。必须先澄清，保留行程条件，改选 2025-07-01 后能正常解析。可选的第三列为仍需保留的文字。 |
| quantity | 115 | ISO 日期、中文完整日期与“昨天”三种前缀，检查日期、人数、金额、时长及其他条件未被拆散。 |
| topic | 54 | 每周排班、楼号、版本范围、文件名、带单位的小数等应按原文检索，不覆盖已有日期。 |

三组共 322 个短语、1,776 个组合检查。有效样例中有两个日期端点或表示时间窗口，程序只要求确认单一适用日。它不计算节假日公历日期，也不对多个制度版本做合并。服务层的检索次数、模型调用、复核和引文请另查 `KnowledgeDateAnswerAcceptanceTest` 和 `KnowledgeLifecycleHttpTest`。
