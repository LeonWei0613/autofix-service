package com.weizy.autofix.pipeline;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.pipeline.AutoFixTierClassifier.Tier;
import com.weizy.autofix.pipeline.AutoFixTierClassifier.TierDecision;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator.AggregatedError;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 问题级分级判定核心语义: 三档边界 + 默认拒绝(宁可误降不可误放)。
 * 一条误判就是把资金/鉴权/契约代码自动改上线, 必须有测试钉死, 防后续重构悄悄放宽。
 */
class AutoFixTierClassifierTest {

    private final AutoFixTierClassifier classifier = new AutoFixTierClassifier(new AutoFixProperties());

    private static final List<String> CLEAN_FRAMES = List.of("com.x.NotifyTask.run(NotifyTask.java:88)");
    private static final String CLEAN_FILE = "src/main/java/com/x/NotifyTask.java";
    private static final String CLEAN_CODE = "public void run() { doWork(); }";
    private static final String SMALL_PATCH = "--- a/" + CLEAN_FILE + "\n+++ b/" + CLEAN_FILE
            + "\n@@ -1,1 +1,2 @@\n ctx\n+if (x == null) { return; }\n";

    // ==================== T1 自动交付 ====================

    @Test
    void t1ForHighConfidenceNpe() {
        TierDecision d = classify(diag("NPE", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES));
        assertEquals(Tier.T1_AUTO, d.tier());
        assertTrue(d.autoDeliver());
        assertTrue(d.patchAllowed());
    }

    @Test
    void t1ForHighConfidenceLogic() {
        assertEquals(Tier.T1_AUTO, classify(diag("LOGIC", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    // ==================== T3 仅告警(连补丁都不生成) ====================

    @Test
    void t3ForSecurityCategory() {
        TierDecision d = classify(diag("SECURITY", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES));
        assertEquals(Tier.T3_ALERT, d.tier());
        assertFalse(d.patchAllowed());
    }

    @Test
    void t3ForDataCategory() {
        assertEquals(Tier.T3_ALERT, classify(diag("DATA", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t3ForSensitiveLocation() {
        // 资金包名命中硬编码底线: 即使类别 NPE + 高置信也强制 T3
        AggregatedError a = agg(List.of("com.x.pay.Gateway.run(Gateway.java:88)"));
        assertEquals(Tier.T3_ALERT, classify(diag("NPE", "high", SMALL_PATCH), ctx(), a).tier());
    }

    @Test
    void t3ForPatternRedline() {
        Pattern p = new Pattern("X#com.x.A#m", "资金模式", "NPE", "rc", "fix",
                Pattern.RiskLevel.REDLINE, List.of(), false, null);
        TierDecision d = classifier.classify(diag("NPE", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES), Optional.of(p));
        assertEquals(Tier.T3_ALERT, d.tier());
    }

    @Test
    void t3ForPublicModule() {
        CodeContext c = CodeContext.builder().repoName("xiaolu_common").build();
        assertEquals(Tier.T3_ALERT, classify(diag("NPE", "high", SMALL_PATCH), c, agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t3ForContractModulePath() {
        CodeContext c = ctx("demo-service", "order-api/src/main/java/com/x/Foo.java", CLEAN_CODE);
        assertEquals(Tier.T3_ALERT, classify(diag("NPE", "high", SMALL_PATCH), c, agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void hardlineNotShrinkableByConfig() {
        AutoFixProperties props = new AutoFixProperties();
        props.getGrading().setSensitivePackages("");
        AutoFixTierClassifier c = new AutoFixTierClassifier(props);
        AggregatedError a = agg(List.of("com.x.pay.Gateway.run(Gateway.java:88)"));
        assertEquals(Tier.T3_ALERT, c.classify(diag("NPE", "high", SMALL_PATCH), ctx(), a, Optional.empty()).tier());
    }

    // ==================== T2 人工核对(不自动交付) ====================

    @Test
    void t2ForContractCategory() {
        assertEquals(Tier.T2_REVIEW, classify(diag("CONTRACT", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForConcurrencyCategory() {
        assertEquals(Tier.T2_REVIEW, classify(diag("CONCURRENCY", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForBusinessCategory() {
        assertEquals(Tier.T2_REVIEW, classify(diag("BUSINESS", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForUnknownCategory() {
        assertEquals(Tier.T2_REVIEW, classify(diag("UNKNOWN", "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2WhenCategoryAbsentBackwardCompatible() {
        // 旧报告/模型未输出 category: 回落 UNKNOWN -> T2(保守)
        assertEquals(Tier.T2_REVIEW, classify(diag(null, "high", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForMediumConfidence() {
        assertEquals(Tier.T2_REVIEW, classify(diag("NPE", "medium", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForLowConfidence() {
        assertEquals(Tier.T2_REVIEW, classify(diag("NPE", "low", SMALL_PATCH), ctx(), agg(CLEAN_FRAMES)).tier());
    }

    @Test
    void t2ForRemoteCallInCodeSlice() {
        CodeContext c = ctx("demo-service", CLEAN_FILE, "thriftRpcClient.call(req);");
        TierDecision d = classify(diag("NPE", "high", SMALL_PATCH), c, agg(CLEAN_FRAMES));
        assertEquals(Tier.T2_REVIEW, d.tier());
        assertTrue(d.reasonText().contains("远程调用"));
    }

    @Test
    void t2ForDeepCallChain() {
        List<String> deep = List.of(
                "com.x.A.m(A.java:1)", "com.x.B.m(B.java:2)", "com.x.C.m(C.java:3)",
                "com.x.D.m(D.java:4)", "com.x.E.m(E.java:5)");
        assertEquals(Tier.T2_REVIEW, classify(diag("NPE", "high", SMALL_PATCH), ctx(), agg(deep)).tier());
    }

    @Test
    void t2ForRadiusEstimateExceeded() {
        String bigPatch = SMALL_PATCH
                + "--- a/src/main/java/com/x/F2.java\n+++ b/src/main/java/com/x/F2.java\n@@ -1,1 +1,2 @@\n ctx\n+a\n"
                + "--- a/src/main/java/com/x/F3.java\n+++ b/src/main/java/com/x/F3.java\n@@ -1,1 +1,2 @@\n ctx\n+a\n";
        TierDecision d = classify(diag("NPE", "high", bigPatch), ctx(), agg(CLEAN_FRAMES));
        assertEquals(Tier.T2_REVIEW, d.tier());
        assertTrue(d.reasonText().contains("文件数"));
    }

    @Test
    void t2ForNullDiagnosis() {
        assertEquals(Tier.T2_REVIEW, classifier.classify(null, ctx(), agg(CLEAN_FRAMES), Optional.empty()).tier());
    }

    // ==================== 开关与路径语义 ====================

    @Test
    void disabledFallsBackToT1() {
        AutoFixProperties props = new AutoFixProperties();
        props.getTier().setEnabled(false);
        AutoFixTierClassifier c = new AutoFixTierClassifier(props);
        // 关闭分级: 即使 SECURITY 类别也返回 T1(等价于不分级, 恢复原行为; 下游红线仍兜底)
        assertEquals(Tier.T1_AUTO, c.classify(diag("SECURITY", "low", null), ctx(), agg(CLEAN_FRAMES), Optional.empty()).tier());
    }

    @Test
    void tierPathMapping() {
        assertEquals("AUTO_DELIVER", Tier.T1_AUTO.path());
        assertEquals("DIAGNOSIS_ONLY", Tier.T2_REVIEW.path());
        assertEquals("ALERT_ONLY", Tier.T3_ALERT.path());
    }

    // ==================== helpers ====================

    private TierDecision classify(LlmDiagnosis d, CodeContext c, AggregatedError a) {
        return classifier.classify(d, c, a, Optional.empty());
    }

    private static LlmDiagnosis diag(String category, String confidence, String patch) {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("根因");
        d.setCategory(category);
        d.setConfidence(confidence);
        d.setPatch(patch);
        return d;
    }

    private static CodeContext ctx() {
        return ctx("demo-service", CLEAN_FILE, CLEAN_CODE);
    }

    private static CodeContext ctx(String repo, String file, String code) {
        return CodeContext.builder().repoName(repo)
                .slices(List.of(CodeContext.CodeSlice.builder()
                        .className("NotifyTask").file(file).methodName("run")
                        .startLine(80).code(code).lineMatched(true).build()))
                .build();
    }

    private static AggregatedError agg(List<String> frames) {
        ErrorEvent e = ErrorEvent.builder()
                .logstore("demo-service").file("NotifyTask.java").line(88)
                .exceptionType("java.lang.NullPointerException")
                .businessFrames(frames).timestamp(1L).build();
        return AggregatedError.ofReplay("fp", e, 1, 1L, 1L, "prod");
    }
}