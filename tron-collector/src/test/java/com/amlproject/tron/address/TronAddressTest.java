package com.amlproject.tron.address;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TronAddressTest {

    /**
     * 期望值由独立实现算出（Python 的 base58 库 b58encode_check），不是用本类自己生成的，
     * 前两行还是公开可查的知名地址：USDT 合约、全零的「黑洞」地址。
     */
    @ParameterizedTest
    @CsvSource({
            "41a614f803b6fd780986a42c78ec9c7f77e6ded13c, TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
            "410000000000000000000000000000000000000000, T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb",
            "41ffffffffffffffffffffffffffffffffffffffff, TZJozAg1ruapycCicgz31GxvYJ1FraLjZa",
            "41a2726afbecbd8e936000ed684cef5e2f5cf43008, TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE",
            "41f44c6939d38b42e0ecee6c2ae0aef4468167a771, TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j2",
            "4160076f9fa39ed01a0ead2b129835558de4cdc7cc, TJixn92F9ubhHm3mYi1JioAorkdRqLUt1U",
            "41421d91e024677c40d123e906996dc2fd5abddd64, TFzo2GTfS1DeKDL7k2gv7GPG4YF2HQWDfh",
    })
    void hexAndBase58ConvertBothWays(String hex, String base58) {
        assertEquals(base58, TronAddress.hexToBase58(hex));
        assertEquals(base58, TronAddress.hexToBase58(hex.toUpperCase()));
        assertEquals(base58, TronAddress.hexToBase58(hex.substring(2)), "日志里不带 41 的 40 位写法");
        assertEquals(hex, TronAddress.base58ToHex(base58));
        assertTrue(TronAddress.isValidBase58(base58));
    }

    @Test
    void decodesAddressFromEventTopic() {
        assertEquals("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
                TronAddress.fromTopic("000000000000000000000000a614f803b6fd780986a42c78ec9c7f77e6ded13c"));
        assertEquals("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
                TronAddress.fromTopic("0x000000000000000000000000a614f803b6fd780986a42c78ec9c7f77e6ded13c"));
    }

    @Test
    void rejectsTopicThatIsNotAnAddress() {
        // 前 12 字节不全为 0：这是一个金额之类的数，不是地址
        assertThrows(IllegalArgumentException.class, () ->
                TronAddress.fromTopic("000000000000000000000001a614f803b6fd780986a42c78ec9c7f77e6ded13c"));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.fromTopic("a614f803"));
    }

    @Test
    void detectsTypoThroughChecksum() {
        // 把最后一个字符 t 改成 u：Base58 仍然合法，但校验码对不上
        String typo = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6u";
        assertFalse(TronAddress.isValidBase58(typo));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.base58ToHex(typo));
    }

    @Test
    void rejectsMalformedInput() {
        assertFalse(TronAddress.isValidBase58("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6"));   // 少一位
        assertFalse(TronAddress.isValidBase58("0R7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"));  // 0 不在 Base58 字母表里
        assertFalse(TronAddress.isValidBase58(""));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.hexToBase58("42a614f803b6fd780986a42c78ec9c7f77e6ded13c"));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.hexToBase58("41a614"));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.hexToBase58("zz"));
        assertThrows(IllegalArgumentException.class, () -> TronAddress.hexToBase58(null));
    }

    @Test
    void base58HandlesLeadingZeroBytes() {
        byte[] data = {0, 0, 1, 2, 3};
        assertEquals("11Ldp", Base58.encode(data));
        assertEquals(5, Base58.decode("11Ldp").length);
        org.junit.jupiter.api.Assertions.assertArrayEquals(data, Base58.decode(Base58.encode(data)));
        org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[]{0}, Base58.decode("1"));
    }
}
