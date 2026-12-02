package com.amlproject.tron.address;

import java.math.BigInteger;
import java.util.Arrays;

/**
 * Base58 编码（比特币字母表）。去掉了 0、O、I、l 这些容易看错的字符，所以地址便于人工抄写核对。
 */
final class Base58 {

    private static final String ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private static final BigInteger BASE = BigInteger.valueOf(58);
    private static final int[] INDEXES = new int[128];

    static {
        Arrays.fill(INDEXES, -1);
        for (int i = 0; i < ALPHABET.length(); i++) {
            INDEXES[ALPHABET.charAt(i)] = i;
        }
    }

    private Base58() {
    }

    static String encode(byte[] input) {
        if (input.length == 0) {
            return "";
        }
        // 开头的每个 0x00 字节编码成一个 '1'
        int leadingZeros = 0;
        while (leadingZeros < input.length && input[leadingZeros] == 0) {
            leadingZeros++;
        }
        BigInteger value = new BigInteger(1, input);
        StringBuilder sb = new StringBuilder();
        while (value.signum() > 0) {
            BigInteger[] qr = value.divideAndRemainder(BASE);
            sb.append(ALPHABET.charAt(qr[1].intValue()));
            value = qr[0];
        }
        sb.append("1".repeat(leadingZeros));
        return sb.reverse().toString();
    }

    static byte[] decode(String input) {
        if (input.isEmpty()) {
            return new byte[0];
        }
        BigInteger value = BigInteger.ZERO;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            int digit = c < 128 ? INDEXES[c] : -1;
            if (digit < 0) {
                throw new IllegalArgumentException("非法的 Base58 字符 '" + c + "'，位置 " + i);
            }
            value = value.multiply(BASE).add(BigInteger.valueOf(digit));
        }
        byte[] magnitude = value.toByteArray();
        // BigInteger 可能在最前面多出一个符号位 0x00，去掉
        int stripSign = (magnitude.length > 1 && magnitude[0] == 0) ? 1 : 0;
        if (value.signum() == 0) {
            magnitude = new byte[0];
            stripSign = 0;
        }
        int leadingOnes = 0;
        while (leadingOnes < input.length() && input.charAt(leadingOnes) == '1') {
            leadingOnes++;
        }
        byte[] out = new byte[leadingOnes + magnitude.length - stripSign];
        System.arraycopy(magnitude, stripSign, out, leadingOnes, magnitude.length - stripSign);
        return out;
    }
}
