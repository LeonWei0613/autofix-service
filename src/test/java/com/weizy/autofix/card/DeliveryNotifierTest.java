package com.weizy.autofix.card;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 交付卡片的契约测试。
 *
 * 钉三类事:
 * ① **该推的推、不该推的不推**——判据是"远端有没有留下需要人接手的东西", 不是"补丁链路跑没跑过"。
 *    dry-run 的 PATCHED 若也推, 群里会被没有任何待办的消息刷屏, 那比不推更糟(训练人无视这个群)。
 * ② **卡片里的动作指令必须真能执行**——尤其 /merged 的 by 是必填参数, 少写会 400,
 *    而人看到 400 通常就放弃了, 台账于是永远停在 OPEN, 闭环断在这里。
 * ③ **通知失败绝不能影响交付结果**——此时分支/MR 已在远端, 抛异常会让 outcome
 *    与远端真实状态不一致, 排查时更难对账。
 */
class DeliveryNotifierTest {

    private static final String AF = "AF-20261109-335";
    private static final String MR = "https://codeup.aliyun.com/6601239ef7d9d879aa573360/xiaoluyy_com/cloudonlineapi/change/310";

    private final DingTalkCardSender sender = mock(DingTalkCardSender.class);
    private DeliveryNotifier notifier;

    @BeforeEach
    void setUp() {
        notifier = new DeliveryNotifier(sender, new com.weizy.autofix.common.AdminBase(18090));
        when(sender.send(anyString(), anyString())).thenReturn(true);
    }

    private DeliveryNotifier.Delivery delivery(String outcome, String mrUrl) {
        return new DeliveryNotifier.Delivery(AF, "cloudonlineapi", outcome,
                "病历PDF打印年龄空值致解析失败", "merge/" + AF, mrUrl,
                "1 文件, +6 行", 1, null, "/reports/" + AF + ".md");
    }

    // ==================== ① 该推的推、不该推的不推 ====================

    @Test
    void onlyRemoteArtifactOutcomesAreNotifiable() {
        List<String> shouldNotify = List.of("MR_CREATED", "MR_FALLBACK");
        // PATCHED 是 dry-run 的产物: 没有任何东西需要人做, 推了就是噪声
        List<String> shouldNot = List.of("PATCHED", "REVIEW_FAILED", "REDLINE",
                "INFRA_FAILED", "ABORTED", "SKIPPED", "NOT_ELIGIBLE");
        for (String o : shouldNotify) {
            assertTrue(delivery(o, MR).notifiable(), o + " 代表远端已有待人接手的产物, 必须通知");
        }
        for (String o : shouldNot) {
            assertFalse(delivery(o, MR).notifiable(), o + " 没有远端产物, 不该推第二条消息");
        }
    }

    @Test
    void nonNotifiableOutcomeSendsNothing() {
        boolean sent = notifier.notify(delivery("PATCHED", null));

        assertFalse(sent);
        verify(sender, never()).send(anyString(), anyString());
    }

    @Test
    void nullDeliveryIsSafe() {
        assertFalse(notifier.notify(null));
        verify(sender, never()).send(anyString(), anyString());
    }

    // ==================== ② 卡片内容: 动作指令必须可执行 ====================

    @Test
    void mrCreatedCardCarriesLinkBranchAndMergedCommand() {
        notifier.notify(delivery("MR_CREATED", MR));

        String card = capture();
        assertTrue(card.contains("AutoFix 交付 #" + AF), card);
        assertTrue(card.contains("MR 已创建, 等待人工审阅合并"), card);
        assertTrue(card.contains(MR), "MR 链接必须逐字出现在卡片里");
        assertTrue(card.contains("merge/" + AF), card);
        assertTrue(card.contains("1 文件, +6 行"), card);
        assertTrue(card.contains("病历PDF打印年龄空值致解析失败"), "标题要能让人看出修了什么");
        assertTrue(card.contains("/reports/" + AF + ".md"), card);
    }

    @Test
    void mergedCommandCarriesTheRequiredByParam() {
        notifier.notify(delivery("MR_CREATED", MR));

        String card = capture();
        // /merged 的 by 是 @RequestParam 必填; 卡片里少写这一段, 人照着抄就会吃 400,
        // 而 400 之后基本没人会再去翻接口定义 —— 台账于是永远停在 OPEN
        assertTrue(card.contains("/merged?by="), "回填命令必须带 by 参数: " + card);
        assertTrue(card.contains("curl -X POST"), card);
        assertTrue(card.contains("localhost:18090/admin/" + AF), "基址要取自 AdminBase, 不能写死端口");
    }

    @Test
    void fallbackCardTellsHumanToCreateTheMr() {
        notifier.notify(delivery("MR_FALLBACK", "https://codeup.aliyun.com/x/repo"));

        String card = capture();
        assertTrue(card.contains("分支已推送, 但 MR 未创建"), card);
        assertTrue(card.contains("手工建 MR 到 b_merge"), "降级时必须说清下一步是人工建 MR");
    }

    @Test
    void cardUsesItsOwnDingTalkTitleNotTheDiagnosisOne() {
        notifier.notify(delivery("MR_CREATED", MR));

        // 通知栏标题若仍写"AutoFix 诊断", 人会按诊断卡片的心智模型处理(看完就划走),
        // 而它实际是"有 MR 等你合"的待办
        verify(sender).send(anyString(), eq(DeliveryNotifier.CARD_TITLE));
        assertEquals("AutoFix 交付", DeliveryNotifier.CARD_TITLE);
    }

    @Test
    void mrUrlIsNotMangledByEscaping() {
        // escape() 会把 [] 换成中文括号; 链接必须逐字保真才能复制/点击
        String withBrackets = "https://codeup.example/change/310?tab=files[1]";
        notifier.notify(delivery("MR_CREATED", withBrackets));

        assertTrue(capture().contains(withBrackets), "链接被转义后就不是原链接了");
    }

    // ==================== ③ 通知失败不影响交付 ====================

    @Test
    void senderFailureIsSwallowedAndReportedAsFalse() {
        when(sender.send(anyString(), anyString())).thenReturn(false);

        assertFalse(notifier.notify(delivery("MR_CREATED", MR)),
                "推送失败要如实返回 false, 但绝不能抛异常打断已成功的交付");
    }

    @Test
    void senderExceptionIsSwallowed() {
        when(sender.send(anyString(), anyString())).thenThrow(new RuntimeException("boom"));

        assertDoesNotThrow(() -> notifier.notify(delivery("MR_CREATED", MR)),
                "分支/MR 已在远端, 通知抛异常会让 outcome 与远端状态不一致, 排查更难对账");
    }

    @Test
    void cardStaysWithinDingTalkLengthLimit() {
        String huge = "长".repeat(DingMarkdown.MAX_CARD_CHARS + 500);
        notifier.notify(new DeliveryNotifier.Delivery(AF, "svc", "MR_CREATED", huge,
                "merge/" + AF, MR, huge, 1, huge, huge));

        String card = capture();
        assertTrue(card.length() <= DingMarkdown.MAX_CARD_CHARS + 40,
                "超长必须被 fit() 截断并留说明, 钉钉不会告诉你它截了: 实际长度 " + card.length());
        assertTrue(card.contains("超长截断"), card);
    }

    private String capture() {
        org.mockito.ArgumentCaptor<String> cap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(sender).send(cap.capture(), anyString());
        return cap.getValue();
    }

    /** 防呆: 若将来有人把 notifiable 的判据改宽(比如按 note/radius 是否为空来判), 这条会先红 */
    @Test
    void notifiableIsDrivenByOutcomeOnly() {
        // 其余字段全空仍算可通知: 判据只看"远端有没有产物", 不看文案齐不齐
        assertTrue(new DeliveryNotifier.Delivery(AF, "svc", "MR_CREATED", null, null, null,
                null, 0, null, null).notifiable());
        // 反之, 其余字段全齐也不能让 PATCHED 变成可通知
        assertFalse(new DeliveryNotifier.Delivery(AF, "svc", "PATCHED", "有标题", "merge/x",
                MR, "1 文件", 1, "有说明", "/r.md").notifiable());
    }
}
