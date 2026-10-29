package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模式文件解析与加载的核心语义测试(fail-fast 纪律必须有测试兜底,
 * 否则一个格式漂移就会让服务带着半套模式静默启动)。
 */
class PatternLibraryTest {

    @TempDir
    Path tmp;

    private static final String VALID = """
            ---
            pattern_key: NullPointerException#com.xiaoluyy.demo.OrderService#findById
            title: 订单查询判空缺失
            problem_type: NPE
            risk_level: SEMI
            verify_gates: compile,unit,meta
            status: ACTIVE
            ---

            # 订单查询判空缺失

            ## 根因模板
            findById 返回值未判空, 上游直接取字段触发 NPE。

            ## 修复模板
            返回处判空 + 上游 Optional 化, 优先改上游调用点。
            """;

    @Test
    void parseValidFile() {
        PatternLibrary lib = libraryWith(VALID);
        Pattern p = lib.parse(tmp.resolve("p.md"));
        assertEquals("NullPointerException#com.xiaoluyy.demo.OrderService#findById", p.key());
        assertEquals("NPE", p.problemType());
        assertEquals(Pattern.RiskLevel.SEMI, p.risk());
        assertEquals("订单查询判空缺失", p.title());
        assertEquals(3, p.verifyGates().size());
        assertTrue(p.rootCauseTpl().contains("未判空"));
        assertTrue(p.fixTpl().contains("Optional"));
        assertTrue(!p.retired());
    }

    @Test
    void defaultsWhenOptionalFieldsMissing() {
        PatternLibrary lib = libraryWith("""
                ---
                pattern_key: DupKeyException#com.x.A#run
                problem_type: DUP_KEY
                ---

                ## 根因模板
                唯一索引冲突。
                """);
        Pattern p = lib.parse(tmp.resolve("p.md"));
        assertEquals(Pattern.RiskLevel.SEMI, p.risk());
        assertEquals(3, p.verifyGates().size());
        assertEquals("", p.fixTpl());
    }

    @Test
    void loadRejectsDuplicatePatternKey() throws IOException {
        write("a.md", VALID);
        write("b.md", VALID.replace("title: 订单查询判空缺失", "title: 同key另一个文件"));
        PatternLibrary lib = libraryWith(VALID);
        IllegalStateException ex = assertThrows(IllegalStateException.class, lib::load);
        assertTrue(ex.getMessage().contains("重复"));
    }

    @Test
    void parseRejectsMissingFrontmatter() {
        PatternLibrary lib = libraryWith("# 没有前置 frontmatter 的文件\n\n## 根因模板\nx\n");
        assertThrows(IllegalStateException.class, () -> lib.parse(tmp.resolve("p.md")));
    }

    @Test
    void parseRejectsMissingRequiredFields() {
        PatternLibrary lib = libraryWith("""
                ---
                problem_type: NPE
                ---

                ## 根因模板
                x
                """);
        assertThrows(IllegalStateException.class, () -> lib.parse(tmp.resolve("p.md")));
    }

    @Test
    void parseRejectsBadRiskLevel() {
        PatternLibrary lib = libraryWith(VALID.replace("risk_level: SEMI", "risk_level: CRITICAL"));
        assertThrows(IllegalStateException.class, () -> lib.parse(tmp.resolve("p.md")));
    }

    @Test
    void parseRejectsKeyWithoutAnchor() {
        // 只有一个 # 号, 不满足 '异常类型#类全名#方法' 口径
        PatternLibrary lib = libraryWith(VALID.replace(
                "pattern_key: NullPointerException#com.xiaoluyy.demo.OrderService#findById",
                "pattern_key: NullPointerException#OrderService"));
        assertThrows(IllegalStateException.class, () -> lib.parse(tmp.resolve("p.md")));
    }

    @Test
    void retiredPatternNotMatched() {
        PatternLibrary lib = libraryWith(VALID.replace("status: ACTIVE", "status: RETIRED"));
        lib.load();
        Optional<Pattern> hit = lib.byKey("NullPointerException#com.xiaoluyy.demo.OrderService#findById");
        assertTrue(hit.isEmpty());
        assertEquals(1, lib.retiredCount());
    }

    @Test
    void sectionExtractsUntilNextHeading() {
        String body = "## 根因模板\n第一段。\n\n后续行。\n\n## 修复模板\n修这里。\n";
        assertEquals("第一段。\n\n后续行。", PatternLibrary.section(body, "根因模板"));
        assertEquals("修这里。", PatternLibrary.section(body, "修复模板"));
        assertEquals("", PatternLibrary.section(body, "不存在的章"));
    }

    /** 目录里只有一个内容可变的文件, 其余测试各自写自己的 */
    private PatternLibrary libraryWith(String content) {
        try {
            Files.writeString(tmp.resolve("p.md"), content);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        AutoFixProperties props = new AutoFixProperties();
        props.getPattern().setLocation(tmp.toString());
        return new PatternLibrary(props);
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(tmp.resolve(name), content);
    }
}
