package com.weizy.autofix.pipeline;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.pipeline.GradingDecider.Grade;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分级判定核心语义测试: 红线兜底(硬编码不可缩) / 半径双闸 / AUTO_CANDIDATE 档。
 * 这些是"哪些补丁根本不该自动改"的边界——一条误判就是把支付/鉴权代码自动改上线,
 * 必须有测试钉死, 防后续重构悄悄放宽。
 */
class GradingDeciderTest {

    private final GradingDecider decider = new GradingDecider(new AutoFixProperties());

    @Test
    void redlineByPatternRisk() {
        Grade g = decider.decide(diff("src/main/java/com/x/NotifyTask.java"),
                Optional.of(pattern(Pattern.RiskLevel.REDLINE)));
        assertTrue(g.redline());
        assertTrue(g.reasons().get(0).contains("模式风险等级"));
    }

    @Test
    void redlineBySqlFile() {
        Grade g = decider.decide(diff("db/migrate/001.sql"), Optional.empty());
        assertTrue(g.redline());
        assertTrue(g.reasons().get(0).contains("SQL"));
    }

    @Test
    void redlineByThriftContract() {
        assertTrue(decider.decide(diff("rpc/api/Hello.thrift"), Optional.empty()).redline());
        assertTrue(decider.decide(diff("order-api/src/Foo.java"), Optional.empty()).redline());
    }

    @Test
    void redlineByBuildFile() {
        assertTrue(decider.decide(diff("pom.xml"), Optional.empty()).redline());
    }

    @Test
    void redlineByApplicationYml() {
        Grade g = decider.decide(diff("src/main/resources/application.yml"), Optional.empty());
        assertTrue(g.redline());
    }

    @Test
    void redlineByHardcodedSensitivePackage() {
        Grade g = decider.decide(diff("src/main/java/com/x/pay/Gateway.java"), Optional.empty());
        assertTrue(g.redline());
        assertTrue(g.reasons().get(0).contains("硬编码底线"));
    }

    @Test
    void hardlineNotShrinkableByConfig() {
        // 配置清空敏感清单, 硬编码底线仍生效——"配置可扩不可缩"是方案决策 2 的字面要求
        AutoFixProperties props = new AutoFixProperties();
        props.getGrading().setSensitivePackages("");
        GradingDecider d = new GradingDecider(props);
        Grade g = d.decide(diff("src/main/java/com/x/pay/Gateway.java"), Optional.empty());
        assertTrue(g.redline());
        assertTrue(g.reasons().get(0).contains("硬编码底线"));
    }

    @Test
    void configuredSensitivePackageExtendsHardline() {
        AutoFixProperties props = new AutoFixProperties();
        props.getGrading().setSensitivePackages("websocket,elasticjob");
        GradingDecider d = new GradingDecider(props);
        Grade g = d.decide(diff("src/main/java/com/x/websocket/Push.java"), Optional.empty());
        assertTrue(g.redline());
        assertTrue(g.reasons().get(0).contains("配置清单"));
    }

    @Test
    void segmentMatchDoesNotHitSubstringFalsePositive() {
        // "ExpireService" 不该命中 "pay" 片段: 按路径段匹配, 不是裸 substring
        Grade g = decider.decide(diff("src/main/java/com/x/ExpireService.java"), Optional.empty());
        assertFalse(g.redline());
        assertEquals("SEMI", g.grade());
    }

    @Test
    void semiWhenNoPatternMatch() {
        Grade g = decider.decide(diff("src/main/java/com/x/NotifyTask.java"), Optional.empty());
        assertEquals("SEMI", g.grade());
        assertTrue(g.patchEligible());
    }

    @Test
    void semiWhenFileRadiusExceeded() {
        Grade g = decider.decide(diff("a/F1.java", "a/F2.java", "a/F3.java", "a/F4.java"),
                Optional.of(pattern(Pattern.RiskLevel.AUTO_CANDIDATE)));
        assertEquals("SEMI", g.grade());
        assertTrue(g.reasons().get(0).contains("文件数"));
    }

    @Test
    void semiWhenLineRadiusExceeded() {
        Grade g = decider.decide(diffWithPlusLines(81), Optional.empty());
        assertEquals("SEMI", g.grade());
        assertTrue(g.reasons().stream().anyMatch(r -> r.contains("行数")));
    }

    @Test
    void autoCandidateWhenPatternDeclaresAndRadiusClean() {
        Grade g = decider.decide(diff("src/main/java/com/x/NotifyTask.java"),
                Optional.of(pattern(Pattern.RiskLevel.AUTO_CANDIDATE)));
        assertEquals("AUTO_CANDIDATE", g.grade());
        assertTrue(g.patchEligible());
        assertFalse(g.redline());
    }

    /** 每个文件 +1 行的合法 diff 骨架(文件名须避开敏感片段) */
    private static String diff(String... files) {
        return diffWithPlusLines(files, 1);
    }

    private static String diffWithPlusLines(int plus) {
        return diffWithPlusLines(new String[]{"src/main/java/com/x/NotifyTask.java"}, plus);
    }

    private static String diffWithPlusLines(String[] files, int plus) {
        StringBuilder sb = new StringBuilder();
        for (String f : files) {
            sb.append("--- a/").append(f).append('\n')
                    .append("+++ b/").append(f).append('\n')
                    .append("@@ -1,1 +1,").append(plus + 1).append("@@\n")
                    .append(" ctx\n");
            sb.append("+new\n".repeat(plus));
        }
        return sb.toString();
    }

    private static Pattern pattern(Pattern.RiskLevel risk) {
        return new Pattern("X#com.x.A#m", "测试模式", "NPE", "根因", "修复",
                risk, List.of(), false, null);
    }
}
