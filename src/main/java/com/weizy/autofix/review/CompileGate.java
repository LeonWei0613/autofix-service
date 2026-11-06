package com.weizy.autofix.review;

import com.weizy.autofix.common.ProcessRunner;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 编译门禁: 在补丁所属模块里跑 mvn -q -f &lt;pom&gt; compile。
 *
 * 这是补丁质量最硬的机器判据——格式再漂亮的 diff, 编译不过就是废纸。
 * 编译错误的尾部输出(错误清单在尾部)作为 findings 进下一轮修订。
 *
 * JAVA_HOME 陷阱(实测): 本机 mvn 脚本在 JAVA_HOME 为空时会用 brew OpenJDK 26,
 * JDK26 下 Lombok 注解处理器静默失效, 满屏"找不到符号 log/builder()/getter"
 * ——与真实编译错误无法区分。防御: 显式传入 patch.java-home 配置;
 * 未配置时继承本进程 JAVA_HOME(服务本身必须跑在 JDK21 上, 这是一个已知成立的前提)。
 *
 * 模块定位(2026-11-06 修): 原先固定在 worktree 根跑 mvn, 而多模块仓库
 * (chat_service/order_service/data-service)根目录没有 pom.xml, 必然得到
 * "there is no POM in this directory"。该缺陷长期未暴露的原因是
 * patch.include-services 当时的全部成员恰好都是单模块的 cloud 系仓库;
 * 一扩到 xxx-service 风格仓库就 100% 命中(AF-20261106-425 回放实测)。
 * 具体规则见 resolveMavenTarget。
 */
@Slf4j
@Component
public class CompileGate implements Gate {

    private final AutoFixProperties props;

    public CompileGate(AutoFixProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "compile";
    }

    @Override
    public GateResult run(WorktreeContext ctx) {
        MavenTarget target = resolveMavenTarget(ctx.worktree(), ctx.patchText());
        if (!target.resolved()) {
            log.error("[{}] compile 判据失效: {}", ctx.afNo(), target.issue());
            return GateResult.infra("编译判据失效: " + target.issue());
        }
        Map<String, String> env = mavenEnv(props);
        // cwd 仍是 worktree(保证 mvn 读到同一份 settings/相对路径语义), 只用 -f 指 pom
        ProcessRunner.Out out = ProcessRunner.run(ctx.worktree(), env, null,
                props.getPatch().getCompileTimeoutSeconds(),
                "mvn", "-q", "-f", target.pom().get().toString(), "compile");
        if (out.ok()) {
            return GateResult.pass();
        }
        String detail = PatchGenerator.firstLines(out.tail(), 5);
        if (out.notExecuted()) {
            // 超时/mvn 未装/被中断: 判据没跑成, 补丁好坏无从得知。既不能放行,
            // 也不能当"编译不过"喂修订轮——环境问题改不出 diff, 只会白烧一轮 LLM
            log.error("[{}] mvn 未执行完成(超时/环境缺失): {}", ctx.afNo(), detail);
            return GateResult.infra("mvn 未执行完成(超时或 mvn 不可用, 非补丁问题): " + detail);
        }
        return GateResult.failOne("mvn compile 失败: " + detail);
    }

    /**
     * 定位本补丁该在哪个 pom 上跑 mvn(CompileGate/UnitTestGate 共用)。
     *
     * 三种仓库布局:
     * ① 单模块(cloud 系): 根目录有 pom.xml -> 用根, 与历史行为完全一致(零回归)
     * ② 多模块(chat_service/order_service/data-service): 根目录**没有** pom.xml,
     *    子模块(chat-thrift/chat-dubbo-api/chat-service)各带 pom -> 取补丁文件路径首段当模块名。
     *    实测 mvn -q -f chat-service/pom.xml compile 可独立通过(exit 0, &lt;150s):
     *    这些子模块依赖的是私服上的 RELEASE 版兄弟构件(chat-thrift:1.5.17-RELEASE),
     *    而不是兄弟 SNAPSHOT, 因此不需先在本地构建兄弟模块。
     * ③ 定位不出唯一模块(补丁跨模块 / 文件在根级 / 模块目录无 pom) -> 判据失效。
     *    绝不"随便挑一个模块编译": 挑错会得到"编译通过"的假绿, 那比失败危险得多。
     */
    static MavenTarget resolveMavenTarget(Path worktree, String patchText) {
        Path rootPom = worktree.resolve("pom.xml");
        if (Files.isRegularFile(rootPom)) {
            return MavenTarget.of(rootPom);
        }
        List<String> files = PatchGenerator.parseFiles(patchText);
        if (files.isEmpty()) {
            return MavenTarget.issue("仓库根目录无 pom.xml, 且补丁里解析不出目标文件(无 +++ b/ 行), 定位不到编译模块");
        }
        Set<String> modules = new LinkedHashSet<>();
        for (String file : files) {
            int slash = file.indexOf('/');
            if (slash <= 0) {
                return MavenTarget.issue("仓库根目录无 pom.xml, 而补丁文件 " + file + " 在根级, 推导不出模块目录");
            }
            modules.add(file.substring(0, slash));
        }
        if (modules.size() > 1) {
            return MavenTarget.issue("仓库根目录无 pom.xml 且补丁跨 " + modules.size() + " 个模块 " + modules
                    + ", 无聚合 pom 可一次编译(需人工分模块处理)");
        }
        String module = modules.iterator().next();
        Path modulePom = worktree.resolve(module).resolve("pom.xml");
        if (!Files.isRegularFile(modulePom)) {
            return MavenTarget.issue("仓库根目录无 pom.xml, 模块目录 " + module + " 下也没有 pom.xml(" + modulePom + ")");
        }
        return MavenTarget.of(modulePom);
    }

    /**
     * mvn 的执行目标。issue 非空即"定位失败", 其文本直接作为 infra finding 呈现给人工
     * ——必须说清"为何定位不到", 否则人只看到"环境故障"三个字仍不知道该改什么。
     */
    record MavenTarget(Optional<Path> pom, String issue) {

        static MavenTarget of(Path pom) {
            return new MavenTarget(Optional.of(pom), null);
        }

        static MavenTarget issue(String issue) {
            return new MavenTarget(Optional.empty(), issue);
        }

        boolean resolved() {
            return pom.isPresent();
        }
    }

    /** Maven 环境(CompileGate/UnitTestGate 共用): 显式 java-home 覆盖; 未配置则继承服务进程的 JAVA_HOME */
    static Map<String, String> mavenEnv(AutoFixProperties props) {
        String home = props.getPatch().getJavaHome();
        if (home == null || home.isBlank()) {
            return null;
        }
        return Map.of("JAVA_HOME", home);
    }
}
