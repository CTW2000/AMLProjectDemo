package com.amlproject.tron.extract;

import java.nio.charset.StandardCharsets;

/**
 * 测试用的 Keccak-256（以太坊和 TRON 算事件签名用的那个，不是标准 SHA3-256：两者只差填充字节 0x01 和 0x06）。
 * 只给测试用来核对代码里写死的 topic0，不进主程序。用已知的 Transfer、Approval 签名核对过它本身（ContractEventsTest）。
 */
final class Keccak256 {

    private static final long[] RC = {
            0x0000000000000001L, 0x0000000000008082L, 0x800000000000808aL, 0x8000000080008000L,
            0x000000000000808bL, 0x0000000080000001L, 0x8000000080008081L, 0x8000000000008009L,
            0x000000000000008aL, 0x0000000000000088L, 0x0000000080008009L, 0x000000008000000aL,
            0x000000008000808bL, 0x800000000000008bL, 0x8000000000008089L, 0x8000000000008003L,
            0x8000000000008002L, 0x8000000000000080L, 0x000000000000800aL, 0x800000008000000aL,
            0x8000000080008081L, 0x8000000000008080L, 0x0000000080000001L, 0x8000000080008008L};
    private static final int[] ROT = {
            0, 1, 62, 28, 27, 36, 44, 6, 55, 20, 3, 10, 43, 25, 39, 41, 45, 15, 21, 8, 18, 2, 61, 56, 14};
    private static final int RATE = 136; // 1088 位

    private Keccak256() {
    }

    static String hex(String text) {
        byte[] in = text.getBytes(StandardCharsets.UTF_8);
        int padded = (in.length / RATE + 1) * RATE;
        byte[] msg = new byte[padded];
        System.arraycopy(in, 0, msg, 0, in.length);
        msg[in.length] ^= 0x01;
        msg[padded - 1] ^= (byte) 0x80;
        long[] a = new long[25];
        for (int off = 0; off < padded; off += RATE) {
            for (int i = 0; i < RATE / 8; i++) {
                a[i] ^= littleEndian(msg, off + i * 8);
            }
            permute(a);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            for (int b = 0; b < 8; b++) {
                sb.append(String.format("%02x", (a[i] >>> (8 * b)) & 0xff));
            }
        }
        return sb.toString();
    }

    private static long littleEndian(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[off + i] & 0xffL);
        }
        return v;
    }

    private static void permute(long[] a) {
        long[] c = new long[5];
        long[] b = new long[25];
        for (long rc : RC) {
            for (int x = 0; x < 5; x++) {
                c[x] = a[x] ^ a[x + 5] ^ a[x + 10] ^ a[x + 15] ^ a[x + 20];
            }
            for (int x = 0; x < 5; x++) {
                long d = c[(x + 4) % 5] ^ Long.rotateLeft(c[(x + 1) % 5], 1);
                for (int y = 0; y < 25; y += 5) {
                    a[y + x] ^= d;
                }
            }
            for (int x = 0; x < 5; x++) {
                for (int y = 0; y < 5; y++) {
                    int i = x + 5 * y;
                    b[y + 5 * ((2 * x + 3 * y) % 5)] = Long.rotateLeft(a[i], ROT[i]);
                }
            }
            for (int x = 0; x < 5; x++) {
                for (int y = 0; y < 25; y += 5) {
                    a[y + x] = b[y + x] ^ (~b[y + (x + 1) % 5] & b[y + (x + 2) % 5]);
                }
            }
            a[0] ^= rc;
        }
    }
}
