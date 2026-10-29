package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 案例库核心语义测试(真实 SQLite @TempDir): af_no 幂等 / 回滚只翻 STABLE /
 * 统计聚合口径。这套数字是 V2.3 免审准入的数据源, 口径错一个数, 准入就错一批。
 */
class PatternCaseStoreTest {

    @TempDir
    Path tmp;

    private PatternCaseStore store;

    @BeforeEach
    void setUp() {
        AutoFixProperties props = new AutoFixProperties();
        props.setWorkdir(tmp.toString());
        store = new PatternCaseStore(new LedgerDb(props));
        store.init();
    }

    @Test
    void insertIdempotentByAfNo() {
        // 同一工单重跑审查/改判: 不重复记, 成熟度不会虚高
        store.insert("p1", "AF-1", "1 文件, +1 行", "STABLE");
        store.insert("p1", "AF-1", "1 文件, +2 行", "REJECTED");
        assertEquals(1, store.statsOf("p1").orElseThrow().total());
    }

    @Test
    void insertSkipsBlankPatternKey() {
        // 未命中模式的修复无案例可归属: 空 key 直接不记
        store.insert("", "AF-1", "r", "STABLE");
        store.insert(null, "AF-2", "r", "STABLE");
        assertTrue(store.statsAll().isEmpty());
    }

    @Test
    void markRolledBackOnlyFlipsStableAndIsIdempotent() {
        store.insert("p1", "AF-1", "r", "REJECTED");
        // REJECTED 不是稳定产出, 从未合入, 无从"回滚"
        assertFalse(store.markRolledBack("AF-1"));

        store.insert("p1", "AF-2", "r", "STABLE");
        assertTrue(store.markRolledBack("AF-2"));
        // 幂等: 已是 ROLLED_BACK 再标返回 false, 不重复计数
        assertFalse(store.markRolledBack("AF-2"));

        PatternCaseStore.CaseStat s = store.statsOf("p1").orElseThrow();
        assertEquals(2, s.total());
        assertEquals(1, s.rolled());
        assertEquals(0.5, s.rollbackRate(), 1e-9);
    }

    @Test
    void statsOfUnknownPatternReturnsEmpty() {
        assertTrue(store.statsOf("nope").isEmpty());
    }

    @Test
    void statsAllAggregatesAndOrdersByTotal() {
        store.insert("pA", "AF-1", "r", "STABLE");
        store.insert("pA", "AF-2", "r", "ROLLED_BACK");
        store.insert("pB", "AF-3", "r", "REJECTED");

        List<PatternCaseStore.CaseStat> all = store.statsAll();
        assertEquals(2, all.size());
        // 案例数降序: pA(2) 在前
        assertEquals("pA", all.get(0).patternKey());
        assertEquals("pB", all.get(1).patternKey());
        assertEquals("2 例, 回滚 1", all.get(0).brief());
    }

    @Test
    void rollbackRateZeroWhenNothingRolled() {
        store.insert("p1", "AF-1", "r", "STABLE");
        PatternCaseStore.CaseStat s = store.statsOf("p1").orElseThrow();
        assertEquals(0, s.rollbackRate(), 1e-9);
    }
}
