package com.weizy.autofix.exempt;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.ledger.LedgerDb;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * expected(刻意豁免)标记的四条语义。
 *
 * 为什么加这个标记: 占比告警的原意是抓"规则写宽了悄悄吞真 bug", 但支付/退款这类
 * 团队已决议不治理的链路天然吞掉大部分事件——实测 2026-11-16 起每轮都打
 * `100% 的事件(22/22)被豁免规则吞掉`, 其中 2300 余条来自 Pingpp 一条刻意规则。
 * 告警天天红着最终会被忽略, 而真正该被抓到的新规则失效反而淹在里面。
 *
 * 必须用真实 SQLite 临时库: 这四条里有三条是 SQL 语义(列迁移、SUM 的 WHERE 条件、
 * ON CONFLICT 不碰 expected), 内存假实现验证不了。
 */
class ExemptionStoreExpectedTest {

    @TempDir
    Path tmp;

    private AutoFixProperties props() {
        AutoFixProperties p = new AutoFixProperties();
        p.setWorkdir(tmp.toString());
        return p;
    }

    private ExemptionStore store(AutoFixProperties p) {
        ExemptionStore s = new ExemptionStore(new LedgerDb(p), p);
        s.init();
        return s;
    }

    /** 建一张**没有 expected 列**的老表, 并塞一条已有 2300 次命中的存量规则 */
    private void createLegacyTableWithHits() throws Exception {
        try (Connection c = new LedgerDb(props()).open(); Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE exemption (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      scope TEXT NOT NULL,
                      pattern TEXT NOT NULL,
                      reason TEXT,
                      source TEXT,
                      enabled INTEGER DEFAULT 1,
                      hit_count INTEGER DEFAULT 0,
                      last_hit_at INTEGER DEFAULT 0,
                      created_at INTEGER,
                      UNIQUE(scope, pattern)
                    )
                    """);
            st.execute("INSERT INTO exemption (scope, pattern, reason, source, enabled, hit_count, created_at)"
                    + " VALUES ('FINGERPRINT','fp-legacy','存量规则','MANUAL',1,2300,0)");
        }
    }

    private Set<String> columns() throws Exception {
        Set<String> cols = new HashSet<>();
        try (Connection c = new LedgerDb(props()).open();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(exemption)")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }

    private static FingerprintAggregator.AggregatedError agg(String fp) {
        ErrorEvent e = ErrorEvent.builder()
                .logstore("cloudonlineapi")
                .exceptionType("java.lang.RuntimeException")
                .file("Foo.java").line(42)
                .build();
        FingerprintAggregator.AggregatedError a = new FingerprintAggregator.AggregatedError();
        a.setFingerprint(fp);
        a.setFirst(e);
        a.setLast(e);
        a.setCount(1);
        return a;
    }

    private static AutoFixProperties.Exempt.Rule cfg(String pattern, boolean expected) {
        AutoFixProperties.Exempt.Rule r = new AutoFixProperties.Exempt.Rule();
        r.setScope("LOCATION");
        r.setPattern(pattern);
        r.setReason("测试用配置规则");
        r.setExpected(expected);
        return r;
    }

    private static ExemptionStore.Rule need(ExemptionStore s, ExemptScope scope, String pattern) {
        return s.find(scope, pattern).orElseThrow(() ->
                new AssertionError("规则不存在: " + scope + ":" + pattern));
    }

    // ==================== ① 老库迁移 ====================

    /**
     * 老库没有 expected 列, 迁移必须补上且**默认 0**。
     *
     * 默认值是安全取向问题: 若把存量规则一律当刻意豁免, 等于上线即把这道闸拆了
     * (2300 次命中全部静音), 而这 2300 次里有没有真 bug 从来没人逐条看过。
     * 默认非刻意 = 告警继续红(现状), 再由人逐条背书。失败时保持"吵但不漏"。
     */
    @Test
    void legacyTableGetsExpectedColumnAndExistingRulesStayUnexpected() throws Exception {
        createLegacyTableWithHits();

        ExemptionStore s = store(props());

        assertTrue(columns().contains("expected"), "迁移没有补上 expected 列");
        ExemptionStore.Rule legacy = need(s, ExemptScope.FINGERPRINT, "fp-legacy");
        assertEquals(2300, legacy.hitCount(), "迁移不该动存量命中计数");
        assertFalse(legacy.expected(), "存量规则默认必须是未背书, 否则等于把告警整体拆掉");
        assertEquals(2300, s.unexpectedHits());
        assertEquals(2300, s.totalHits());
    }

    /** 迁移必须幂等: 每次启动都跑, 第二次不该报错也不该刷 error 日志 */
    @Test
    void migrationIsIdempotent() throws Exception {
        createLegacyTableWithHits();
        store(props()).init();
        ExemptionStore s = store(props());

        assertEquals(1, s.list().size(), "重复启动不该插出重复行");
        assertEquals(2300, s.totalHits());
    }

    // ==================== ② 占比口径 ====================

    /**
     * 告警口径 = 未背书的命中量; totalHits 仍是全量。
     *
     * 两个数必须并存: 刻意豁免的量也要可见(hit_count 照旧累计、日报照旧列出),
     * 否则"标 expected"就变成了"把这部分量藏起来", 与告警要防的黑洞同构。
     */
    @Test
    void unexpectedHitsExcludesRulesMarkedExpected() {
        ExemptionStore s = store(props());
        s.add(ExemptScope.FINGERPRINT, "fp-pay", "支付链路刻意不治理", "MANUAL");
        s.add(ExemptScope.FINGERPRINT, "fp-new", "新加的规则", "MANUAL");
        s.recordHit(need(s, ExemptScope.FINGERPRINT, "fp-pay"), 2300);
        s.recordHit(need(s, ExemptScope.FINGERPRINT, "fp-new"), 30);

        assertEquals(2330, s.totalHits());
        assertEquals(2330, s.unexpectedHits(), "背书之前两条都该计入告警");

        assertTrue(s.setExpected(need(s, ExemptScope.FINGERPRINT, "fp-pay").id(), true));

        assertEquals(2330, s.totalHits(), "expected 不改变命中累计");
        assertEquals(30, s.unexpectedHits(), "刻意豁免的量必须从告警口径里去掉");
    }

    /** 取消标记要能把量还回告警口径——否则一次误标就永久静音了 */
    @Test
    void unmarkingExpectedPutsHitsBackIntoAlertScope() {
        ExemptionStore s = store(props());
        s.add(ExemptScope.FINGERPRINT, "fp-a", "r", "MANUAL");
        long id = need(s, ExemptScope.FINGERPRINT, "fp-a").id();
        s.recordHit(need(s, ExemptScope.FINGERPRINT, "fp-a"), 12);

        s.setExpected(id, true);
        assertEquals(0, s.unexpectedHits());
        s.setExpected(id, false);

        assertEquals(12, s.unexpectedHits());
        assertEquals(12, s.totalHits());
    }

    /** 停用的规则既不进 totalHits 也不进 unexpectedHits(两个口径都只看 enabled=1) */
    @Test
    void disabledRulesAreOutOfBothTotals() {
        ExemptionStore s = store(props());
        s.add(ExemptScope.FINGERPRINT, "fp-off", "r", "MANUAL");
        long id = need(s, ExemptScope.FINGERPRINT, "fp-off").id();
        s.recordHit(need(s, ExemptScope.FINGERPRINT, "fp-off"), 99);

        s.setEnabled(id, false);

        assertEquals(0, s.totalHits());
        assertEquals(0, s.unexpectedHits());
    }

    // ==================== ③ 内存态一致性 ====================

    /**
     * setExpected 之后 match() 必须立刻返回新值。
     *
     * match() 读的是内存态 active 里的 Rule 实例。忘了 reload 的表现是
     * **接口返回 updated=true、库里也确实是 1, 但告警照旧每轮红**——
     * 从外部完全看不出问题, 只能翻代码。
     */
    @Test
    void setExpectedTakesEffectInMatchingWithoutRestart() {
        ExemptionStore s = store(props());
        s.add(ExemptScope.FINGERPRINT, "fp-x", "r", "MANUAL");

        assertFalse(s.match(agg("fp-x")).orElseThrow().expected());

        s.setExpected(need(s, ExemptScope.FINGERPRINT, "fp-x").id(), true);

        assertTrue(s.match(agg("fp-x")).orElseThrow().expected(),
                "match() 走内存态, 不 reload 就会一直用旧的 expected");
    }

    // ==================== ④ 配置权威性 ====================

    /**
     * yml 里给**已存在**的规则补 expected 必须生效。
     *
     * 这是本次改造里最容易踩的坑: 配置规则走 `INSERT OR IGNORE` 撞 UNIQUE(scope,pattern),
     * 行已在库里时 INSERT 被忽略, 新写的 expected 根本没人读——于是告警照旧恒红,
     * 而配置看起来已经改对了。所以 expected 单独走 UPDATE 对齐(reason 仍以库为准)。
     */
    @Test
    void configExpectedOverridesExistingRowOnRestart() {
        AutoFixProperties first = props();
        first.getExempt().setRules(List.of(cfg("com.x.Pay#*", false)));
        ExemptionStore s1 = store(first);
        long id = need(s1, ExemptScope.LOCATION, "com.x.Pay#*").id();
        assertFalse(s1.list().get(0).expected());

        // 模拟"改 yml 补 expected 后重启": 同一个库, 配置里 expected 变成 true
        AutoFixProperties second = props();
        second.getExempt().setRules(List.of(cfg("com.x.Pay#*", true)));
        ExemptionStore s2 = store(second);

        ExemptionStore.Rule r = need(s2, ExemptScope.LOCATION, "com.x.Pay#*");
        assertTrue(r.expected(), "yml 里补 expected 必须生效, 否则改了配置而告警照旧红");
        assertEquals(id, r.id(), "应该对齐同一行, 而不是插出一条重复规则");
        assertEquals(1, s2.list().size());
    }

    /** 反向也要对齐: yml 里去掉 expected, 重启后该规则重新回到告警口径 */
    @Test
    void removingExpectedFromConfigRevertsOnRestart() {
        AutoFixProperties first = props();
        first.getExempt().setRules(List.of(cfg("com.x.Pay#*", true)));
        assertTrue(store(first).list().get(0).expected());

        AutoFixProperties second = props();
        second.getExempt().setRules(List.of(cfg("com.x.Pay#*", false)));

        assertFalse(store(second).list().get(0).expected(),
                "配置是双向权威: 撤掉背书必须能撤得掉, 否则一次误标就永久静音");
    }

    /** 配置规则的 reason 仍以库为准(既有语义), 不因本次改动被 expected 的对齐逻辑带偏 */
    @Test
    void configReasonStillDefersToExistingRow() {
        AutoFixProperties first = props();
        first.getExempt().setRules(List.of(cfg("com.x.Foo#*", false)));
        store(first);

        AutoFixProperties second = props();
        AutoFixProperties.Exempt.Rule changed = cfg("com.x.Foo#*", false);
        changed.setReason("改了原因");
        second.getExempt().setRules(List.of(changed));

        assertEquals("测试用配置规则", store(second).list().get(0).reason(),
                "reason 以库为准是既有语义, 不能被 expected 的对齐逻辑顺手改掉");
    }

    // ==================== ⑤ 与既有入口的相互作用 ====================

    /**
     * 重新 add 同一条规则不该顺手撤掉背书。
     *
     * add 的 ON CONFLICT 只更新 reason/source/enabled —— "用户显式重新添加"表达的
     * 是"要它生效", 与"这部分量是否已背书"是两件事, 不该互相覆盖。
     */
    @Test
    void reAddingExistingRuleKeepsExpectedFlag() {
        ExemptionStore s = store(props());
        s.add(ExemptScope.FINGERPRINT, "fp-y", "原因一", "MANUAL");
        long id = need(s, ExemptScope.FINGERPRINT, "fp-y").id();
        s.setExpected(id, true);

        s.add(ExemptScope.FINGERPRINT, "fp-y", "原因二", "MANUAL");

        ExemptionStore.Rule r = need(s, ExemptScope.FINGERPRINT, "fp-y");
        assertEquals(id, r.id());
        assertEquals("原因二", r.reason());
        assertTrue(r.expected(), "重新添加只表达'要它生效', 不该顺手撤掉背书");
    }

    /** 标豁免时自动沉淀的 SINK 规则同样默认未背书: 沉淀是机器动作, 不等于人已认可 */
    @Test
    void sunkRuleDefaultsToUnexpected() {
        ExemptionStore s = store(props());

        s.sinkLocation("com.x.Bar#doIt", "工单标豁免时沉淀");

        assertFalse(need(s, ExemptScope.LOCATION, "com.x.Bar#doIt").expected());
    }

    /** 便捷构造(九参)必须落在 false: 默认值选错等于新规则一出生就免监督 */
    @Test
    void nineArgRuleConstructorDefaultsToUnexpected() {
        ExemptionStore.Rule r = new ExemptionStore.Rule(1L, ExemptScope.LOCATION, "com.x.Foo#*",
                "r", "test", true, 0, 0L, 0L);

        assertFalse(r.expected());
    }
}
