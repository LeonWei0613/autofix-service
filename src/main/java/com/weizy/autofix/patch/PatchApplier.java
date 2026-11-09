package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 补丁应用(V2.2): 在 autofix 专用 worktree 上真正执行 git apply。
 *
 * 与 PatchGenerator 的 --check 分开成两个类, 是因为执行环境不同:
 * 预校验跑在主仓库(只读), 应用跑在 worktree(可写); 中间隔着 worktree 创建、
 * 分级判定两个决策点, 混在一起会让"校验过但没应用"这种状态无法表达。
 *
 * 应用失败是异常路径(预校验同树必然通过): 发生即说明 worktree 基线与预校验时不同,
 * 属于流程 bug 或并发干扰, 直接终止该工单的补丁链路。
 * "同树必然通过" 的前提是两边共用 PatchGenerator.applyArgs 拼参数——容错口径漂移
 * (比如只给预校验加了 --ignore-whitespace)会让这个前提失效, 变成每次都白建一次 worktree。
 */
@Slf4j
@Component
public class PatchApplier {

    private final AutoFixProperties props;

    public PatchApplier(AutoFixProperties props) {
        this.props = props;
    }

    /** @return 失败原因; null = 应用成功 */
    public String apply(Path worktree, String patchText) {
        GitCommand.Out out = GitCommand.runStdin(worktree, patchText,
                props.getPatch().getGitTimeoutSeconds(),
                PatchGenerator.applyArgs(false, props.getPatch().isApplyIgnoreWhitespace()));
        if (out.ok()) {
            return null;
        }
        String reason = PatchGenerator.firstLines(out.tail(), 5);
        log.error("补丁应用失败(worktree={}): {}", worktree, reason);
        return reason;
    }
}
