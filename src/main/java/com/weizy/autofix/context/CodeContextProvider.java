package com.weizy.autofix.context;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.meta.DgateMetaClient;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.StackFrames;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 本地代码上下文提供者: 堆栈业务帧 -> 仓库文件 -> 方法级切片。
 *
 * 代码一律按配置的 git 引用(默认 master)用只读命令取内容, 而不是直读工作区:
 * 生产跑 master 而本地工作副本常停在功能分支, 直读会造成行号漂移与方法体不一致;
 * 文件路径从 git 索引里拿, 因此多模块仓库(order-service/src/main/java/...)同样能定位。
 * 全程只读(ls-tree/show/log), 不切分支、不 pull、不干扰本地开发。
 */
@Slf4j
@Component
public class CodeContextProvider {

    private static final int SLICE_MAX_CHARS = 6000;
    private static final int FILE_MAX_CHARS = 400_000;
    private static final int GIT_TIMEOUT_SECONDS = 20;
    /** 工作区兜底搜索的深度上限(跳过 target/.git 后的目录层数) */
    private static final int WALK_MAX_DEPTH = 12;
    /** 自动纳入候选的最新 release 分支数 */
    private static final int RELEASE_CANDIDATES = 3;

    private final AutoFixProperties props;
    private final DgateMetaClient dgateMetaClient;
    private final RequestContextFetcher requestContextFetcher;
    /** "repoPath|ref" -> git 索引文件清单(空清单也缓存, 避免重复起进程) */
    private final Map<String, List<String>> treeCache = new ConcurrentHashMap<>();

    public CodeContextProvider(AutoFixProperties props, DgateMetaClient dgateMetaClient,
                               RequestContextFetcher requestContextFetcher) {
        this.props = props;
        this.dgateMetaClient = dgateMetaClient;
        this.requestContextFetcher = requestContextFetcher;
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
        // 版本择优 + 切片一次完成: 生产未必跑 master(order-service 实测跑未合回主干的
        // release 分支), 而且单帧验证不够——部分类在两版本间未变(如 PaymentCoreServiceImpl:424),
        // 只验首帧会误选 master。故对前 3 个业务帧计分, 全对上的引用才标 lineVerified。
        List<Frame> frames = distinctFrames(agg.callChain(), 3);
        RefSelection sel = selectRef(repoPath, repo, frames);
        b.repoName(repo).repoPath(repoPath.toString())
                .gitVersion(sel.version())
                .lineVerified(sel.lineVerified());

        // 选中引用已算好的切片按预算截断(不重复跑 git show)
        int budget = props.getLlm().getMaxInputChars();
        // 业务帧切片之外再补一段「ERROR 记录点」(见 sliceLogSite): 全局异常处理器这类
        // **捕获方**不在异常堆栈里, 只靠业务帧会系统性漏掉真正要改的那个文件。
        // 追加在末尾而不是插到最前: 帧序就是栈序(抛出点在前), 对真业务 bug 而言
        // 抛出点优先级更高, 不该被记录点挤掉; 预算真不够时舍弃的是最外层调用帧。
        List<CodeContext.CodeSlice> candidates =
                appendLogSite(sel.slices(), sliceLogSite(repoPath, sel.ref(), gitTree(repoPath, sel.ref()), e));
        // gitTree 有 treeCache, 上面重复调用是缓存命中, 不会再跑一次 ls-tree
        List<CodeContext.CodeSlice> slices = new ArrayList<>();
        for (CodeContext.CodeSlice slice : candidates) {
            if (budget <= 500) {
                break;
            }
            int len = slice.getCode().length();
            if (len > budget) {
                slice.setCode(slice.getCode().substring(0, budget) + "\n// ...(上下文预算截断)");
                len = budget;
            }
            slices.add(slice);
            budget -= len;
        }
        b.slices(slices).totalChars(props.getLlm().getMaxInputChars() - budget);

        // SQL 类错误: dgate 实查表元数据(索引/行数/体积), 作为 LLM 诊断权威输入
        if (e.getSqlText() != null && !e.getSqlText().isBlank() && dgateMetaClient.enabled()) {
            List<CodeContext.TableMeta> metas = new ArrayList<>();
            for (String table : extractTables(e.getSqlText(), 2)) {
                // 传 logstore: 库由候选序自动定位(一个服务常跨多库, 写死默认库会查不到表)
                dgateMetaClient.tableMeta(table, e.getLogstore()).ifPresent(metas::add);
            }
            b.tableMetas(metas);
        }

        // HTTP 入口错误: 按 logId 反查同请求上下文(入参 + 执行时间线)。
        // 与上面的 dgate 元数据同一模式: 查到就加一块证据, 查不到就整块不出现。
        // 无 logId(定时任务/MQ/线程池)时 fetch 内部直接返回 empty, 行为与接入前一致。
        requestContextFetcher.fetch(e).ifPresent(b::requestContext);
        return b.build();
    }

    /** 代码版本选择结果(已附带该引用下算好的切片); ref=null 表示无可用引用, 已回退工作区 */
    record RefSelection(String ref, String version, boolean lineVerified, List<CodeContext.CodeSlice> slices) {
    }

    /** 堆栈帧解析结果 */
    record Frame(String outerFqcn, String simpleName, String method, int line) {
    }

    /**
     * 在候选 git 引用里择优: 对每个业务帧看"堆栈行号是否落在该方法体行区间内", 按命中数计分,
     * 分高者胜(全命中则提前结束)。同时产出该引用下的切片, 避免选定后重复读文件。
     * 全候选都不是全命中时, lineVerified=false, 由报告/卡片/prompt 显式标注版本存疑。
     */
    RefSelection selectRef(Path repoPath, String repo, List<Frame> frames) {
        List<String> refs = candidateRefs(repoPath, repo);
        RefSelection best = null;
        int bestMatched = -1;
        int bestChecked = -1;
        for (String ref : refs) {
            List<String> tree = gitTree(repoPath, ref);
            if (tree == null) {
                log.debug("[{}] 候选引用 {} 不可用(本地无此引用/未 fetch?)", repo, ref);
                continue;
            }
            List<CodeContext.CodeSlice> slices = new ArrayList<>();
            int matched = 0;
            for (Frame f : frames) {
                CodeContext.CodeSlice s = sliceMethod(repoPath, ref, tree, f);
                if (s != null) {
                    slices.add(s);
                    if (s.isLineMatched()) {
                        matched++;
                    }
                }
            }
            // checked = 本仓库里真能定位到源码的帧数。外部依赖类(如 xiaolu_common 的
            // RedisServiceImpl)不在此仓库, 无法参与版本判别, 不计入分母,
            // 否则明明版本对得上也会被误报为"行号未对上"
            int checked = slices.size();
            boolean verified = checked > 0 && matched == checked;
            if (matched > bestMatched || (matched == bestMatched && checked > bestChecked)) {
                bestMatched = matched;
                bestChecked = checked;
                best = new RefSelection(ref, gitVersion(repoPath, ref), verified, slices);
            }
            // 所有业务帧都对上 = 不可能更好, 提前结束
            if (!frames.isEmpty() && matched == frames.size()) {
                log.info("[{}] 代码版本定为 {} ({} 个业务帧行号全对上)", repo, best.version(), matched);
                return best;
            }
        }
        if (best != null) {
            log.info("[{}] 代码版本取 {} (行号对上 {}/{} 帧, 版本校验={})",
                    repo, best.version(), Math.max(bestMatched, 0), Math.max(bestChecked, 0), best.lineVerified());
            return best;
        }
        log.warn("[{}] 无可用 git 引用(候选={}), 代码切片回退工作区文件", repo, refs);
        List<CodeContext.CodeSlice> slices = new ArrayList<>();
        for (Frame f : frames) {
            CodeContext.CodeSlice s = sliceMethod(repoPath, null, null, f);
            if (s != null) {
                slices.add(s);
            }
        }
        return new RefSelection(null, gitVersion(repoPath, null), false, slices);
    }

    /** 调用链按外部类去重后的前 max 个帧(与切片粒度一致) */
    static List<Frame> distinctFrames(List<String> callChain, int max) {
        List<Frame> out = new ArrayList<>();
        if (callChain == null) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : callChain) {
            if (out.size() >= max) {
                break;
            }
            Frame f = parseFrame(raw);
            if (f != null && seen.add(f.outerFqcn())) {
                out.add(f);
            }
        }
        return out;
    }

    /**
     * 候选 git 引用(按优先级): refs.<repo> 或全局 git.ref(可逗号分隔多个) -> 最新的若干 origin/release/*。
     * release 分支名每次发布都变且可能尚未合回主干, 写死会静默过期, 故自动枚举 + 行号证据择优。
     */
    List<String> candidateRefs(Path repoPath, String repo) {
        List<String> out = new ArrayList<>();
        String raw = props.getGit().getRefs().get(repo);
        if (raw == null || raw.isBlank()) {
            raw = props.getGit().getRef();
        }
        if (raw != null) {
            for (String r : raw.split(",")) {
                addRef(out, r);
            }
        }
        String releases = git(repoPath, "for-each-ref", "--sort=-committerdate",
                "--count=" + RELEASE_CANDIDATES, "--format=%(refname:short)", "refs/remotes/origin/release");
        if (releases != null) {
            for (String r : releases.split("\n")) {
                addRef(out, r);
            }
        }
        return out;
    }

    private static void addRef(List<String> out, String ref) {
        if (ref != null && !ref.isBlank() && !out.contains(ref.trim())) {
            out.add(ref.trim());
        }
    }

    /**
     * 解析堆栈帧 com.x.Y.method(Y.java:123) -> 外部类全名/简名/方法名/行号。
     * 解析逻辑与指纹锚点、豁免规则共用 StackFrames, 不在此处再写一份(口径分叉过就会静默错位)。
     */
    static Frame parseFrame(String frame) {
        StackFrames.Parsed p = StackFrames.parse(frame);
        return p == null ? null : new Frame(p.outerFqcn(), p.simpleName(), p.method(), p.line());
    }

    /**
     * 从 SQL 提取表名(from/join/into/update 后的首词, 最多 max 张, 按出现序去重)。
     * public: 豁免规则的 SQL_TABLE 粒度复用同一套提取逻辑, 不另写一份正则。
     */
    public static List<String> extractTables(String sql, int max) {
        if (sql == null || sql.isBlank()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                // 覆盖 select/insert/update/delete; 只匹配 from|join 会漏掉写操作类 SQL 的主表
                .compile("(?:from|join|into|update)\\s+([a-zA-Z_][a-zA-Z0-9_]*)", java.util.regex.Pattern.CASE_INSENSITIVE)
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
    CodeContext.CodeSlice sliceMethod(Path repoPath, String ref, List<String> tree, Frame f) {
        String outerFqcn = f.outerFqcn();
        String simpleName = f.simpleName();
        String method = f.method();
        Source src = readSource(repoPath, ref, tree, outerFqcn, simpleName);
        if (src == null) {
            log.debug("类源码未定位到: {}", outerFqcn);
            return null;
        }
        String content = src.content();

        String[] lines = content.split("\n", -1);
        int stackLine = f.line();

        // 1) 从堆栈行向上找方法声明
        int decl = findMethodDecl(lines, method, stackLine);
        // 2) 找不到则全文搜方法声明
        if (decl < 0) {
            decl = findMethodDecl(lines, method, -1);
        }
        String code;
        int startLine;
        // 行号对得上才算版本已校验; 走堆栈行号附近窗口的兜底分支不算(区间是凑出来的)
        boolean lineMatched = false;
        if (decl >= 0) {
            int end = matchBrace(lines, decl);
            code = join(lines, decl, end);
            startLine = decl + 1;
            lineMatched = stackLine >= startLine && stackLine <= end;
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

        String relPath = src.relPath();
        return CodeContext.CodeSlice.builder()
                .className(simpleName)
                .file(relPath)
                .methodName(method)
                .startLine(startLine)
                .code(code)
                .lineMatched(lineMatched)
                .build();
    }

    /** 源码定位结果: 仓库内相对路径 + 文件内容 */
    private record Source(String relPath, String content) {
    }

    /**
     * 把记录点切片追加到业务帧切片末尾, 按仓库内相对路径去重。
     * 返回新列表而不改入参: sel.slices() 是 selectRef 算好的结果, 原地改会让
     * 「哪些帧参与了版本计分」与「哪些切片进了 prompt」两个集合静默分叉。
     *
     * 去重必要: 当日志记录点本身就是业务帧之一(常见于业务类自己 catch 后打 ERROR),
     * 不去重会把同一个文件切两遍, 白占 token 预算还可能挤掉真正的抛出点。
     */
    static List<CodeContext.CodeSlice> appendLogSite(List<CodeContext.CodeSlice> frames,
                                                     CodeContext.CodeSlice logSite) {
        if (logSite == null) {
            return frames;
        }
        boolean alreadySliced = frames.stream()
                .anyMatch(s -> logSite.getFile() != null && logSite.getFile().equals(s.getFile()));
        if (alreadySliced) {
            return frames;
        }
        List<CodeContext.CodeSlice> out = new ArrayList<>(frames);
        out.add(logSite);
        // 追加与否必须可从日志判定: 它直接决定了模型能不能给出 diff,
        // 不打这行就只能从报告的切片数反推, 而报告不会告诉你「为何没切到 handler」
        log.info("追加 ERROR 记录点切片: {} 从第 {} 行起(不在异常堆栈内, 不参与版本计分)",
                logSite.getFile(), logSite.getStartLine());
        return out;
    }

    /**
     * ERROR 日志记录点切片。**不参与版本计分**, 由 build() 追加在业务帧切片之后。
     *
     * <h3>为什么需要它</h3>
     * 业务帧来自**异常的堆栈**, 而堆栈是抛出那一刻的快照 —— 捕获并打 ERROR 的那段代码
     * 根本不在里面。全局异常处理器(@RestControllerAdvice)是最典型的形态: 堆栈全是 Spring
     * 参数绑定与 Filter, 真正要改的 handler 一行都切不到。
     *
     * 实测 AF-20261117-294(cloudonlineapi, MissingServletRequestParameterException):
     * 只切到 LoginFilter / RequestFilter 两段, 模型拿不到 CloudOnlineApiExceptionHandler 源码,
     * 按 system 第 7 条契约(diff 路径必须逐字照抄切片标题里给出的相对路径)只能把顶层 patch
     * 留空 —— 补丁链路 ABORTED「LLM 未产出 patch 字段」。那是**契约正确生效**, 不是模型偷懒。
     *
     * 影响面(2026-11-17 台账实测): location 落在 *ExceptionHandler 的非归档工单 19/180 ≈ 11%,
     * 当日 6 张新单里占 3 张。这一类此前**结构上**就出不了补丁, 与模型能力无关。
     *
     * <h3>为什么不能塞进 selectRef 计分</h3>
     * 记录点的方法名未知(日志只给「文件:行号」), 只能按行号取窗口, lineMatched 恒为 false;
     * 而 selectRef 的 verified 要求「定位到源码的帧全部对上」。把它混进去会让这类工单永远
     * 拿不到 lineVerified —— 那是 PASSED 唯一的客观闸(`06c969c` 引入), 结果是补丁永远过不了
     * 审查, 比现在的 ABORTED 更糟。
     *
     * @return 定位不到源码(或事件没带文件/行号)时返回 null, 调用方按原样只用业务帧切片
     */
    CodeContext.CodeSlice sliceLogSite(Path repoPath, String ref, List<String> tree, ErrorEvent e) {
        if (e == null || e.getFile() == null || e.getFile().isBlank() || e.getLine() <= 0) {
            return null;
        }
        String simpleName = e.getFile().trim().replaceFirst("\\.java$", "");
        // logger 是缩写全名(c.x.c.c.e.h.CloudOnlineApiExceptionHandler), 按它拼出的路径必然
        // 匹配不上, 于是 locateInTree 自然落到「按简名找、优先 /src/main/java/」那一档——正是想要的。
        // 不能拿 simpleName 当 outerFqcn: 那一档不校验 src/main/java, 同名文件在多模块仓库里会切错。
        String outerFqcn = (e.getLogger() == null || e.getLogger().isBlank()) ? simpleName : e.getLogger().trim();
        Source src = readSource(repoPath, ref, tree, outerFqcn, simpleName);
        if (src == null) {
            return null;
        }
        String[] lines = src.content().split("\n", -1);
        String code;
        int startLine;
        if (src.content().length() <= SLICE_MAX_CHARS) {
            // 整文件优先: 记录点常见于全局处理器, 修复往往要**同时动 import 与方法体**,
            // 只给行号附近 ±16 行看不到 import 段, 模型产出的 diff 会缺 import 而编译不过。
            // 89 行的 CloudOnlineApiExceptionHandler 约 3KB, 远低于 6000 上限。
            code = src.content();
            startLine = 1;
        } else if (e.getLine() <= lines.length) {
            // 文件太大给不了全文: 退回与 sliceMethod 兜底同宽的窗口, 至少保证记录点本身在切片里
            int from = Math.max(0, e.getLine() - 16);
            int to = Math.min(lines.length, e.getLine() + 16);
            code = join(lines, from, to);
            startLine = from + 1;
        } else {
            return null;
        }
        if (code.length() > SLICE_MAX_CHARS) {
            code = code.substring(0, SLICE_MAX_CHARS) + "\n// ...(切片长度截断)";
        }
        return CodeContext.CodeSlice.builder()
                .className(simpleName)
                .file(src.relPath())
                // 不是真方法名, 是给人和模型看的来源标注: 这一段是「谁把这件事记成 ERROR」,
                // 与上面按堆栈帧切出来的方法切片性质不同, 混着标会让模型误判改动点
                .methodName("(ERROR 记录点, 非堆栈帧)")
                .startLine(startLine)
                .code(code)
                .lineMatched(false)
                .build();
    }

    /**
     * 读类源码: 优先 git show <ref>:<path>(与生产版本一致, 且天然支持多模块路径),
     * 引用不可用或未命中时按配置回退工作区文件。
     */
    Source readSource(Path repoPath, String ref, List<String> tree, String outerFqcn, String simpleName) {
        if (tree != null) {
            String rel = locateInTree(tree, outerFqcn, simpleName);
            if (rel != null) {
                String content = git(repoPath, "show", ref + ":" + rel);
                if (content == null) {
                    log.warn("git show {}:{} 失败, 该类无代码切片", ref, rel);
                    return null;
                }
                if (content.length() > FILE_MAX_CHARS) {
                    return null;
                }
                return new Source(rel, content);
            }
        }
        if (!props.getGit().isFallbackToWorktree()) {
            return null;
        }
        Path file = repoPath.resolve("src/main/java")
                .resolve(outerFqcn.replace('.', '/').replace('$', '/') + ".java");
        if (!Files.exists(file)) {
            // 多模块仓库 src/main/java 不在根目录, 按文件名搜一层
            file = findByName(repoPath, simpleName + ".java");
        }
        if (file == null) {
            return null;
        }
        try {
            if (Files.size(file) > FILE_MAX_CHARS) {
                return null;
            }
            return new Source(repoPath.relativize(file).toString(),
                    Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            log.warn("读取失败 {}: {}", file, ex.getMessage());
            return null;
        }
    }

    /** git 索引里定位类文件: 先按全限定名后缀, 再按文件名(优先 src/main/java 下的) */
    static String locateInTree(List<String> paths, String outerFqcn, String simpleName) {
        String suffix = outerFqcn.replace('.', '/').replace('$', '/') + ".java";
        for (String p : paths) {
            if (p.endsWith(suffix)) {
                return p;
            }
        }
        String fileName = "/" + simpleName + ".java";
        for (String p : paths) {
            if (p.endsWith(fileName) && p.contains("/src/main/java/")) {
                return p;
            }
        }
        for (String p : paths) {
            if (p.endsWith(fileName)) {
                return p;
            }
        }
        return null;
    }

    /** git 索引(ls-tree)缓存; 引用不存在或非 git 仓库返回 null */
    List<String> gitTree(Path repoPath, String ref) {
        if (ref == null) {
            return null;
        }
        String key = repoPath + "|" + ref;
        List<String> cached = treeCache.get(key);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        List<String> paths = new ArrayList<>();
        String out = git(repoPath, "ls-tree", "-r", "--name-only", ref);
        if (out != null) {
            for (String line : out.split("\n")) {
                if (!line.isBlank()) {
                    paths.add(line.trim());
                }
            }
        }
        treeCache.put(key, paths);
        return paths.isEmpty() ? null : paths;
    }

    private Path findByName(Path repoPath, String fileName) {
        if (!Files.isDirectory(repoPath)) {
            return null;
        }
        try (var stream = Files.walk(repoPath, WALK_MAX_DEPTH)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(fileName))
                    .filter(p -> !p.toString().contains("/target/") && !p.toString().contains("/.git/"))
                    .findFirst().orElse(null);
        } catch (IOException ex) {
            return null;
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

    /** 代码版本描述: <ref>@<短commit> <提交时间>; ref 为 null 时取工作区 HEAD */
    String gitVersion(Path repoPath, String ref) {
        String out = ref == null
                ? git(repoPath, "log", "-1", "--format=%h %ci")
                : git(repoPath, "log", "-1", "--format=%h %ci", ref);
        return (ref == null ? "worktree@" : ref + "@")
                + (out == null || out.isBlank() ? "unknown" : out.trim());
    }

    /** 执行 git 只读命令; 非 0 退出/超时/异常一律返回 null, 由调用方降级 */
    private String git(Path repoPath, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoPath.toString());
        cmd.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(cmd).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("git 超时: {}", String.join(" ", args));
                return null;
            }
            if (p.exitValue() != 0) {
                String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                log.debug("git {} 失败: {}", String.join(" ", args), err);
                return null;
            }
            return out;
        } catch (Exception ex) {
            log.warn("git 执行异常 {}: {}", String.join(" ", args), ex.getMessage());
            return null;
        }
    }
}
