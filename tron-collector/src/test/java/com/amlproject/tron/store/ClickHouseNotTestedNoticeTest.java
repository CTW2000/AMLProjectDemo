package com.amlproject.tron.store;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

/**
 * 没设 CLICKHOUSE_URL 时，{@link ClickHouseIntegrationTest} 整类跳过，mvn test 照样显示 BUILD SUCCESS。
 * 而提交标记、清残留、跳过已提交、日汇总这些写入纪律只有连库测试在测。这里打一段醒目的提示，并记成「跳过」，
 * 免得把默认的绿灯当成写入层也测过了。
 */
@DisabledIfEnvironmentVariable(named = "CLICKHOUSE_URL", matches = ".+")
class ClickHouseNotTestedNoticeTest {

    @Test
    void sayThatTheWriteLayerWasNotTested() {
        System.err.println("""

                ================================================================
                  注意：没有设置 CLICKHOUSE_URL，连 ClickHouse 的测试全部跳过了。
                  写入纪律（提交标记、清残留、日汇总）这次没有测。改了 store 包的代码，
                  请起一个测试库再跑一次，命令见 ClickHouseIntegrationTest 的类注释。
                ================================================================
                """);
        Assumptions.abort("没有设置 CLICKHOUSE_URL，连 ClickHouse 的测试没有跑");
    }
}
