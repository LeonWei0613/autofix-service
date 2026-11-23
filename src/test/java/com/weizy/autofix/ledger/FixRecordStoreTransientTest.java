package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 延迟确认机制的台账流转: 观察态写入 → 到期扫描 → 升级/归档。
 *
 * 用真实 SQLite 临时库走完整 SQL 路径(读回的 FixRecord 是全字段反序列化结果),
 * 不 mock —— dueObservations 的 rowid 子查询、note LIKE 前缀匹配、markTransient 的
 * 幂等 WHERE 只有真库能验证; 内存假实现验证不了"观察行必然是该指纹最新行"这类结构性假设。
 */
class FixRecordStoreTransientTest {

    @TempDir
    Path tmp;

    private FixRecordStore store() {
        AutoFixProperties props = new AutoFixProperties();
        props.setWorkdir(tmp.toString());
        FixRecordStore s = new FixRecordStore(new LedgerDb(props));
        s.init();
        return s;
    }

    /** 首夜 -569 形态的噪声(Thrift 连接不通, ClientProxy 位置) */
    private static FingerprintAggregator.AggregatedError thriftNoise(String fp, long lastSeen) {
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .exceptionType("org.apache.thrift.transport.TTransportException")
                .file("ClientProxy.java").line(285)
                .timestamp(lastSeen)
                .build();
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint(fp);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(12);
        a.setFirstSeen(lastSeen - 10);
        a.setLastSeen(lastSeen);
        return a;
    }

    @Test
    void observationRoundTripAndDueScan() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 120;
        store.insertObservation("AF-T1", thriftNoise("fp1", eventTs), eventTs + 35 * 60);

        Optional<FixRecordStore.FixRecord> rec = store.latestByFingerprint("fp1");
        assertTrue(rec.isPresent());
        assertEquals(ResolveStatus.SILENT, rec.get().status());
        assertEquals(FixRecordStore.NOTE_OBSERVE, rec.get().note());
        assertEquals("LOCAL_ONLY", rec.get().pushStatus());
        assertEquals(35 * 60, rec.get().nextRemindAt() - eventTs);

        // 观察窗未到期: 扫不到(复查必须等窗口走完, 否则归零判定没有依据)
        assertTrue(store.dueObservations(eventTs + 100).isEmpty());
        // 到期: 扫到, 且未再现(last_seen 早于插入时刻)
        List<FixRecordStore.FixRecord> due = store.dueObservations(eventTs + 35 * 60 + 1);
        assertEquals(1, due.size());
        assertEquals("AF-T1", due.get(0).afNo());
        assertTrue(due.get(0).lastSeen() < due.get(0).createdAt(),
                "未再现时 last_seen(事件时间)应早于 created_at(插入时刻)");
    }

    @Test
    void recurredDuringObservationDetectedByBump() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 300;
        store.insertObservation("AF-T2", thriftNoise("fp2", eventTs), eventTs + 35 * 60);

        // 观察期内再现: bump 把 last_seen 推到插入时刻之后(这是"是否再现"判定的唯一载体)。
        // 再现时刻用未来时间戳模拟真实时间流逝 —— 真实场景 bump 至少在一轮(30min)之后,
        // 必然严格大于插入秒; 若用"现在的 now"会在同秒内碰撞(lastSeen == createdAt),
        // 而那在真实里永远不会发生(首夜噪声型事件的 lastSeen 本来就 ≈ 插入秒)
        long recurredAt = System.currentTimeMillis() / 1000 + 300;
        store.bump("fp2", 5, recurredAt);
        FixRecordStore.FixRecord rec = store.latestByFingerprint("fp2").orElseThrow();
        assertEquals(recurredAt, rec.lastSeen());
        assertTrue(rec.lastSeen() > rec.createdAt(),
                "再现后 last_seen 应晚于 created_at —— 升级判定依赖这一大小关系");
    }

    @Test
    void markTransientArchivesAndExcludesFromValidBugs() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 2400;
        store.insertObservation("AF-T3", thriftNoise("fp3", eventTs), eventTs + 60);

        // 到期且未再现 → 归档
        assertTrue(store.markTransient("AF-T3", "发版窗口瞬时错误(观察窗内归零, 自动归档)"));
        FixRecordStore.FixRecord rec = store.latestByFingerprint("fp3").orElseThrow();
        assertEquals(ResolveStatus.TRANSIENT, rec.status());
        // 统计口径: 与 EXEMPTED 同级 —— 不算有效 bug、已关闭、但非终态(复现=再发版, 重新观察而非复发重推)
        assertFalse(rec.status().countsAsValidBug());
        assertTrue(rec.status().closed());
        assertFalse(rec.status().terminal());
        assertNotNull(rec.rootCause(), "归档原因要落在 root_cause, 台账上这行才有可读解释");

        // 幂等: 已归档再调返回 false(复查与人工双写不互相覆盖)
        assertFalse(store.markTransient("AF-T3", "第二次"));
        // 归档后不再是观察态: 扫不到
        assertTrue(store.dueObservations(Long.MAX_VALUE).isEmpty());
    }

    @Test
    void upgradeRestoresOpenAndLeavesObservation() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 300;
        store.insertObservation("AF-T5", thriftNoise("fp5", eventTs), eventTs + 35 * 60);
        // 观察期内再现(升级前提): 再现时刻用未来时间戳, 避免与插入同秒碰撞
        store.bump("fp5", 5, System.currentTimeMillis() / 1000 + 300);

        // 升级路径(与 Pipeline 复查逻辑同款调用): 观察 → OPEN, 从此走正常链路
        assertTrue(store.markStatusByAfNo("AF-T5", ResolveStatus.OPEN, "观察期内再现, 疑似瞬时被推翻"));
        FixRecordStore.FixRecord rec = store.latestByFingerprint("fp5").orElseThrow();
        assertEquals(ResolveStatus.OPEN, rec.status());
        // 升级后不再是观察态: 到期扫描查不到(不会被复查重复处理)
        assertTrue(store.dueObservations(Long.MAX_VALUE).isEmpty());
    }

    @Test
    void plainSilentRowNotMisclassifiedAsObservation() {
        FixRecordStore store = store();
        // 普通推送行(非观察态) → 自动静默路径转 SILENT(note 是"自动探测: ...")
        long eventTs = System.currentTimeMillis() / 1000 - 100;
        store.insert("AF-T4", thriftNoise("fp4", eventTs), Optional.empty(), true, "/tmp/x.md");
        assertTrue(store.markStatus("fp4", ResolveStatus.SILENT, "自动探测: 连续未复现"));

        // markTransient 的 WHERE 限定观察行(note 前缀): 普通静默的 SILENT 不会被误归档
        assertFalse(store.markTransient("AF-T4", "误归档"));
        assertEquals(ResolveStatus.SILENT, store.latestByFingerprint("fp4").orElseThrow().status());
        // 也不会进观察态到期扫描
        assertTrue(store.dueObservations(Long.MAX_VALUE).isEmpty());
    }

    @Test
    void statsCountsTransientSeparately() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 2400;
        store.insertObservation("AF-T6", thriftNoise("fp6", eventTs), eventTs + 60);
        store.markTransient("AF-T6", "归档");

        FixRecordStore.Stats stats = store.stats();
        assertEquals(1, stats.transientCount());
        assertEquals(0, stats.validBugs(), "TRANSIENT 不计有效 bug —— 干跑周质量口径不被发版噪声污染");
        assertTrue(stats.closed() >= 1);
    }

    @Test
    void observationRowExcludedFromAutoResolve() {
        FixRecordStore store = store();
        long eventTs = System.currentTimeMillis() / 1000 - 120;
        store.insertObservation("AF-T7", thriftNoise("fp7", eventTs), eventTs + 35 * 60);
        // 对照: 普通静默行(autoSilence 路径产物形态, note 是"自动探测: ...")
        store.insert("AF-T8", thriftNoise("fp8", eventTs), Optional.empty(), true, "/tmp/y.md");
        store.markStatus("fp8", ResolveStatus.SILENT, "自动探测: 连续未复现");

        // 阈值传未来时刻 = 模拟两行的静默期都已满(含 transiency 开关关闭、
        // 观察行无人复查的 N6 场景)。修复前观察行也在命中集里, 会被误转正
        long future = System.currentTimeMillis() / 1000 + 60;
        assertEquals(1, store.autoResolve(future), "只有普通静默行被转正, 观察行被排除");

        assertEquals(ResolveStatus.SILENT, store.latestByFingerprint("fp7").orElseThrow().status(),
                "观察行去留只能由观察到期复查判定(归零→TRANSIENT/再现→OPEN), 自动转正没经过归零确认");
        assertEquals(ResolveStatus.RESOLVED, store.latestByFingerprint("fp8").orElseThrow().status());
    }
}
