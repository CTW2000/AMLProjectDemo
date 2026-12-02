# 测试样例数据

## 手写的最小样例（本目录下的 *.json）

按 java-tron HTTP 接口的返回格式**手写**，只用于测试「JSON → 数据模型」的转换和 HTTP 重试逻辑，
金额、哈希都不是真实链上数据。

## 真实样例（real/）

用 `capture` 命令在 Mac 上从 ZAN 抓的真实主网交易，每种交易挑几笔（`--per-kind`），同时从 Tronscan 取同一笔交易的解析结果做对照。
`RealFixturesTest` 拿两边逐笔核对：类型、发起人、操作对象、成败、手续费，以及每一条转账的币种、付款人、收款人、金额。

每个块 4 个文件：

| 文件 | 内容 |
|---|---|
| `block-N.json` | 节点返回的块，**只保留被挑中的交易**，所以块内序号和链上不同 |
| `txinfos-N.json` | 这些交易的回执（节点原样返回） |
| `manifest-N.json` | 挑中的交易哈希、链上的块内序号、代表的种类 |
| `tronscan-N.json` | Tronscan `/api/transaction-info` 对同一笔交易的解析结果 |

`source.json` 记录样例来自哪个数据源，以及它的历史数据从哪个块开始完整（2026-12-02 用 `coverage` 命令实测）。
数据源缺内部交易的块，测试只核对其余部分，并确认我们没有凭空造出内部交易。

补样例：`java -jar target/tron-collector.jar capture --scan 200`。已经有样例的种类会跳过，只找还缺的。
样例里不含任何 API Key 或服务商地址。
