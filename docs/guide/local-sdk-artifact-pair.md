# 本地 SDK 成品交接

同名、同版本的 Service JAR 和 Vue TGZ 不一定来自同一次构建。比如本地两个 `1.0.1` 的 JAR 中，只有新成品包含查库范围授权。交接时不要按文件名、版本号或收件机器当前的 `HEAD` 猜测。

## 从指定提交构建并生成记录

先按[快速开始](./quick-start)准备 JDK 21、Maven、Node.js 22，并用可信来源完成构建依赖缓存（包括已校验的 Spring Framework 回移补丁）。记录工具需要 Python 3.11+。它只用已准备好的 Maven/npm 缓存离线构建，不读取用户注册表配置、不调用模型，也没有发布或部署步骤。缺少缓存时先正常准备依赖再重试。

```bash
python scripts/sdk-artifact-pair.py build --source . --commit "<完整的 Git 提交 SHA>" --maven-cache "<本地 Maven 仓库目录>" --npm-cache "<npm 缓存目录>" --output "../sdk-local-pair"
```

工具在自有临时 Git 元数据中只读复用本地对象库，从指定提交导出并构建两件制品；工作区、`refs/replace` 与原仓库本机的归档属性不参与。不使用工作区未提交的修改，也不接受传入随意找来的旧 JAR 或 TGZ 生成记录。输出目录必须尚不存在，成功后其中包含 JAR、TGZ 和 `sdk-artifact-pair.json`。记录包含源提交、树、源归档及主要构建输入的 SHA-256，还有各制品的文件名、大小和 SHA-256。再次构建应使用这一次成品对应的新记录；本记录不保证不同机器的重建文件逐字节相同。

## 接收后核对

从交付人可信渠道确认**目标提交的完整 SHA**，不要从待验证清单里反抄它。把三件文件放在一个目录，并输入独立确认的提交：

```bash
python scripts/sdk-artifact-pair.py verify --manifest "../sdk-local-pair/sdk-artifact-pair.json" --expected-commit "<独立确认的完整 Git 提交 SHA>"
```

如果可信渠道也提供了清单自身的 SHA-256，在命令后加 `--manifest-sha256 "<独立确认的清单 SHA-256>"`。只换一件同名、同版本的成品会因摘要不符而失败；全套搬来旧清单和旧双包也不会通过新目标提交的检查。

这是**未签名的本地构建记录**，不是公共仓库的发布证明，也不证明来源不明的文件。如果同一个不可信方能替换成品、清单和你所依赖的校验资料，不要把通过结果当作生产批准或防伪签名。

工具自测：`python scripts/test_sdk_artifact_pair.py`。
