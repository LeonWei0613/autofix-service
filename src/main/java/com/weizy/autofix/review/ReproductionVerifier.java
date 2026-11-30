package com.weizy.autofix.review;

import com.weizy.autofix.common.ProcessRunner;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.patch.PatchApplier;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 复现先行门(可信度硬闸): 用"复现测试红→绿"的客观证据证明补丁真的修了 bug,
 * 而不是让模型自评"我修好了"。对齐业界 TwinFix/SapFix 的两条原则:
 * ① reproduce before fix(没有稳定失败测试就不认修复); ② 验证由实际执行判定, 不由修复者自评。
 *
 * <h2>证据链</h2>
 * <ol>
 *   <li>从补丁文件确定性推导复现测试坐标(同模块同包, src/test/java, 类名+ReproTest);</li>
 *   <li>LLM 只写测试代码(不让它选路径, 选错模块 mvn 跑不到);</li>
 *   <li><b>绿检</b>: 带修复跑 mvn test, 必须通过;</li>
 *   <li><b>红检</b>: 用 {@code git checkout HEAD -- <修复文件>} 精确撤掉修复(保留未跟踪的复现测试),
 *       再跑 mvn test, 必须失败——证明测试确实捕获了 bug;</li>
 *   <li>还原修复 + 清理复现测试, worktree 回到验证前状态, 交付链路不受影响。</li>
 * </ol>
 *
 * <h2>为什么红检不用 WorktreeManager.reset</h2>
 * reset 会 {@code clean -fd} 连未跟踪文件一起删, 会把刚写进去的复现测试也删掉。
 * 红检只需要撤掉修复(已跟踪文件的改动), 保留复现测试(未跟踪新文件), 故用精确 checkout。
 *
 * <h2>降级语义</h2>
 * verified=false(绿检/红检任一不成立) → T1 降级 T2, 不自动交付;
 * infraFailed(mvn 跑不成/定位不到模块) → 判据失效, 同样不自动交付(无证据不放行), 但归因是工具链不是补丁。
 */
@Slf4j
@Component
public class ReproductionVerifier {

    private final AutoFixProperties props;
    private final LlmClient llmClient;
    private final PatchApplier applier;

    public ReproductionVerifier(AutoFixProperties props, LlmClient llmClient, PatchApplier applier) {
        this.props = props;
        this.llmClient = llmClient;
        this.applier = applier;
    }

    /** 复现测试坐标(由补丁文件确定性推导, 非模型选择) */
    public record TestCoords(String testFile, String testClass, String packageName) {
    }

    /**
     * @param verified      红→绿证据成立(绿检通过 且 红检确认)
     * @param redConfirmed  撤掉修复后测试失败(bug 被复现)
     * @param greenConfirmed 带修复后测试通过(修复生效)
     * @param infraFailed   判据失效(mvn 跑不成/模块定位失败/撤销失败), 补丁未被否定
     * @param detail        证据/原因摘要(进报告)
     * @param testCode      复现测试源码(进报告留痕, 供人工复核)
     */
    public record ReproductionResult(boolean verified, boolean redConfirmed, boolean greenConfirmed,
                                     boolean infraFailed, String testFile, String testClass,
                                     String detail, String testCode) {

        static ReproductionResult verified(TestCoords c, String code, String detail) {
            return new ReproductionResult(true, true, true, false, c.testFile(), c.testClass(), detail, code);
        }

        static ReproductionResult failed(String detail) {
            return new ReproductionResult(false, false, false, false, null, null, detail, null);
        }

        static ReproductionResult infra(String detail) {
            return new ReproductionResult(false, false, false, true, null, null, detail, null);
        }
    }

    /**
     * 在已应用修复并通过审查的 worktree 上执行复现验证。
     * 无论成败, finally 都还原修复并清理复现测试, 保证 worktree 回到验证前状态。
     */
    public ReproductionResult verify(WorktreeContext ctx) {
        String patch = ctx.patchText();
        List<String> javaFiles = PatchGenerator.parseFiles(patch).stream()
                .filter(f -> f.endsWith(".java")).toList();
        if (javaFiles.isEmpty()) {
            return ReproductionResult.failed("补丁无 Java 文件, 无法定位复现测试");
        }
        TestCoords coords = deriveTestCoords(javaFiles.get(0));
        if (coords == null) {
            return ReproductionResult.failed("非标准 src/main/java 布局, 无法推导复现测试坐标: " + javaFiles.get(0));
        }
        CompileGate.MavenTarget target = CompileGate.resolveMavenTarget(ctx.worktree(), patch);
        if (!target.resolved()) {
            return ReproductionResult.infra("复现判据失效: " + target.issue());
        }

        String source = readFile(ctx.worktree().resolve(javaFiles.get(0)));
        Optional<String> code = llmClient.generateReproTest(
                ctx.diagnosis(), patch, source, coords.testClass(), coords.packageName());
        if (code.isEmpty()) {
            return ReproductionResult.failed("LLM 未产出合契约的复现测试(无法客观验证, 降级人工)");
        }

        Path testPath = ctx.worktree().resolve(coords.testFile());
        var env = CompileGate.mavenEnv(props);
        int timeout = props.getReproduction().getTestTimeoutSeconds();
        String pom = target.pom().get().toString();
        boolean fixReverted = false;
        try {
            Files.createDirectories(testPath.getParent());
            Files.writeString(testPath, code.get(), StandardCharsets.UTF_8);

            // 绿检: 带修复跑, 必须通过
            ProcessRunner.Out green = runTest(ctx.worktree(), env, pom, coords.testClass(), timeout);
            if (green.notExecuted()) {
                return ReproductionResult.infra("复现测试 mvn 未执行完成(绿检, 非补丁问题): "
                        + PatchGenerator.firstLines(green.tail(), 5));
            }
            if (!green.ok()) {
                return ReproductionResult.failed("修复后复现测试仍未通过(绿检失败, 补丁可能未对症): "
                        + PatchGenerator.firstLines(green.tail(), 5));
            }

            // 红检: 精确撤掉修复(保留未跟踪复现测试), 必须失败
            GitCommand.Out co = GitCommand.run(ctx.worktree(), props.getPatch().getGitTimeoutSeconds(),
                    checkoutArgs(javaFiles));
            if (!co.ok()) {
                return ReproductionResult.infra("撤销修复失败(红检无法进行): "
                        + PatchGenerator.firstLines(co.tail(), 3));
            }
            fixReverted = true;
            ProcessRunner.Out red = runTest(ctx.worktree(), env, pom, coords.testClass(), timeout);
            if (red.notExecuted()) {
                return ReproductionResult.infra("复现测试 mvn 未执行完成(红检, 非补丁问题): "
                        + PatchGenerator.firstLines(red.tail(), 5));
            }
            if (red.ok()) {
                return ReproductionResult.failed("撤掉修复后复现测试仍通过(红检失败, 测试未捕获 bug)");
            }
            log.info("[{}] 复现门通过: 红→绿证据成立 ({})", ctx.afNo(), coords.testClass());
            return ReproductionResult.verified(coords, code.get(),
                    "复现测试红→绿证据成立: 无修复跑红(复现 bug), 有修复跑绿(修复生效)");
        } catch (Exception ex) {
            log.error("[{}] 复现门执行异常: {}", ctx.afNo(), ex.getMessage(), ex);
            return ReproductionResult.infra("复现门执行异常: " + ex.getMessage());
        } finally {
            if (fixReverted) {
                String err = applier.apply(ctx.worktree(), patch);
                if (err != null) {
                    log.error("[{}] 复现门还原修复失败(需人工检查 worktree): {}", ctx.afNo(), err);
                }
            }
            deleteQuietly(testPath);
        }
    }

    private ProcessRunner.Out runTest(Path worktree, java.util.Map<String, String> env,
                                      String pom, String testClass, int timeout) {
        return ProcessRunner.run(worktree, env, null, timeout,
                "mvn", "-q", "-f", pom, "test", "-Dtest=" + testClass);
    }

    /** git checkout HEAD -- <修复文件>: 只还原已跟踪的修复改动, 不动未跟踪的复现测试 */
    private static String[] checkoutArgs(List<String> javaFiles) {
        List<String> args = new ArrayList<>(List.of("checkout", "HEAD", "--"));
        args.addAll(javaFiles);
        return args.toArray(new String[0]);
    }

    /**
     * 从补丁目标文件推导复现测试坐标: 同模块同包, src/main/java → src/test/java, 类名+ReproTest。
     * 非标准布局(无 src/main/java/)返回 null。纯函数, 便于单测。
     */
    static TestCoords deriveTestCoords(String file) {
        String marker = "src/main/java/";
        int idx = file.indexOf(marker);
        if (idx < 0 || !file.endsWith(".java")) {
            return null;
        }
        String modulePrefix = file.substring(0, idx);
        String rel = file.substring(idx + marker.length());
        int slash = rel.lastIndexOf('/');
        String pkgPath = slash < 0 ? "" : rel.substring(0, slash + 1);
        String className = rel.substring(slash + 1, rel.length() - 5);
        if (className.isBlank()) {
            return null;
        }
        String pkg = pkgPath.isEmpty() ? "" : pkgPath.substring(0, pkgPath.length() - 1).replace('/', '.');
        String testClass = className + "ReproTest";
        String testFile = modulePrefix + "src/test/java/" + pkgPath + testClass + ".java";
        return new TestCoords(testFile, testClass, pkg);
    }

    private static String readFile(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
        } catch (Exception ex) {
            return "";
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (Exception ex) {
            log.warn("复现测试清理失败(残留不影响交付, 人工可清): {} {}", p, ex.getMessage());
        }
    }
}