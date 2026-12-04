# java-tron 官方 protobuf 定义（原样复制，不要手改）

- 来源：https://github.com/tronprotocol/java-tron 的 `protocol/src/main/protos/`
- 版本：tag `GreatVoyage-v4.8.2.4`（commit 4e8389f159d0782f1ebcd9dab2fd88388c0e6fe9），和服务器上节点的版本一致
- 许可证：LGPL-3.0，见同目录 LICENSE（原样保留）

为什么要和节点同一个版本：gRPC 传的是二进制，字段按编号认。我们的定义比节点旧时，节点新加的字段
到我们这边会变成「不认识的字段」被丢掉，而 HTTP 接口会把它们打印出来，两条路的数据就对不上了。
节点升级后，用 compare-sources 命令比一遍；有差异再从新 tag 整个目录重新复制。

构建时 protobuf-maven-plugin 用 protoc 把这些文件生成 Java 代码（org.tron.protos.*、org.tron.api.*），
生成的代码在 target/ 下，不进 Git。
