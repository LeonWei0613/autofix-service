package com.weizy.autofix.digest;

import com.weizy.autofix.card.DingTalkCardSender;
import com.weizy.autofix.common.AdminBase;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.Stats;
import com.weizy.autofix.ledger.PatternLibrary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 日报豁免分节的占比口径与逐条标记。
 *
 * 这一节是"降噪机制是否已经变成黑洞"的唯一日常可见面(钉钉 webhook 只能发不能改,
 * 诊断卡片发出去就回写不了)。所以两件事必须同时成立:
 * ① 占比只算**未背书**的规则——否则支付链路那 2.4 万次刻意豁免会让这一行永远带 ⚠️,
 *    实测从 2026-11-16 起每轮 100%, 红久了就没人看;
 * ② 刻意豁免的量仍要单独报数、逐条标出——完全隐藏等于把黑洞从"告警"挪到"日报",
 *    失效方式一模一样。
 */
@ExtendWith(MockitoExtension.class)
class DigestServiceExemptSectionTest {

    @Mock FixRecordStore ledger;
    @Mock ExemptionStore exemptions;
    @Mock DingTalkCardSender cardSender;
    @Mock AdminBase adminBase;
    @Mock PatternLibrary patternLibrary;

    AutoFixProperties props = new AutoFixProperties();
    DigestService digest;

    @BeforeEach
    void setUp() {
        digest = new DigestService(props, ledger, exemptions, cardSender, adminBase, patternLibrary);
        props.getDigest().setTopStale(5);
        props.getExempt().setAlertRatioPercent(50);
        when(adminBase.admin(anyString())).thenReturn("http://localhost:18090/admin/x");
        when(patternLibrary.enabled()).thenReturn(false);
    }

    /** open/fixing/silent/... 全 0, 只有 totalHits 参与占比分母 */
    private static Stats stats(long totalHits) {
        return new Stats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, totalHits, 0);
    }

    private static ExemptionStore.Rule rule(long id, String pattern, int hits, boolean expected) {
        return new ExemptionStore.Rule(id, ExemptScope.LOCATION, pattern, "规则" + id,
                "MANUAL", true, hits, 0L, 0L, expected);
    }

    /**
     * 渲染整张卡并只切出豁免分节。
     *
     * @param ledgerHits 台账侧累计命中, 与豁免命中一起构成占比分母("系统看见的全部错误")
     */
    private String renderExemptSection(long exemptHits, long unexpectedHits, long ledgerHits,
                                       List<ExemptionStore.Rule> top) {
        when(exemptions.totalHits()).thenReturn(exemptHits);
        when(exemptions.unexpectedHits()).thenReturn(unexpectedHits);
        when(exemptions.enabledCount()).thenReturn(7);
        when(exemptions.topHits(anyInt())).thenReturn(top);
        String card = digest.render(stats(ledgerHits), List.of(), List.of());
        int from = card.indexOf("豁免(不治理");
        assertTrue(from > 0, "豁免分节必须渲染出来: " + card);
        int to = card.indexOf("####", from);
        return to < 0 ? card.substring(from) : card.substring(from, to);
    }

    /** 台账侧固定 1000 次命中的常用形态 */
    private String renderExemptSection(long exemptHits, long unexpectedHits, List<ExemptionStore.Rule> top) {
        return renderExemptSection(exemptHits, unexpectedHits, 1000, top);
    }

    /**
     * 生产实况(2026-11-17 标记后): 7 条规则全是刻意豁免, unexpectedHits=0。
     *
     * 必须不带 ⚠️, 但"累计吞掉 24133 次"这个数一个字都不能少。
     */
    @Test
    void allDeliberateExemptionsRenderWithoutAlertButStillShowVolume() {
        String s = renderExemptSection(24133, 0, List.of(
                rule(1, "com.x.Pay#*", 12446, true),
                rule(5, "com.x.Pingpp#*", 9460, true)));

        assertFalse(s.contains("⚠️"), "全是刻意豁免时不该再带告警标记: " + s);
        assertTrue(s.contains("累计吞掉 24133 次"), "总量必须照旧可见: " + s);
        assertTrue(s.contains("其中刻意豁免 24133 次不计入告警"), "刻意部分要单独报数: " + s);
        assertTrue(s.contains("未背书豁免占全部命中 0%"), "占比要按未背书口径算: " + s);
    }

    /**
     * 反向对照: 未背书占比低于阈值时不带 ⚠️, 但占比本身要照实报。
     *
     * 与下一条(过阈值必告警)成对: 单独看任何一条都无法区分"口径正确"
     * 与"整段告警被写坏了"。
     */
    @Test
    void unexpectedShareBelowThresholdDoesNotWarn() {
        String s = renderExemptSection(100, 90, List.of(rule(9, "com.x.New#*", 90, false)));

        // 分母 = 豁免 100 + 台账 1000 = 1100, 未背书 90/1100 ≈ 8%
        assertFalse(s.contains("⚠️"), "8% 未过 50% 阈值, 不该告警: " + s);
        assertTrue(s.contains("未背书豁免占全部命中 8%"), s);
    }

    /** 未背书占比真的过阈值时要告警(台账量小时最容易触发, 也正是新规则刚加进来的阶段) */
    @Test
    void alertFiresWhenUnexpectedShareExceedsThreshold() {
        String s = renderExemptSection(100, 90, 10,
                List.of(rule(9, "com.x.New#*", 90, false)));

        // 分母 = 豁免 100 + 台账 10 = 110, 未背书 90/110 ≈ 82%
        assertTrue(s.contains("⚠️ 未背书豁免占全部命中 82%"), s);
        assertTrue(s.contains("或把已确认刻意不治理的标为 expected"), "告警要给出可执行的处置路径: " + s);
    }

    /**
     * 逐条标记: 只有 expected 的那条带"(刻意)"。
     *
     * 只看汇总数无法回答"到底哪几条在吞", 而人工复核规则时需要的正是这个粒度。
     *
     * 注意断言里不能写 `com.x.Pay#*`: DingMarkdown.escape 会把半角 `*` 换成全角 `＊`
     * (防止钉钉把它当 markdown 强调符号吃掉), 所以卡面上实际是 `com.x.Pay#＊`。
     * 第一版就是拿带 `*` 的字串去找行, 当场没找到——这是真行为, 不是渲染丢了规则。
     */
    @Test
    void onlyDeliberateRulesAreTagged() {
        String s = renderExemptSection(120, 20, List.of(
                rule(1, "com.x.Pay#*", 100, true),
                rule(9, "com.x.New#*", 20, false)));

        String payLine = lineContaining(s, "com.x.Pay#");
        String newLine = lineContaining(s, "com.x.New#");
        assertTrue(payLine.contains("100次(刻意)"), "刻意规则要标出来: " + payLine);
        assertFalse(newLine.contains("(刻意)"), "未背书规则不该被标成刻意: " + newLine);
        assertTrue(newLine.contains("20次"), newLine);
        assertEquals(1, countOccurrences(s, "(刻意)"), "只能有一条被标刻意");
    }

    /** 零命中时仍要出这一节: 刚加完规则的人需要从日报确认它真被加载了 */
    @Test
    void sectionStillRendersWhenNothingHasBeenSwallowed() {
        when(exemptions.totalHits()).thenReturn(0L);
        when(exemptions.unexpectedHits()).thenReturn(0L);
        when(exemptions.enabledCount()).thenReturn(7);
        when(exemptions.topHits(anyInt())).thenReturn(List.of());

        String card = digest.render(stats(0), List.of(), List.of());

        assertTrue(card.contains("启用 7 条规则, 尚未吞掉任何事件"), card);
    }

    private static String lineContaining(String text, String needle) {
        for (String line : text.split("\n")) {
            if (line.contains(needle)) {
                return line;
            }
        }
        throw new AssertionError("没找到含 " + needle + " 的行: " + text);
    }

    private static int countOccurrences(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
