package com.weizy.autofix.review;

import com.weizy.autofix.patch.WorktreeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 安全扫描门禁(V2.2 第一版: 敏感关键词扫描; rd-security-expert CLI 接入位已留)。
 *
 * 只扫补丁**新增行**(+ 行): 修复不该引入新危险面; 存量危险代码不是本补丁的责任。
 * 命中即 redline——安全类问题没有"修订后放行"通道, 宁可误拦十条不可漏放一条。
 *
 * 规则是保守正则清单(命令执行/反射逃逸/SQL 拼接/弱密码学/敏感日志),
 * 每条都能被人肉复核(报命中行原文); 不是模糊的"AI 觉得危险"。
 * 将来接 rd-security-expert CLI: 在 run() 头部加"CLI 可用则委托, 否则降级本扫描"。
 */
@Slf4j
@Component
public class SecurityScanGate implements Gate {

    /** (规则说明, 正则)——顺序即报告展示顺序; Pattern.CASE_INSENSITIVE 统一后缀 */
    private static final List<RuleSpec> RULES = List.of(
            new RuleSpec("命令执行(注入面)", "Runtime\\.getRuntime\\(\\)\\.exec|new\\s+ProcessBuilder"),
            new RuleSpec("反射逃逸封装", "setAccessible\\(\\s*true\\s*\\)"),
            new RuleSpec("SQL 字符串拼接(注入面)",
                    "\\+\\s*(sql|sqlBuf|query|sqlStr)\\b|(sql|query|sqlStr)\\s*\\+\\s*[\"']"),
            new RuleSpec("弱密码学", "MessageDigest\\.getInstance\\(\\s*\"(MD5|SHA-1)\"|Cipher\\.getInstance\\(\\s*\"DES\""),
            new RuleSpec("随机数用于安全场景", "new\\s+Random\\(\\)|Math\\.random\\(\\)"),
            new RuleSpec("敏感凭证硬编码",
                    "(password|passwd|secret|apiKey|api_key|accessKey|token)\\s*=\\s*\"[^\"]{6,}\""),
            new RuleSpec("敏感信息进日志", "log\\.(info|warn|error|debug)\\([^)]*(password|idCard|idNumber|bankCard)"),
            new RuleSpec("异常吞噬", "catch\\s*\\([^)]*\\)\\s*\\{\\s*\\}")
    );

    private record RuleSpec(String label, String regex) {
    }

    @Override
    public String name() {
        return "security-scan";
    }

    @Override
    public GateResult run(WorktreeContext ctx) {
        List<String> hits = new ArrayList<>();
        String[] lines = ctx.patchText().split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!line.startsWith("+") || line.startsWith("+++")) {
                continue; // 只看新增行
            }
            String code = line.substring(1);
            for (RuleSpec rule : RULES) {
                if (Pattern.compile(rule.regex(), Pattern.CASE_INSENSITIVE).matcher(code).find()) {
                    // 行号带 L 前缀与行内容一起报, 人工可直接在 diff 里定位复核
                    hits.add("[" + rule.label() + "] 补丁第 " + (i + 1) + " 行: " + code.strip());
                }
            }
        }
        if (hits.isEmpty()) {
            return GateResult.pass();
        }
        return GateResult.redline(String.join("; ", hits));
    }
}
