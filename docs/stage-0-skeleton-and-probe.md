# 阶段 0：工程骨架与节点连通

> 这一阶段的目标：搭好 Java 工程，定义「取块接口」，接上 TronGrid，并用一个 `probe`（体检）命令证明
> 「能连上、接口都能用、数据长得和预期一样」。**不解析转账、不写数据库**，那是阶段 1 和 2 的事。

## 1. 先看结论：这一阶段交付了什么

- 一个能编译、能打包成单个 jar 的 Maven 工程 `tron-collector/`
- 取块接口 `TronNodeClient`，以及它的 HTTP 实现 `HttpTronNodeClient`（TronGrid 和自建节点通用）
- 地址工具 `TronAddress`：`41…` 十六进制、`T…` Base58、事件日志里的写法三者互转
- `probe` 命令：6 项检查，最后告诉你「全部通过」还是哪项没过
- 「块 + 回执」核对：回执和交易必须一一对应，对不上就报「数据不完整」让调用方重试，绝不当成空块
- 58 个单元测试（不联网），覆盖地址转换、配置覆盖、JSON 解析、重试与限流冷却、数据不完整的识别、体检的判断逻辑

## 2. 代码结构

```
tron-collector/
├── pom.xml                         Maven 项目描述：Java 版本、依赖、打包方式
├── config/local.properties.example 本地配置模板（复制成 local.properties 再填 Key）
└── src/main/java/com/amlproject/tron/
    ├── App.java                    命令行入口，解析参数，分发到具体命令
    ├── config/AppConfig.java       读配置：默认值 → 本地文件 → 环境变量，后者覆盖前者
    ├── node/
    │   ├── TronNodeClient.java     ★ 取块接口：上层只认识它
    │   ├── BlockWithReceipts.java    块 + 回执，核对一致后才放行
    │   ├── IncompleteDataException   「数据暂时不完整，稍后重试」，和真正的错误分开
    │   ├── HttpTronNodeClient.java   它的 HTTP 实现：限速、超时、重试都在这里
    │   ├── HttpJsonParser.java       把节点返回的 JSON 转成下面的数据模型
    │   ├── NodeClientFactory.java    按配置 node.type 决定用哪个实现
    │   ├── RateLimiter.java          限速器：每秒不超过 N 个请求
    │   └── model/                    数据模型：Block、Transaction、TransactionInfo
    ├── address/TronAddress.java    地址格式转换 + Base58Check 校验
    └── probe/ProbeCommand.java     体检命令
```

## 3. 必须懂的几个概念

### 3.1 Maven 是什么

Java 项目的「构建管家」。`pom.xml` 里写清楚用哪个 Java 版本、依赖哪些第三方库（版本号写死），
Maven 负责下载依赖、编译、跑测试、打包。常用的三条命令：

| 命令 | 做什么 |
|---|---|
| `mvn test` | 编译并运行 `src/test` 下的全部单元测试 |
| `mvn package` | 在 test 基础上再打包，生成 `target/tron-collector.jar` |
| `mvn -q package` | 同上，但少打印日志 |

依赖第一次会下载到你电脑的 `~/.m2/repository`，之后复用。`target/` 是编译产物，可以随时删掉重来，
所以它在 `.gitignore` 里不提交。

我们用的依赖只有 4 个：Jackson（解析 JSON）、SLF4J + Logback（打印日志）、JUnit 5（单元测试）。
发 HTTP 请求用的是 JDK 自带的 `HttpClient`，不需要额外的库。依赖越少，出问题的地方越少。

### 3.2 接口和实现：为什么切换节点只改配置

`TronNodeClient` 是一个 Java 接口，只规定了「能做什么」：

```java
long latestSolidifiedBlockNumber();                 // 最新固化块是几号
Optional<Block> getBlock(long number);              // 给我第 N 个块
List<Block> getBlocks(long start, long end);        // 一次给我一段块（最多 100 个）
List<TransactionInfo> getTransactionInfos(long n);  // 给我第 N 个块里所有交易的回执
```

`HttpTronNodeClient` 是「怎么做」：用 HTTP 调用 java-tron 的官方接口。TronGrid 和自建的 java-tron
节点提供的是**同一套** HTTP 接口，所以切换时：

```properties
# config/local.properties
node.http.full-node-url=http://<自建节点IP>:8090
node.http.solidity-node-url=http://<自建节点IP>:8091
```

改两行就行，代码一行不动。以后如果要换成更快的 gRPC，就新写一个 `GrpcTronNodeClient implements TronNodeClient`，
在 `NodeClientFactory` 里加一个分支，配置里写 `node.type=grpc`。解析、入库等上层代码只认接口，同样不用动。

> 为什么有两个地址？自建 java-tron 节点把 `/wallet/*` 接口放在 8090 端口、`/walletsolidity/*` 放在 8091 端口；
> TronGrid 把两者放在同一个域名下，所以默认配置里两个地址一样。

### 3.3 固化块，以及 /wallet 和 /walletsolidity 的区别

TRON 大约每 3 秒出一个块。刚出的块还可能在短暂分叉时被撤销（链重组）；被足够多的超级代表确认后，
块就「固化」了，不会再变，通常落后链头约 19 个块（1 分钟左右）。

- `/wallet/…` 接口：返回最新数据，包括还没固化的块
- `/walletsolidity/…` 接口：只返回固化数据

方案里定的原则是「主表只收固化块，换来完全不用处理链重组」。代码里取块、取回执**全部走
`/walletsolidity/`**，从取数这一步就保证了这一点。`/wallet/getnowblock` 只在体检里用来显示「固化落后多少」。

**有的服务商只提供 `/wallet/…`（比如 ZAN）怎么办？** 配置里有一个开关 `node.http.finality`：

| 取值 | 取数据走哪组接口 | 怎么保证只拿到「定下来」的块 |
|---|---|---|
| `solidity`（默认） | `/walletsolidity/…` | 节点自己只返回已固化的块 |
| `confirmations` | `/wallet/…` | 程序自己算：只认比链头落后至少 `node.http.confirmations`（默认 20）个块的块，更新的块一律当作「还没到」 |

两种模式对上层代码表现完全一样：太新的块取不到（`getBlock` 返回空、取回执抛「数据还没到」），过一会儿再取就有了。
确认数不允许设得小于 19，因为 TRON 一个块要被后面约 19 个块确认才会固化。

### 3.4 交易本体 vs 回执

| | 交易本体（Transaction） | 回执（TransactionInfo） |
|---|---|---|
| 从哪个接口来 | getblockbynum / getblockbylimitnext | gettransactioninfobyblocknum |
| 里面有什么 | 谁发起、什么操作类型、参数（TRX 转账的收款人和金额在这里） | 执行结果、手续费、**事件日志**、**内部交易** |
| AML 关心什么 | TRX 转账、TRC10 转账、激活、资源代理 | USDT 等 TRC20 转账（只在日志里）、合约转出的 TRX（内部交易） |

**USDT 转账的收款人和金额必须从回执的日志里读。**只看交易本体会漏掉：批量转账合约、归集合约、DEX 兑换
在一笔交易里会产生多条 Transfer 事件，交易参数只能看到最外层那一次调用。

所以每个块我们都要取**两次**：一次取块（交易本体），一次取回执。

### 3.5 地址的三种写法

| 写法 | 例子（USDT 合约） | 在哪里出现 |
|---|---|---|
| Base58 | `TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t` | 钱包、Tronscan、厂商报告 |
| 十六进制 | `41a614f803b6fd780986a42c78ec9c7f77e6ded13c` | 节点接口默认返回 |
| 日志里 | `a614f8…d13c`（去掉 41）或 topic 里左补 0 到 64 位 | 回执的事件日志 |

Base58Check = Base58(地址 21 字节 + 4 字节校验码)，校验码是地址两次 SHA-256 后的前 4 字节。抄错一个字符，
校验就过不了。单元测试里的期望值是用另一个独立实现（Python 的 `base58` 库）算出来的，不是拿我们自己的代码生成的，
否则测试等于自己验证自己。

### 3.6 限流、重试、指数退避

服务商按 Key 限制请求速度。TronGrid 官方文档没有写死数字，只说「以控制台为准」。2026-12-02 实测和控制台显示的是：

- TronGrid 按**点数（credits）**计费，不是按请求次数。不同接口每次扣的点数不同，取一整块回执的接口最贵
- 不带 Key：每秒 300 点，超了返回 429 并暂停 5 秒。一个 419 笔交易的块，取回执一次就超额，所以**必须带 Key**
- 你的免费 Key：**每天 3,000,000 点**

（第三方资料里「每天 10 万次、每秒 15 次、封禁 30 秒」的说法和实测不符，以实测为准。）我们的对策：

1. **先限速**：`RateLimiter` 保证每秒不超过 `node.http.max-requests-per-second`（默认 10，留余量）
2. **被限流就一起冷却**：遇到 429 或 403 时，**所有线程**一起暂停 30 秒（`node.http.rate-limit-cooldown-ms`；
   服务端在 `Retry-After` 头里说了等多久就照它的），而不是各自继续往封禁期里撞
3. **临时故障就退避重试**：遇到网络错误、500/502/503/504 时，等 1 秒、2 秒、4 秒……（最长 30 秒，再加一点随机抖动）后重试。
   以上重试合计最多 `node.http.max-attempts` 次
4. **不该重试的不重试**：400、404（路径不存在）、节点返回 `{"Error": …}`（参数错误）重试也不会好，直接报错

403 也重试，是因为 TronGrid 用 403 表示「限流封禁中」；但 403 也可能是 Key 填错了，所以日志里两种可能都会提示。
如果你看到连续几次「被限流，暂停 30 秒」，先检查 Key。

### 3.7 「没有数据」和「数据还没到」必须分开

这是这一阶段最重要的一条纪律，来自独立审查。回执接口对一个块返回空列表 `[]`，可能是：

- 这个块确实没有交易（空块），或者
- 服务商背后有多台节点，你这次请求落到了一台还没同步到这个块的节点上

如果把第二种当成第一种，整块的 USDT 转账就会**静默丢失**，要到对账时才可能发现。所以：

- 回执接口返回了奇怪的格式（不是数组），直接报错，不当成空
- `getBlockWithReceipts(n)` 拿块里的交易清单去对回执：数量相等、交易哈希一一对应才放行；对不上就抛
  `IncompleteDataException`（数据不完整），调用方等一会儿重试这个块
- 批量取块少给了、跳号了，同样抛 `IncompleteDataException`

以后入库只走 `getBlockWithReceipts` 这一个入口。

### 3.8 配置为什么分三层，密钥为什么不进 Git

```
jar 内置 application.properties  →  config/local.properties  →  环境变量 TRON_API_KEY
（默认值，提交到 Git，有人审查）    （你本机的，不提交）           （部署到服务器时用）
```

后面的覆盖前面的。Key 一旦提交到 GitHub，就算之后删掉，历史记录里也还在，只能作废重新申请。
`.gitignore` 里已经写了 `config/local.properties`，Git 会忽略它。

## 4. 额度够不够用：先算一笔账

每个块至少要 2 次请求（取块 + 取回执）。TRON 一天约 28,800 个块，到 2026-12-02 已有 88,506,437 个块（体检实测）。

额度是按点数算的。现在用的是 ZAN 免费版，2026-12-02 在 ZAN 控制台实测：**每次请求固定扣 30 点，和返回的数据大小无关**
（体检发了 16 次请求，控制台显示扣了 480 点）；免费额度每月 1.5 亿点，每秒最多 400 点（约 13 次请求）。

| 用途 | 每块要几次请求 | 每块扣多少点 | 一个月要多少点 |
|---|---|---|---|
| 实时追尾：取回执 | 1 | 30 | |
| 实时追尾：批量取块（攒 10 个块取 1 次） | 0.1 | 3 | |
| 实时追尾：查最新固化块号（约每 10 个块查 1 次） | 0.1 | 3 | |
| **追尾合计**（一天约 28,800 个块） | | **约 36** | **约 3,100 万** |
| **回填**（取回执 + 批量取块，不用查块号） | | **约 33** | 剩下约 1.19 亿点 → **约 360 万个块** |

也就是说，免费额度每个月除了追尾，还能补大约 360 万个块，相当于 **4 个月左右**的历史。按这个速度，
补完最近一年的数据大约要 3 个月。全量回填（近 9,000 万个块）仍然要等自建节点。阶段 3 会按这笔账设计追尾和回填的节奏，
并加一个「每日点数预算」，避免月初就把额度用完。

## 5. 在你的 Mac 上运行

### 5.1 准备（只做一次）

1. 确认装了 JDK 21 和 Maven。打开「终端」，输入：
   ```bash
   java -version    # 第一行应包含 "21"
   mvn -v           # 应显示 Apache Maven 3.9.x
   ```
   没装的话（需要先装 Homebrew：https://brew.sh ）：
   ```bash
   brew install openjdk@21 maven
   ```
2. 把代码放到 AMLProject 文件夹（用 Git 和 GitHub 仓库关联起来，以后每个阶段 `git pull` 就能拿到新代码）：
   ```bash
   cd <你的 AMLProject 路径>
   git init
   git remote add origin https://github.com/CTW2000/AMLProjectDemo.git
   git fetch origin
   git checkout claude/project-thread-qigz6w
   ```
   （没用 `git clone`，是因为 clone 要求目标文件夹完全为空，而 macOS 常会在文件夹里放一个隐藏的 `.DS_Store`。）
3. 填 API Key：
   ```bash
   cd tron-collector
   cp config/local.properties.example config/local.properties
   open -e config/local.properties     # 用文本编辑器打开，在 node.http.api-key= 后面粘贴你的 Key，保存
   ```

### 5.2 编译、测试、运行

```bash
mvn package                                   # 看到 BUILD SUCCESS 即可（58 个测试全部通过才会打包成功）
java -jar target/tron-collector.jar probe     # 体检
```

### 5.3 怎么看体检结果

| 检查项 | 期望看到 | 说明 |
|---|---|---|
| [1/6] 最新固化块号 | 一个 8 位数的块号，落后链头约 19 个块 | 落后太多（几百个）说明服务商节点有延迟 |
| [2/6] 取块 | 几百笔交易，合约类型里 TriggerSmartContract 最多 | 大部分是 USDT 转账。偶尔会提示「另一台后端节点上还没有，改取前 3 个块」，属正常 |
| [3/6] 回执 | 「回执和交易一一对应」打 ✓，还会抽一笔 USDT 转账 | **请打开它给的 Tronscan 链接，核对付款人、收款人、金额是否一致**，这是你亲手验证解析正确的第一步 |
| [4/6] 批量取块 | 3 个块，块号连续、父哈希对得上 | 证明批量接口可用，回填时能省请求 |
| [5/6] 内部交易 | 有，或 ⚠ 一条都没有 | ⚠ 表示服务商大概率没开启内部交易记录，是已知限制，不算失败；但如果显示「不能下结论」，说明请求失败了，那是 ✗ |
| [6/6] 老块 | 取到 2018 年的块 1,000,000 | 证明节点有完整历史；以后换自建节点时，这一项能发现误用了只存近期数据的 Lite 节点 |

最后一行是「结论：✓ 全部检查通过」或列出没通过的项。程序退出码：0 表示通过，1 表示有检查没过，2 表示参数或配置错误。

### 5.4 常见问题

- **一直重试，最后报 `UnresolvedAddressException`**：域名解析失败，检查网络。
- **报 403**：可能是 Key 没填或填错，也可能是请求太快被临时封禁。先确认 `config/local.properties` 里的 Key。
- **需要走代理才能访问外网**：运行时加 `-Djava.net.useSystemProxies=true`（用系统代理）或
  `-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=<端口>`，例如：
  `java -Djava.net.useSystemProxies=true -jar target/tron-collector.jar probe`

### 5.5 实测记录：TronGrid 免费 Key 的限制（2026-12-02）

在你的 Mac 上带 Key 实测，逐个接口单独请求、每次间隔 35 秒：

| 接口 | 结果 |
|---|---|
| getnowblock、getblockbynum | ✓ 正常（一个 480 笔交易的块约 0.5 MB） |
| getblockbylimitnext，一次 10 个块 | ✓ 正常（5.4 MB，4.8 秒） |
| gettransactioninfobyid（按单笔交易取回执） | ✓ 正常 |
| /v1/blocks/{块号}/events（TronGrid 自有的事件接口） | ✓ 正常，一次拿到整块 96 条事件 |
| **gettransactioninfobyblocknum（按块取全部回执）** | ✗ **一律 429**，连 2018 年的小块也一样；报错「超过频率上限 500，暂停 30 秒」，暂停期间这个 Key 的所有请求都被拒 |

结论：TronGrid 免费 Key 拿不到「按块的回执」，而 USDT 转账只在回执的事件日志里。所以第三方服务商要换成按次计费、支持这个接口的（见 `config/local.properties.example` 里的 Chainstack 示例），
或者为 TronGrid 单独写一套「批量取块 + 事件接口」的取数方式。这正是先做体检的意义：在写解析代码之前就发现了这条路走不通。

### 5.6 换成 ZAN 免费版

你决定先不花钱，用 ZAN 免费版。

1. 在 https://zan.top 注册，进入 Dashboard → Node Service → Chain RPC，打开自动建好的 "First Project"，
   在链列表里选 Tron、Mainnet，点 Endpoints URL 旁边的 Copy
2. 复制下来的地址末尾是 `/jsonrpc`，那是「以太坊风格接口」的入口，**要删掉**。`config/local.properties` 改成：

   ```properties
   node.http.api-key=
   node.http.full-node-url=https://api.zan.top/node/v1/tron/mainnet/你的Key
   node.http.solidity-node-url=https://api.zan.top/node/v1/tron/mainnet/你的Key
   ```
   第一行清空，免得把 TronGrid 的 Key 也发给 ZAN。粘贴时注意别把前缀粘两遍（我们第一次就是这样，返回 401「apiKey does not exist」）。
3. 跑体检

**2026-12-02 实测结果：6 项全部通过。**

| 检查项 | 结果 |
|---|---|
| `/walletsolidity/*` 接口 | ✓ 能用（ZAN 文档里没列，但实际支持），所以不需要切到「按确认数」模式 |
| 按块取回执 | ✓ 一个 508 笔交易的块，508 条回执一一对应，0.6 秒 |
| 内部交易 | ✓ 10 个块里有 203 条，说明 ZAN 的节点开了 `vm.saveInternalTx` |
| 完整历史 | ✓ 2018 年的块 1,000,000 能取到 |
| 计费 | 每次请求固定 30 点，见第 4 节 |

## 6. 单元测试测了什么

`mvn test` 跑的测试都不联网，几秒钟跑完：

| 测试类 | 测什么 |
|---|---|
| `TronAddressTest` | 7 组地址与独立实现的结果一致；topic 解码；抄错一个字符能被发现；各种非法输入会报错 |
| `AppConfigTest` | 默认值不含 Key；本地文件覆盖默认值；环境变量覆盖本地文件；配置写错时报错信息清楚 |
| `HttpJsonParserTest` | 区块、交易、回执、日志、内部交易的字段都读对；省略的默认值字段（如 0 号块没有 number）按 0 处理 |
| `HttpTronNodeClientTest` | 在本机起一个假节点：Key 放在请求头里；`describe()` 和配置打印不含 Key，地址只保留主机；被 403 后先冷却再重试；重试用尽报错；参数错误不重试；批量取块少块、跳号、重复、区间外都能识别；回执格式异常时报错 |
| `BlockWithReceiptsTest` | 回执按交易顺序配对；**非空块拿到空回执会被识别为「数据不完整」**；交易哈希对不上、重复、混入别的块都会报错 |
| `RateLimiterTest` | 限速真的生效（6 个请求在 20 QPS 下至少 250ms）；冷却期间所有线程都要等 |
| `ProbeCommandTest` | 用假节点测体检的判断：健康节点全部通过、金额和地址解码正确；没有内部交易只警告；**请求失败时不会误报成「服务商没开内部交易」**；没有历史数据时报错 |

测试里的 JSON 样例是按 java-tron 格式手写的（见 `src/test/resources/fixtures/README.md`）。阶段 1 会加入从
TronGrid 真实抓取的数据做解析测试。

## 7. 这一阶段我自己做的技术决定（请你知悉）

独立审查指出，有几处是我默认做的决定，应该让你知道：

| 决定 | 为什么 | 放弃的选项 |
|---|---|---|
| HTTP 接口 + JDK 自带 HttpClient | 服务商对 HTTP 支持最统一；不加额外依赖 | 官方 Java SDK trident：基于 gRPC，依赖多（gRPC、protobuf、加密库），自建节点就绪、需要 gRPC 时再引入 |
| 地址编码 Base58Check 自己写（约 100 行） | 逻辑固定且简单；已用独立的 Python 实现核对 7 组地址 | 为了它引入 trident 或 bitcoinj，依赖太重 |
| 交易参数暂时用 Jackson 的 `JsonNode` 存 | 阶段 0 只需要读合约类型 | 阶段 1 会改成强类型（TRX 转账、合约调用、资源代理等各一个类），这样以后的 gRPC 实现也能产出同样的对象，「换数据源只改配置」才对 gRPC 也成立 |
| 限速按进程计算 | 阶段 0 只有一个进程 | 阶段 3 多个进程同时跑时，要再加「每日请求预算」，避免一天的额度提前用光 |

审查的完整记录见 [reviews/stage-0-review.md](reviews/stage-0-review.md)。

## 8. 已知限制，以及下一阶段

- 内部交易大概率拿不到（以体检第 5 项的实际结果为准），等自建节点。
- `getnowblock` 会返回整个块（几百 KB），只为拿一个块号有点浪费；阶段 3 追尾时会改成「直接尝试取下一个块」，
  省掉这次请求。
- 下一阶段（阶段 1）：把块和回执解析成统一的转账记录（TRX、TRC10、TRC20、内部交易），并用真实数据 + Tronscan 抽样核对。
