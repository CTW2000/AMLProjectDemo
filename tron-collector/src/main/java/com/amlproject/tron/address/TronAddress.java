package com.amlproject.tron.address;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

/**
 * TRON 地址的几种写法互相转换。
 *
 * <p>同一个地址有三种常见形式：
 * <ul>
 *   <li>Base58：T 开头的 34 位字符串，钱包和浏览器里看到的样子，例如 USDT 合约
 *       TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t</li>
 *   <li>十六进制（hex）：41 + 20 字节，共 42 个字符。节点 HTTP 接口默认返回这种，例如
 *       41a614f803b6fd780986a42c78ec9c7f77e6ded13c</li>
 *   <li>事件日志里的形式：去掉 41 的 20 字节（40 个字符），或者在 topics 里左侧补 0 到 32 字节（64 个字符）</li>
 * </ul>
 *
 * <p>Base58Check = Base58(21 字节地址 + 校验码)，校验码是对地址做两次 SHA-256 后取前 4 字节。
 * 抄错一个字符，校验就会失败，这就是钱包能识别「地址输错了」的原因。
 */
public final class TronAddress {

    /** TRON 主网地址的第一个字节。 */
    public static final byte PREFIX = 0x41;
    private static final HexFormat HEX = HexFormat.of();

    private TronAddress() {
    }

    /**
     * 十六进制地址 → Base58。接受 42 位（41 开头）或 40 位（不带 41，日志里的写法）。
     */
    public static String hexToBase58(String hex) {
        byte[] raw = parseHex(hex);
        byte[] addr21;
        if (raw.length == 20) {
            addr21 = new byte[21];
            addr21[0] = PREFIX;
            System.arraycopy(raw, 0, addr21, 1, 20);
        } else if (raw.length == 21 && raw[0] == PREFIX) {
            addr21 = raw;
        } else {
            throw new IllegalArgumentException("不是合法的 TRON 十六进制地址: " + hex);
        }
        byte[] checksum = Arrays.copyOf(doubleSha256(addr21), 4);
        byte[] full = new byte[25];
        System.arraycopy(addr21, 0, full, 0, 21);
        System.arraycopy(checksum, 0, full, 21, 4);
        return Base58.encode(full);
    }

    /** Base58 地址 → 41 开头的十六进制（小写）。校验码不对会抛异常。 */
    public static String base58ToHex(String base58) {
        byte[] full = Base58.decode(base58);
        if (full.length != 25 || full[0] != PREFIX) {
            throw new IllegalArgumentException("不是合法的 TRON 地址: " + base58);
        }
        byte[] addr21 = Arrays.copyOf(full, 21);
        byte[] expected = Arrays.copyOf(doubleSha256(addr21), 4);
        byte[] actual = Arrays.copyOfRange(full, 21, 25);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new IllegalArgumentException("地址校验码不对（可能抄错了字符）: " + base58);
        }
        return HEX.formatHex(addr21);
    }

    /** 判断是不是合法的 Base58 TRON 地址。 */
    public static boolean isValidBase58(String base58) {
        try {
            base58ToHex(base58);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 事件日志 topic（32 字节，64 个十六进制字符，地址在最后 20 字节）→ Base58。
     * 例如 TRC20 Transfer 事件的 topics[1] 是付款人，topics[2] 是收款人。
     * 前 12 字节必须全是 0，否则说明这个 topic 不是地址。
     */
    public static String fromTopic(String topic) {
        String t = strip0x(topic);
        if (t.length() != 64) {
            throw new IllegalArgumentException("topic 应为 64 个十六进制字符，实际 " + t.length() + ": " + topic);
        }
        for (int i = 0; i < 24; i++) {
            if (t.charAt(i) != '0') {
                throw new IllegalArgumentException("topic 前 12 字节不全为 0，不是地址: " + topic);
            }
        }
        return hexToBase58(t.substring(24));
    }

    private static byte[] parseHex(String hex) {
        if (hex == null) {
            throw new IllegalArgumentException("地址为空");
        }
        String h = strip0x(hex);
        try {
            return HEX.parseHex(h.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不是合法的十六进制: " + hex, e);
        }
    }

    private static String strip0x(String s) {
        return (s.startsWith("0x") || s.startsWith("0X")) ? s.substring(2) : s;
    }

    private static byte[] doubleSha256(byte[] data) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] first = sha.digest(data);
            sha.reset();
            return sha.digest(first);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 不支持 SHA-256", e);
        }
    }
}
