package com.amlproject.tron.node.model.contract;

import java.util.List;

/**
 * 修改账户权限（多签）。TRON 账户可以把「谁能签名」改成别的地址：owner 权限决定谁能改权限、转走一切，
 * active 权限决定谁能做日常操作。「改权限」骗局就是诱导受害者把 owner 改成骗子的地址，之后账户名义上还是受害者的，
 * 钱却只有骗子能动。
 *
 * <p>字段来自 java-tron 的 AccountPermissionUpdateContract：owner、witness（超级代表才有）、actives（可以有多个）。
 * 这里只结构化 owner 和 actives 的签名地址，完整参数原样保留在 rawParameter 里。
 *
 * @param ownerAddress 被修改权限的账户（也是这笔交易的发起方）
 * @param owner        新的 owner 权限；节点没给时为 null
 * @param actives      新的 active 权限，可以有多个
 * @param rawParameter 节点返回的原始参数（JSON 文本），入库时原样保存
 */
public record AccountPermissionUpdateContract(String ownerAddress, Permission owner, List<Permission> actives,
                                              String rawParameter) implements Contract {

    public AccountPermissionUpdateContract {
        actives = List.copyOf(actives);
    }

    @Override
    public String type() {
        return "AccountPermissionUpdateContract";
    }

    /**
     * 一组权限：凑够 threshold 权重的签名才能用。
     *
     * @param name      权限名，如 owner、active
     * @param threshold 门槛
     * @param keys      签名地址和各自的权重
     */
    public record Permission(String name, long threshold, List<Key> keys) {
        public Permission {
            keys = List.copyOf(keys);
        }
    }

    /**
     * @param address 能签名的地址（41 开头十六进制）
     * @param weight  这个地址签名算多少权重
     */
    public record Key(String address, long weight) {
    }
}
