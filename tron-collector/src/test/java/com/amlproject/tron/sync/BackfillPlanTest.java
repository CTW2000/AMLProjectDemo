package com.amlproject.tron.sync;

import com.amlproject.tron.sync.SyncFakes.FakeSink;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackfillPlanTest {

    private static List<String> drain(BackfillPlan p) {
        List<String> out = new ArrayList<>();
        for (Optional<BackfillPlan.Range> r = p.next(); r.isPresent(); r = p.next()) {
            out.add(r.get().start() + "-" + r.get().end());
        }
        return out;
    }

    @Test
    void walksDownFromTheTopInBatchesOfContiguousMissingBlocks() {
        FakeSink sink = new FakeSink();
        sink.commitRange(95, 98);   // 95,96,97 已提交
        sink.commitRange(50, 51);   // 50 已提交
        BackfillPlan p = new BackfillPlan(sink, 40, 100, 1_000, 20);

        assertEquals(List.of("98-100", "75-95", "55-75", "51-55", "40-50"), drain(p));
        assertEquals(0, p.remainingBlocks());
    }

    @Test
    void neverCrossesASliceBoundaryAndQueriesOneSliceAtATime() {
        FakeSink sink = new FakeSink();
        BackfillPlan p = new BackfillPlan(sink, 0, 250, 100, 30);

        List<String> ranges = drain(p);

        assertEquals(List.of("220-250", "200-220", "170-200", "140-170", "110-140", "100-110",
                "70-100", "40-70", "10-40", "0-10"), ranges, "片边界对齐到 100 的整数倍");
        assertEquals(3, sink.committedQueries, "三片各查一次");
    }

    @Test
    void fullyCommittedRangeHasNothingToDo() {
        FakeSink sink = new FakeSink();
        sink.commitRange(0, 500);
        BackfillPlan p = new BackfillPlan(sink, 10, 400, 100, 20);
        assertTrue(p.next().isEmpty());
    }

    @Test
    void emptyOrInvertedRangeHasNothingToDo() {
        FakeSink sink = new FakeSink();
        assertTrue(new BackfillPlan(sink, 100, 100, 10, 5).next().isEmpty());
        assertTrue(new BackfillPlan(sink, 100, 50, 10, 5).next().isEmpty());
    }

    @Test
    void singleMissingBlocksBetweenCommittedOnesAreFound() {
        FakeSink sink = new FakeSink();
        sink.commitRange(0, 1_000);
        sink.committed.remove(7L);
        sink.committed.remove(500L);
        sink.committed.remove(999L);
        assertEquals(List.of("999-1000", "500-501", "7-8"), drain(new BackfillPlan(sink, 0, 1_000, 100_000, 20)));
    }

    @Test
    void aFailedQueryLeavesThePlanUnchanged() {
        FakeSink sink = new FakeSink();
        sink.commitRange(180, 200);
        BackfillPlan p = new BackfillPlan(sink, 0, 200, 100, 20);
        sink.committedFailures = 1;
        org.junit.jupiter.api.Assertions.assertThrows(StoreUnavailableException.class, p::next);
        assertEquals(List.of("160-180", "140-160", "120-140", "100-120", "80-100", "60-80", "40-60", "20-40", "0-20"),
                drain(p), "库恢复后照常往下找，不会用上一片的旧结果");
    }
}
