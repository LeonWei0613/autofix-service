package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 模式库: 启动时全量加载工程内 patterns/*.md(markdown + YAML frontmatter)到内存 Map。
 *
 * 为什么是文件不是表: 模式定义是知识(人/agent 维护、要进版本库、要能 review),
 * 与豁免规则的「yml 声明式 + SQLite 运行时」双轨同构。模式成熟度(案例数/回滚率)
 * 是运行时累积的数据, V2.2 落 pattern_case 表聚合查询, 不在文件里冗余存计数——
 * 避免文件与库双写不一致。
 *
 * 纪律与台账一致: 目录里有文件但解析失败 -> 拒绝启动(fail-fast, 防止带着半套
 * 模式静默运行, 分级判定在残缺知识上做决策)。目录不存在则空库运行(尚未归集
 * 种子/首次启动), 只 WARN 不阻断。
 *
 * 命中计数是内存态(重启清零): 只服务「命中率入日报」的可见性;
 * 跨重启的成熟度统计是 pattern_case 的职责, 两个口径不混用。
 */
@Slf4j
@Component
public class PatternLibrary {

    private final AutoFixProperties props;
    /** key -> pattern; 量级百级, 全量驻内存 */
    private final Map<String, Pattern> patterns = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final AtomicLong lookups = new AtomicLong();
    private final AtomicLong matches = new AtomicLong();

    public PatternLibrary(AutoFixProperties props) {
        this.props = props;
    }

    public boolean enabled() {
        return props.getPattern().isEnabled();
    }

    @PostConstruct
    void load() {
        if (!enabled()) {
            log.info("模式库未启用(pattern.enabled=false)");
            return;
        }
        Path dir = Path.of(props.getPattern().getLocation());
        if (!Files.isDirectory(dir)) {
            log.warn("模式库目录不存在, 空库运行(可归集种子模式): {}", dir.toAbsolutePath());
            return;
        }
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            // README.md 是目录格式说明, 不是模式(它没有 frontmatter, 不排除会 fail-fast 拒绝启动)
            files = s.filter(f -> {
                String name = f.getFileName().toString();
                return name.endsWith(".md") && !"README.md".equals(name);
            }).sorted().toList();
        } catch (IOException ex) {
            throw new IllegalStateException("模式库目录读取失败: " + dir.toAbsolutePath(), ex);
        }
        for (Path f : files) {
            Pattern p = parse(f);
            Pattern prev = patterns.putIfAbsent(p.key(), p);
            if (prev != null) {
                throw new IllegalStateException("pattern_key 重复: " + p.key()
                        + " 同时出现在 " + prev.source() + " 与 " + f);
            }
        }
        log.info("模式库加载完成: {} 条(目录 {}, 命中统计自本次启动起计)", patterns.size(), dir.toAbsolutePath());
    }

    /** O(1) 精确匹配; RETIRED 模式不参与匹配(已废弃的历史结论不再注入 prompt) */
    public Optional<Pattern> byKey(String key) {
        Pattern p = patterns.get(key);
        return p == null || p.retired() ? Optional.empty() : Optional.of(p);
    }

    /** 模式匹配被调用一次(分母: 进到匹配环节的指纹数) */
    public void recordLookup() {
        lookups.incrementAndGet();
    }

    /** 命中一次(分子); 与 recordLookup 成对由 PatternMatcher 调用 */
    public void recordHit(Pattern p) {
        hits.computeIfAbsent(p.key(), k -> new AtomicInteger()).incrementAndGet();
        matches.incrementAndGet();
    }

    public int activeCount() {
        return (int) patterns.values().stream().filter(p -> !p.retired()).count();
    }

    /** 全部模式(按 key 排序, 含 RETIRED); 调试/测试/后续 admin 接口用 */
    public List<Pattern> all() {
        return patterns.values().stream()
                .sorted(Comparator.comparing(Pattern::key))
                .toList();
    }

    public int retiredCount() {
        return (int) patterns.values().stream().filter(Pattern::retired).count();
    }

    /** 命中统计快照(日报用); top 为命中数降序前 N 条 */
    public PatternStats stats(int top) {
        List<PatternStats.Hit> topHits = new ArrayList<>();
        hits.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, AtomicInteger> e) -> e.getValue().get()).reversed())
                .limit(Math.max(0, top))
                .forEach(e -> {
                    Pattern p = patterns.get(e.getKey());
                    String problemType = p == null ? "?" : p.problemType();
                    topHits.add(new PatternStats.Hit(e.getKey(), problemType, e.getValue().get()));
                });
        return new PatternStats(activeCount(), retiredCount(), lookups.get(), matches.get(), topHits);
    }

    /** 模式文件解析: frontmatter(结构化字段) + 正文(## 根因模板 / ## 修复模板 两章) */
    Pattern parse(Path f) {
        String content;
        try {
            content = Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("模式文件读取失败: " + f, ex);
        }
        String[] lines = content.split("\n", -1);
        if (lines.length < 2 || !lines[0].strip().equals("---")) {
            throw new IllegalStateException("模式文件缺少 YAML frontmatter(首行须为 ---): " + f);
        }
        int fmEnd = -1;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].strip().equals("---")) {
                fmEnd = i;
                break;
            }
        }
        if (fmEnd < 0) {
            throw new IllegalStateException("模式文件 frontmatter 未闭合(缺少第二个 ---): " + f);
        }
        Map<String, Object> fm = loadYaml(String.join("\n", Arrays.copyOfRange(lines, 1, fmEnd)), f);
        String body = String.join("\n", Arrays.copyOfRange(lines, fmEnd + 1, lines.length));

        String key = str(fm, "pattern_key", null);
        String problemType = str(fm, "problem_type", null);
        if (key == null || key.isBlank() || problemType == null || problemType.isBlank()) {
            throw new IllegalStateException("模式文件缺必填字段 pattern_key/problem_type: " + f);
        }
        if (!key.contains("#") || key.indexOf('#') == key.lastIndexOf('#')) {
            throw new IllegalStateException("pattern_key 口径须为 '异常类型#类全名#方法': " + key + " (" + f + ")");
        }
        Pattern.RiskLevel risk;
        try {
            risk = Pattern.RiskLevel.valueOf(str(fm, "risk_level", "SEMI").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("risk_level 须为 REDLINE/SEMI/AUTO_CANDIDATE: "
                    + str(fm, "risk_level", "") + " (" + f + ")");
        }
        String status = str(fm, "status", "ACTIVE").toUpperCase(Locale.ROOT);
        if (!status.equals("ACTIVE") && !status.equals("RETIRED")) {
            throw new IllegalStateException("status 须为 ACTIVE/RETIRED: " + status + " (" + f + ")");
        }
        String rootCauseTpl = section(body, "根因模板");
        String fixTpl = section(body, "修复模板");
        if (rootCauseTpl.isBlank() && fixTpl.isBlank()) {
            throw new IllegalStateException("模式文件正文须至少含 '## 根因模板' 或 '## 修复模板' 之一: " + f);
        }
        List<String> gates = new ArrayList<>();
        for (String g : str(fm, "verify_gates", "compile,unit,diff").split(",")) {
            if (!g.isBlank()) {
                gates.add(g.strip());
            }
        }
        return new Pattern(key, str(fm, "title", key), problemType,
                rootCauseTpl, fixTpl, risk, List.copyOf(gates), status.equals("RETIRED"), f);
    }

    /** SafeConstructor: 按不可信数据处理, 禁任意类型反序列化(即便文件是自己写的) */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYaml(String yamlText, Path f) {
        Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(yamlText);
        if (loaded == null) {
            throw new IllegalStateException("模式文件 frontmatter 为空: " + f);
        }
        if (!(loaded instanceof Map)) {
            throw new IllegalStateException("模式文件 frontmatter 须为键值结构: " + f);
        }
        return (Map<String, Object>) loaded;
    }

    /** 提取正文 '## {title}' 章节内容(到下一个 ## 或文件尾) */
    static String section(String body, String title) {
        String marker = "## " + title;
        int start = body.indexOf(marker);
        if (start < 0) {
            return "";
        }
        int contentStart = start + marker.length();
        int end = body.indexOf("\n## ", contentStart);
        String s = end < 0 ? body.substring(contentStart) : body.substring(contentStart, end);
        return s.strip();
    }

    private static String str(Map<String, Object> fm, String k, String def) {
        Object v = fm.get(k);
        return v == null ? def : String.valueOf(v).strip();
    }

    /** 模式库运行统计(内存态, 自本次启动起计) */
    public record PatternStats(int active, int retired, long lookups, long matches,
                               List<Hit> topHits) {

        public record Hit(String key, String problemType, long count) {
        }

        public int matchPercent() {
            return lookups == 0 ? 0 : (int) Math.round(matches * 100.0 / lookups);
        }
    }
}
