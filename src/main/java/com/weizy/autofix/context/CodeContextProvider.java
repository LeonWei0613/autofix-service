package com.weizy.autofix.context;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.meta.DgateMetaClient;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.ErrorEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地代码上下文提供者: 堆栈业务帧 -> 仓库文件 -> 方法级切片。
 * 只读本地仓库工作副本; 版本取本地 HEAD(近似), 由下游工单指令按方法名兜底。
 */
@Slf4j
@Component
public class CodeContextProvider {

    private static final int SLICE_MAX_CHARS = 6000;
    private static final int FILE_MAX_CHARS = 400_000;

    private final AutoFixProperties props;
    private final DgateMetaClient dgateMetaClient;

    public CodeContextProvider(AutoFixProperties props, DgateMetaClient dgateMetaClient) {
        this.props = props;
        this.dgateMetaClient = dgateMetaClient;
    }

    public CodeContext build(FingerprintAggregator.AggregatedError agg) {
        ErrorEvent e = agg.getLast();
        CodeContext.CodeContextBuilder b = CodeContext.builder()
                .sqlText(e.getSqlText())
                .stackFrames(agg.callChain());

        // 仓库定位: 优先按包名服务段, 其次按 logstore 名
        String repo = locateRepo(e);
        if (repo == null) {
            log.warn("[{}] 未找到仓库映射, 跳过代码上下文", e.getLogstore());
            return b.totalChars(0).build();
        }
        Path repoPath = Path.of(props.getRepos().get(repo));
        b.repoName(repo).repoPath(repoPath.toString()).gitVersion(gitHead(repoPath));

        // 对调用链去重后的前 3 个类做方法切片, 预算内截断
        int budget = props.getLlm().getMaxInputChars();
        List<String> seenClasses = new ArrayList<>();
        List<CodeContext.CodeSlice> slices = new ArrayList<>();
        for (String frame : agg.callChain()) {
            if (slices.size() >= 3 || budget <= 500) {
                break;
            }
            String fqcnWithMethod = frame.contains("(") ? frame.substring(0, frame.indexOf('(')) : frame;
            int lastDot = fqcnWithMethod.lastIndexOf('.');
            if (lastDot < 0) {
                continue;
            }
            String method = fqcnWithMethod.substring(lastDot + 1);
            String fqcn = fqcnWithMethod.substring(0, lastDot);
            // 内部类: 文件取 $ 前的外部类
            String outerFqcn = fqcn.contains("$") ? fqcn.substring(0, fqcn.indexOf('$')) : fqcn;
            String simpleName = outerFqcn.substring(outerFqcn.lastIndexOf('.') + 1);
            if (seenClasses.contains(outerFqcn)) {
                continue;
            }
            seenClasses.add(outerFqcn);

            CodeContext.CodeSlice slice = sliceMethod(repoPath, outerFqcn, simpleName, method, frame);
            if (slice != null) {
                int len = slice.getCode().length();
                if (len > budget) {
                    slice.setCode(slice.getCode().substring(0, budget) + "\n// ...(上下文预算截断)");
                    len = budget;
                }
                slices.add(slice);
                budget -= len;
            }
        }
        b.slices(slices).totalChars(props.getLlm().getMaxInputChars() - budget);

        // SQL 类错误: dgate 实查表元数据(索引/行数/体积), 作为 LLM 诊断权威输入
        if (e.getSqlText() != null && !e.getSqlText().isBlank() && dgateMetaClient.enabled()) {
            List<CodeContext.TableMeta> metas = new ArrayList<>();
            for (String table : extractTables(e.getSqlText(), 2)) {
                dgateMetaClient.tableMeta(null, table).ifPresent(metas::add);
            }
            b.tableMetas(metas);
        }
        return b.build();
    }

    /** 从 SQL 提取表名(from/join 后的首词, 最多 max 张, 按出现序去重) */
    static List<String> extractTables(String sql, int max) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:from|join)\\s+([a-zA-Z_][a-zA-Z0-9_]*)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(sql);
        while (m.find() && out.size() < max) {
            String t = m.group(1);
            if (!out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 仓库定位: 包名第二段(com.xiaoluyy.<svc>) -> repos; 否则 logstore -> repos; 否则 null */
    String locateRepo(ErrorEvent e) {
        List<String> frames = e.getBusinessFrames();
        if (!frames.isEmpty()) {
            String frame = frames.get(0);
            String fqcn = frame.substring(0, frame.indexOf('('));
            String[] parts = fqcn.split("\\.");
            if (parts.length > 2 && props.getRepos().containsKey(parts[2])) {
                return parts[2];
            }
        }
        if (props.getRepos().containsKey(e.getLogstore())) {
            return e.getLogstore();
        }
        return null;
    }

    /** 定位类文件并抽取方法切片; 失败退化为堆栈行号附近窗口 */
    CodeContext.CodeSlice sliceMethod(Path repoPath, String outerFqcn, String simpleName, String method, String frame) {
        Path javaFile = repoPath.resolve("src/main/java")
                .resolve(outerFqcn.replace('.', '/').replace('$', '/') + ".java");
        if (!Files.exists(javaFile)) {
            // 内部类路径变体已由外层处理; 再按文件名兜底搜一层
            javaFile = findByName(repoPath, simpleName + ".java");
        }
        if (javaFile == null) {
            log.debug("类文件不存在: {}", outerFqcn);
            return null;
        }
        String content;
        try {
            if (Files.size(javaFile) > FILE_MAX_CHARS) {
                return null;
            }
            content = Files.readString(javaFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            log.warn("读取失败 {}: {}", javaFile, ex.getMessage());
            return null;
        }

        String[] lines = content.split("\n", -1);
        int stackLine = parseFrameLine(frame);

        // 1) 从堆栈行向上找方法声明
        int decl = findMethodDecl(lines, method, stackLine);
        // 2) 找不到则全文搜方法声明
        if (decl < 0) {
            decl = findMethodDecl(lines, method, -1);
        }
        String code;
        int startLine;
        if (decl >= 0) {
            int end = matchBrace(lines, decl);
            code = join(lines, decl, end);
            startLine = decl + 1;
        } else if (stackLine > 0 && stackLine <= lines.length) {
            int from = Math.max(0, stackLine - 16);
            int to = Math.min(lines.length, stackLine + 16);
            code = join(lines, from, to);
            startLine = from + 1;
        } else {
            return null;
        }
        if (code.length() > SLICE_MAX_CHARS) {
            code = code.substring(0, SLICE_MAX_CHARS) + "\n// ...(切片长度截断)";
        }

        String relPath = repoPath.relativize(javaFile).toString();
        return CodeContext.CodeSlice.builder()
                .className(simpleName)
                .file(relPath)
                .methodName(method)
                .startLine(startLine)
                .code(code)
                .build();
    }

    private Path findByName(Path repoPath, String fileName) {
        Path src = repoPath.resolve("src/main/java");
        if (!Files.exists(src)) {
            return null;
        }
        try (var stream = Files.walk(src)) {
            return stream.filter(p -> p.getFileName().toString().equals(fileName))
                    .findFirst().orElse(null);
        } catch (IOException ex) {
            return null;
        }
    }

    private static int parseFrameLine(String frame) {
        int p = frame.indexOf(".java:");
        if (p < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(frame.substring(p + 6, frame.indexOf(')', p)));
        } catch (Exception ex) {
            return -1;
        }
    }

    /** 方法声明行: 含 " methodName(" 且同行有 "(" 与 ")"/"{" 形态; hintLine>0 时从该行向上找 */
    private static int findMethodDecl(String[] lines, String method, int hintLine) {
        String needle = " " + method + "(";
        int from = hintLine > 0 ? hintLine - 1 : 0;
        for (int i = from; i >= 0; i--) {
            if (isMethodDecl(lines[i], needle)) {
                return i;
            }
            if (hintLine < 0) {
                break; // 全文模式走另一分支
            }
        }
        if (hintLine < 0) {
            return -1;
        }
        // 从 hint 向下也可能(行号在 lambda 内), 再全文搜
        for (int i = 0; i < lines.length; i++) {
            if (isMethodDecl(lines[i], needle)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isMethodDecl(String line, String needle) {
        String t = line.trim();
        return t.contains(needle)
                && !t.startsWith("at ")
                && !t.startsWith("//")
                && !t.startsWith("*")
                && (t.contains("public") || t.contains("private") || t.contains("protected") || t.contains("static"));
    }

    /** 从 decl 行开始配对大括号, 返回结束行号(不含) */
    private static int matchBrace(String[] lines, int decl) {
        int depth = 0;
        boolean opened = false;
        for (int i = decl; i < Math.min(lines.length, decl + 400); i++) {
            for (char c : lines[i].toCharArray()) {
                if (c == '{') {
                    depth++;
                    opened = true;
                } else if (c == '}') {
                    depth--;
                }
            }
            if (opened && depth <= 0) {
                return i + 1;
            }
        }
        return Math.min(lines.length, decl + 120);
    }

    private static String join(String[] lines, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    private String gitHead(Path repoPath) {
        try {
            Process p = new ProcessBuilder("git", "-C", repoPath.toString(),
                    "log", "-1", "--format=%h %ci").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return out.isEmpty() ? "unknown" : out;
        } catch (Exception ex) {
            return "unknown";
        }
    }
}
