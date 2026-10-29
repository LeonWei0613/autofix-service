package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实种子回归: 加载工程内 patterns/ 目录全部模式文件。
 *
 * 不用 @TempDir, 直接指向仓库里的种子——谁改坏一个模式文件(格式漂移/key 重复),
 * 这里立刻红, 而不是等到服务启动 fail-fast 才发现。V2.1 验收要求种子 ≥15 条,
 * 数量下限也在这里守住。
 */
class PatternLibrarySeedsTest {

    @Test
    void allSeedPatternsLoad() {
        AutoFixProperties props = new AutoFixProperties();
        // surefire 工作目录 = 工程根, location 默认 "patterns" 即仓库内目录
        PatternLibrary lib = new PatternLibrary(props);
        lib.load();
        assertTrue(lib.activeCount() >= 15, "种子模式须 ≥15 条, 实际 " + lib.activeCount());

        // 逐条校验种子内容完整性(标题/模板/key 可查), 而不只是数得出来
        int active = 0;
        for (Pattern p : lib.all()) {
            assertTrue(p.title() != null && !p.title().isBlank(), "title 缺失: " + p.key());
            assertTrue(!p.rootCauseTpl().isBlank() || !p.fixTpl().isBlank(), "模板全空: " + p.key());
            Optional<Pattern> hit = lib.byKey(p.key());
            if (p.retired()) {
                assertTrue(hit.isEmpty(), "RETIRED 不应可查: " + p.key());
            } else {
                assertTrue(hit.isPresent(), "ACTIVE 应可查: " + p.key());
                active++;
            }
        }
        assertEquals(lib.activeCount(), active);
    }
}
