package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * stats 的双口径: 指纹口径(resolved)与工单口径(resolvedTickets)。
 *
 * 必须用真实 SQLite 临时库: 遮蔽是 currentSnapshot 的
 * {@code WHERE rowid IN (SELECT MAX(rowid) … GROUP BY fingerprint)} 造成的,
 * 内存假实现验证不了这条 SQL 的语义。
 */
class FixRecordStoreStatsTest {

    @TempDir
    Path tmp;

    private FixRecordStore store() {
        AutoFixProperties props = new AutoFixProperties();
        props.setWorkdir(tmp.toString());
        FixRecordStore s = new FixRecordStore(new LedgerDb(props));
        s.init();
        return s;
    }

    private static FingerprintAggregator.AggregatedError agg(String fp, long ts) {
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .exceptionType("java.lang.NumberFormatException")
                .file("DoctorController.java").line(352)
                .timestamp(ts)
                .build();
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint(fp);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(1);
        a.setFirstSeen(ts);
        a.setLastSeen(ts);
        return a;
    }

    /**
     * 复现 AF-20261109-335 的真实形态: 旧单已 RESOLVED(MR 310 已合并),
     * 同指纹后来又立了新单(AF-20261112-028)。
     *
     * 指纹口径必须承认"当前没有处于已解决状态的问题"(最新行是 SILENT),
     * 但工单口径必须承认"有一张单走完过闭环" —— 否则治理率恒显 0%,
     * 对外汇报与日报系统性低估成效, 群里会以为系统从没修好过任何东西。
     */
    @Test
    void resolvedTicketSurvivesBeingShadowedByNewerRowOfSameFingerprint() {
        FixRecordStore store = store();
        long ts = System.currentTimeMillis() / 1000;

        store.insert("AF-OLD", agg("fp-shadow", ts - 3600), Optional.empty(), true, null);
        assertTrue(store.markStatus("fp-shadow", ResolveStatus.RESOLVED, "人工确认已修"));
        store.insert("AF-NEW", agg("fp-shadow", ts), Optional.empty(), true, null);
        assertTrue(store.markStatus("fp-shadow", ResolveStatus.SILENT, "连续未复现"));

        FixRecordStore.Stats s = store.stats();
        assertEquals(0, s.resolved(), "指纹口径: 该指纹当前最新行是 SILENT, 不该算已解决");
        assertEquals(1, s.resolvedTickets(), "工单口径: AF-OLD 那张单确实闭环过, 不能被新行遮蔽");
        assertEquals(1, s.silent());
    }

    @Test
    void resolvedTicketsIsZeroWhenNothingResolved() {
        FixRecordStore store = store();
        store.insert("AF-A", agg("fp-a", System.currentTimeMillis() / 1000), Optional.empty(), true, null);
        assertEquals(0, store.stats().resolvedTickets());
    }

    /** 无遮蔽时两个口径必须一致 —— 否则说明新指标算错了而不是在补漏 */
    @Test
    void bothAgreementsMatchWhenNoShadowing() {
        FixRecordStore store = store();
        long ts = System.currentTimeMillis() / 1000;
        store.insert("AF-1", agg("fp-1", ts), Optional.empty(), true, null);
        assertTrue(store.markStatus("fp-1", ResolveStatus.RESOLVED, null));
        store.insert("AF-2", agg("fp-2", ts), Optional.empty(), true, null);
        assertTrue(store.markStatus("fp-2", ResolveStatus.RESOLVED, null));
        store.insert("AF-3", agg("fp-3", ts), Optional.empty(), true, null);
        assertTrue(store.markStatus("fp-3", ResolveStatus.RESOLVED, null));

        FixRecordStore.Stats s = store.stats();
        assertEquals(3, s.resolved());
        assertEquals(3, s.resolvedTickets());
    }
}
