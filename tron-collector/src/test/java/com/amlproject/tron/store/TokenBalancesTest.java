package com.amlproject.tron.store;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.extract.KnownTokens;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 不连 ClickHouse 的部分：USDT 的上线信息、金额显示、地址检查。 */
class TokenBalancesTest {

    @Test
    void usdtLaunchFactsMatchTheCreationTransaction() {
        // 2026-12-04 用 TronGrid 查的创建交易 3b271807…d55a：块 8,418,292，origin_address 41517591…bc08，
        // 构造函数参数 _initialSupply = 0x989680 = 10,000,000（10 USDT），没有发任何事件
        TokenBalances.Token usdt = TokenBalances.USDT;
        assertEquals(KnownTokens.USDT, usdt.contract());
        assertEquals(KnownTokens.USDT_DECIMALS, usdt.decimals());
        assertEquals(8_418_292L, usdt.createdBlock());
        assertEquals(TronAddress.hexToBase58("41517591d35d313bf6a5e33098284502b045e2bc08"), usdt.creator());
        assertEquals(BigInteger.valueOf(10_000_000), usdt.initialSupply());
        assertEquals(TronAddress.hexToBase58("41" + "00".repeat(20)), TokenBalances.ZERO_ADDRESS);
    }

    @Test
    void amountsAreShownWithTheTokensDecimals() {
        assertEquals("1,910.000000", TokenBalances.format(BigInteger.valueOf(1_910_000_000L), 6));
        assertEquals("0.000005", TokenBalances.format(BigInteger.valueOf(5), 6));
        assertEquals("-7.500000", TokenBalances.format(BigInteger.valueOf(-7_500_000), 6));
        assertEquals("94,205,844,856.303527", TokenBalances.format(new BigInteger("94205844856303527"), 6));
    }

    @Test
    void addressesMustBeValidBase58BeforeTheyGoIntoSql() {
        try (ClickHouseClient ch = new ClickHouseClient(new ClickHouseClient.Settings("http://127.0.0.1:1", "u", "",
                "tron", Duration.ofSeconds(1), Duration.ofSeconds(1)))) {
            TokenBalances b = new TokenBalances(ch, TokenBalances.USDT);
            for (String bad : new String[]{"T' OR 1=1 --", "", "TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j3"}) {
                assertThrows(IllegalArgumentException.class, () -> b.at(bad, 100), bad);
                assertThrows(IllegalArgumentException.class, () -> b.daily(bad, java.time.LocalDate.MIN,
                        java.time.LocalDate.MIN), bad);
                assertThrows(IllegalArgumentException.class, () -> b.checkDestroyed(bad), bad);
            }
        }
    }
}
