package com.weizy.autofix.review;

import com.weizy.autofix.common.ProcessRunner;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 单测门禁: 只跑补丁涉及类的**对应测试**(-Dtest= 增量选择), 不跑全仓测试。
 *
 * 全仓 mvn test 是十分钟级动作且失败常与本补丁无关(存量测试腐烂),
 * 拿它当门禁等于每条工单都随机触发一次全仓消防演习。
 * 增量选择规则: 补丁改了 Foo.java -> 找 FooTest / *FooTest; 找不到
 * 相关测试不算失败(passWithNote)——"没写测试"是存量事实, 不该由本补丁背锅,
 * 编译门禁仍在兜底。
 *
 * 测试由绿变红(修复前能过的测试现在挂了)是方案标记 UNAUTO_FIXABLE 的信号,
 * 该信号由 ReviewPipeline 跨轮比对(本 gate 只报当前轮结果)。
 */
@Slf4j
@Component
public class UnitTestGate implements Gate {

    private final AutoFixProperties props;

    public UnitTestGate(AutoFixProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "unit-test";
    }

    @Override
    public GateResult run(WorktreeContext ctx) {
        List<String> testClasses = findTestClasses(ctx.worktree(), ctx.patchText());
        if (testClasses.isEmpty()) {
            return GateResult.passWithNote("补丁涉及类无对应测试类, 跳过单测门禁");
        }
        String pattern = String.join(",", testClasses);
        Map<String, String> env = CompileGate.mavenEnv(props);
        ProcessRunner.Out out = ProcessRunner.run(ctx.worktree(), env, null,
                props.getPatch().getTestTimeoutSeconds(),
                "mvn", "-q", "test", "-Dtest=" + pattern);
        if (out.ok()) {
            return GateResult.pass();
        }
        return GateResult.failOne("增量单测失败(-Dtest=" + pattern + "): "
                + PatchGenerator.firstLines(out.tail(), 5));
    }

    /** 从补丁目标文件(Java)推导对应测试类的**简名**清单(mvn -Dtest= 按简名匹配) */
    List<String> findTestClasses(Path worktree, String patchText) {
        List<String> out = new ArrayList<>();
        for (String file : PatchGenerator.parseFiles(patchText)) {
            if (!file.endsWith(".java")) {
                continue;
            }
            String simple = file.substring(file.lastIndexOf('/') + 1, file.length() - 5);
            String test = simple + "Test";
            if (existsIn(worktree, test + ".java") || existsIn(worktree, simple + "TestCase.java")) {
                out.add(test.isEmpty() ? simple : test);
            }
        }
        return out;
    }

    /** 在 worktree 的测试源码树里找同名文件(测试类与被测类通常不同包, 全树搜) */
    private boolean existsIn(Path worktree, String fileName) {
        try (Stream<Path> walk = Files.walk(worktree, 6)) {
            return walk.anyMatch(p -> p.getFileName() != null
                    && fileName.equals(p.getFileName().toString())
                    && p.toString().contains("src" + java.io.File.separator + "test"));
        } catch (IOException ex) {
            log.warn("测试类搜索失败 {}: {}", worktree, ex.getMessage());
            return false;
        }
    }
}
