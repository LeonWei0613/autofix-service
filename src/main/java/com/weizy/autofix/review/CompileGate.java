package com.weizy.autofix.review;

import com.weizy.autofix.common.ProcessRunner;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.patch.PatchGenerator;
import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 编译门禁: 在 worktree 里跑 mvn -q compile。
 *
 * 这是补丁质量最硬的机器判据——格式再漂亮的 diff, 编译不过就是废纸。
 * 编译错误的尾部输出(错误清单在尾部)作为 findings 进下一轮修订。
 *
 * JAVA_HOME 陷阱(实测): 本机 mvn 脚本在 JAVA_HOME 为空时会用 brew OpenJDK 26,
 * JDK26 下 Lombok 注解处理器静默失效, 满屏"找不到符号 log/builder()/getter"
 * ——与真实编译错误无法区分。防御: 显式传入 patch.java-home 配置;
 * 未配置时继承本进程 JAVA_HOME(服务本身必须跑在 JDK21 上, 这是一个已知成立的前提)。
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
        Map<String, String> env = mavenEnv(props);
        ProcessRunner.Out out = ProcessRunner.run(ctx.worktree(), env, null,
                props.getPatch().getCompileTimeoutSeconds(),
                "mvn", "-q", "compile");
        if (out.ok()) {
            return GateResult.pass();
        }
        // 超时/命令不存在不是"补丁编译不过", 但也不能放行——按 fail 处理进修订轮,
        // findings 里写清原因, 避免人看到"编译失败"误以为代码有语法错
        String detail = PatchGenerator.firstLines(out.tail(), 5);
        return GateResult.failOne("mvn compile 失败: " + detail);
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
