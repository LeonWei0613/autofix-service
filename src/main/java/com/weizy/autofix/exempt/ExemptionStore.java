package com.weizy.autofix.exempt;

import com.weizy.autofix.common.Wildcards;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContextProvider;
import com.weizy.autofix.ledger.LedgerDb;
import com.weizy.autofix.signal.ErrorEvent;
import com.weizy.autofix.signal.FingerprintAggregator;
import com.weizy.autofix.signal.StackFrames;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 豁免规则: 确有问题、但业务上不治理(历史功能不能随便改 / 风险已接受)的错误,
 * 在进 LLM 之前就被拦掉, 既省 token 也不进"待修问题"统计。
 *
 * 与 IGNORED(误报)必须分开: 误报是工具判错了, 计入误报率; 豁免是工具判对了但不可动,
 * 计入误报率会白白拉低工具质量指标, 也会让"治理率"永远上不去。
 *
 * 规则来源两处, 合并生效:
 *   CONFIG —— application.yml 里声明, 随工程进版本库(团队共识、可 code review)
 *   MANUAL —— 运行时通过管理接口加的, 只存 SQLite(临时决定、不必发版)
 *
 * 豁免最大的风险不是"没豁免掉", 而是"悄悄豁免掉了真问题"。因此这里刻意保留了四处可观测性:
 * 每条规则的 reason(必填)、hit_count(累计吞了多少)、汇总卡上的占比告警、
 * 以及 expected 标记(见下)。
 *
 * <h3>expected: 刻意豁免与非预期豁免必须分开算账</h3>
 *
 * 占比告警的原意是"规则写宽了会悄悄吞掉真 bug"。但有一类规则的命中量是**团队已明确
 * 决议不治理**的(支付/退款全链路), 它们天然会吞掉大部分事件——实测 2026-11-16 起
 * 每一轮都打 `本轮 100% 的事件(22/22)被豁免规则吞掉, 已超阈值 50%`, 其中 2300 余条
 * 来自 Pingpp 这一条刻意规则。告警天天红着, 最终就会被忽略(狼来了), 而真正该被它抓到
 * 的"某条新规则悄悄吞掉真 bug"反而淹没在里面。
 *
 * 所以 expected=true 的规则, 其命中量**不计入告警占比**。它不是"关掉告警"的开关:
 * 是否豁免、hit_count 累计、日报展示都不变, 变的只是"这部分量已经被人看过并认可"。
 * 未表态的规则(默认 false)照旧全额计入告警——**新增规则默认是可疑的, 要人显式背书**。
 */
@Slf4j
@Component
public class ExemptionStore {

    /** SQL_TABLE 粒度最多看几张表: 一条 SQL join 十几张时全扫没意义, 且每轮每指纹都要跑 */
    private static final int MAX_TABLES_PER_MATCH = 8;

    private final LedgerDb db;
    private final AutoFixProperties props;

    /**
     * 内存态启用规则(已预编译)。每次增删改整体替换而不是原地改:
     * 匹配发生在定时任务线程, 增删发生在 HTTP 线程, 用 volatile 引用交换避开加锁。
     */
    private volatile List<Compiled> active = List.of();

    public ExemptionStore(LedgerDb db, AutoFixProperties props) {
        this.db = db;
        this.props = props;
    }

    /**
     * @param source  CONFIG(配置声明) / MANUAL(接口新增) / SINK(标豁免时自动沉淀)
     * @param hitCount 累计吞掉的事件数(跨轮累加, 重启不清零)
     * @param expected true=刻意豁免(团队已决议不治理), 命中量不计入占比告警;
     *                 false=未表态, 全额计入。详见类注释
     */
    public record Rule(long id, ExemptScope scope, String pattern, String reason,
                       String source, boolean enabled, int hitCount, long lastHitAt, long createdAt,
                       boolean expected) {

        /**
         * 便捷构造: expected 默认 false(未背书)。
         *
         * 默认值选 false 而不是 true 是安全取向: 漏标只会让告警多响一次(吵但不漏),
         * 默认 true 则等于新规则一出生就免监督, 而那道闸存在的意义正是盯新规则。
         */
        public Rule(long id, ExemptScope scope, String pattern, String reason,
                    String source, boolean enabled, int hitCount, long lastHitAt, long createdAt) {
            this(id, scope, pattern, reason, source, enabled, hitCount, lastHitAt, createdAt, false);
        }

        /** 人读标识, 日志与汇总卡用 */
        public String label() {
            return scope + ":" + pattern;
        }
    }

    /** 规则 + 预编译正则; regex 仅 MESSAGE_REGEX 粒度非空 */
    private record Compiled(Rule rule, Pattern regex) {
    }

    @PostConstruct
    public void init() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS exemption (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  scope TEXT NOT NULL,
                  pattern TEXT NOT NULL,
                  reason TEXT,
                  source TEXT,
                  enabled INTEGER DEFAULT 1,
                  hit_count INTEGER DEFAULT 0,
                  last_hit_at INTEGER DEFAULT 0,
                  created_at INTEGER,
                  expected INTEGER DEFAULT 0,
                  UNIQUE(scope, pattern)
                );
                """;
        try {
            db.execDdl(ddl);
            migrate();
            syncFromConfig();
            reload();
        } catch (Exception ex) {
            // 不让容器启动失败: 豁免只是降噪增强。挂掉时应该退回"全部正常推送"(吵但不会漏),
            // 而不是整个 AutoFix 起不来(那样连真问题都收不到)。
            log.error("豁免规则初始化失败, 按无豁免处理: {}", ex.getMessage());
        }
    }

    /**
     * 幂等 schema 迁移: 老库的 exemption 表没有 expected 列。
     *
     * 用 PRAGMA table_info 判存在再 ALTER, 而不是靠捕获异常——重复启动不该刷错误日志
     * (与 FixRecordStore.migrate 同一做法)。
     *
     * 为什么默认 0 而不是把存量规则全部当刻意豁免: 默认值直接决定了告警还有没有用。
     * 全部当 expected 等于上线即把这道闸拆了; 全部当非 expected 才是现状(告警继续红),
     * 再由人逐条背书。失败时保持"吵但不漏"。
     */
    private void migrate() throws Exception {
        try (Connection c = db.open()) {
            Set<String> cols = new HashSet<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(exemption)")) {
                while (rs.next()) {
                    cols.add(rs.getString("name"));
                }
            }
            if (!cols.contains("expected")) {
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE exemption ADD COLUMN expected INTEGER DEFAULT 0");
                }
                log.info("豁免表迁移: 新增列 expected(存量规则默认非刻意豁免, 需逐条人工背书)");
            }
        }
    }

    /**
     * 把 yml 里声明的规则落库(source=CONFIG), 这样配置规则与运行时规则共用一套命中计数。
     *
     * 用 INSERT OR IGNORE 命中 UNIQUE(scope,pattern): 运行时把某条配置规则停用后,
     * 重启不会被"重新启用"。代价是改了 yml 里的 reason 不会同步到已存在的行(以库为准)。
     *
     * **expected 是例外, 以配置为准**: 它是团队级策略分类, 必须能 review、能跟版本回滚。
     * 若也走 INSERT OR IGNORE, 在 yml 里给已存在的规则补上 `expected: true` 会**静默无效**
     * (行已在库里, INSERT 被 IGNORE, 新值没人读)——而告警依旧天天红, 从外部完全看不出
     * 自己的配置根本没生效。这正是本工程反复记录的那类陷阱, 所以单独 UPDATE 并打出变更日志。
     */
    private void syncFromConfig() {
        List<AutoFixProperties.Exempt.Rule> rules = props.getExempt().getRules();
        if (rules == null || rules.isEmpty()) {
            return;
        }
        String sql = "INSERT OR IGNORE INTO exemption (scope, pattern, reason, source, enabled, created_at, expected)" +
                " VALUES (?,?,?,'CONFIG',1,?,?)";
        String syncExpected = "UPDATE exemption SET expected=? WHERE scope=? AND pattern=?" +
                " AND IFNULL(expected,0)<>?";
        long now = System.currentTimeMillis() / 1000;
        int added = 0;
        int synced = 0;
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(sql);
             PreparedStatement us = c.prepareStatement(syncExpected)) {
            for (AutoFixProperties.Exempt.Rule r : rules) {
                ExemptScope scope = ExemptScope.parse(r.getScope());
                if (scope == null || r.getPattern() == null || r.getPattern().isBlank()) {
                    // 配置写错只警告不中断: 一条写错的规则不该让其余规则全部失效
                    log.warn("忽略非法豁免配置: scope={} pattern={}", r.getScope(), r.getPattern());
                    continue;
                }
                String pattern = r.getPattern().trim();
                int exp = r.isExpected() ? 1 : 0;
                ps.setString(1, scope.name());
                ps.setString(2, pattern);
                ps.setString(3, blankTo(r.getReason(), "(配置未写原因)"));
                ps.setLong(4, now);
                ps.setInt(5, exp);
                added += ps.executeUpdate();
                // 行已存在时 INSERT 被 IGNORE, expected 靠这条 UPDATE 对齐配置
                us.setInt(1, exp);
                us.setString(2, scope.name());
                us.setString(3, pattern);
                us.setInt(4, exp);
                if (us.executeUpdate() > 0) {
                    synced++;
                    log.info("豁免规则 {}:{} 的 expected 已按配置对齐为 {}",
                            scope.name(), pattern, r.isExpected());
                }
            }
        } catch (Exception ex) {
            log.error("豁免配置同步失败: {}", ex.getMessage());
        }
        if (added > 0) {
            log.info("从配置新增 {} 条豁免规则", added);
        }
        if (synced > 0) {
            log.info("从配置对齐 {} 条豁免规则的 expected 标记", synced);
        }
    }

    /** 重新加载启用规则并预编译正则; 任何增删改之后必须调用, 否则内存态与库不一致 */
    public void reload() {
        String sql = "SELECT * FROM exemption WHERE enabled=1 ORDER BY id";
        List<Compiled> out = new ArrayList<>();
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Rule r = read(rs);
                if (r.scope() == null) {
                    // 库里被人工改脏过: 跳过而不是当默认粒度, 静默扩大豁免范围比漏豁免危险
                    log.warn("豁免规则 #{} 的 scope 无法识别, 已跳过: {}", r.id(), r.pattern());
                    continue;
                }
                Compiled cc = compile(r);
                if (cc != null) {
                    out.add(cc);
                }
            }
        } catch (Exception ex) {
            // 保留上一版内存态: 加载失败时宁可用旧规则, 也不要突然全部放行刷屏
            log.error("豁免规则加载失败, 沿用上一版内存态: {}", ex.getMessage());
            return;
        }
        active = List.copyOf(out);
        log.info("豁免规则就绪: {} 条启用", out.size());
    }

    /** 返回 null 表示该条规则不可用(正则写错), 调用方跳过; 只在加载时报一次, 不每轮刷 */
    private Compiled compile(Rule r) {
        if (r.scope() != ExemptScope.MESSAGE_REGEX) {
            return new Compiled(r, null);
        }
        try {
            return new Compiled(r, Pattern.compile(r.pattern()));
        } catch (PatternSyntaxException ex) {
            log.error("豁免规则 #{} 正则非法, 该条停用: {} ({})", r.id(), r.pattern(), ex.getDescription());
            return null;
        }
    }

    /**
     * 找出首个命中的启用规则; 无命中返回 empty。
     * 按 id 升序遍历(先加的优先)。命中哪条只影响归因(汇总卡显示的原因),
     * 不影响"是否豁免"这个结果, 因此不需要优先级模型。
     */
    public Optional<Rule> match(FingerprintAggregator.AggregatedError agg) {
        if (!props.getExempt().isEnabled() || agg == null || agg.getLast() == null) {
            return Optional.empty();
        }
        for (Compiled c : active) {
            if (matches(c, agg)) {
                return Optional.of(c.rule());
            }
        }
        return Optional.empty();
    }

    private boolean matches(Compiled c, FingerprintAggregator.AggregatedError agg) {
        Rule r = c.rule();
        ErrorEvent e = agg.getLast();
        return switch (r.scope()) {
            case FINGERPRINT -> r.pattern().equalsIgnoreCase(agg.getFingerprint());
            case EXCEPTION -> e.getExceptionType() != null && e.getExceptionType().endsWith(r.pattern());
            case LOCATION -> matchesLocation(r.pattern(), e);
            case SQL_TABLE -> matchesTable(r.pattern(), e.getSqlText());
            case MESSAGE_REGEX -> c.regex() != null && c.regex().matcher(messageText(e)).find();
        };
    }

    /**
     * LOCATION 匹配**全部**业务帧, 不只是首个。
     *
     * 理由: 要豁免的是"某个历史功能", 而同一功能的异常可能落在不同深度的帧上
     * (今天 NPE 在 DAO 层, 明天超时在 Service 层)。只匹配首帧的话,
     * 规则会随着抛出点移动而失效 —— 这正是加豁免想避免的反复。
     *
     * 代价(必须清楚): 链路上任一帧命中即豁免, 所以 `*Controller#create*` 这种宽规则
     * 会把经过该入口的所有异常都吞掉, 包括新代码里的真 bug。
     * 兜底手段是 exempt.alert-ratio-percent 占比告警 + 每条规则的 hit_count。
     */
    private boolean matchesLocation(String pattern, ErrorEvent e) {
        List<String> frames = e.getBusinessFrames();
        if (frames == null || frames.isEmpty()) {
            return false;
        }
        for (String frame : frames) {
            StackFrames.Parsed p = StackFrames.parse(frame);
            if (p == null) {
                continue;
            }
            // 全名与简名都试: 写 com.x.y.Foo#bar 精确, 写 Foo#bar 省事, 两种都该能命中
            if (Wildcards.match(p.locationKey(), pattern) || Wildcards.match(p.simpleLocationKey(), pattern)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesTable(String pattern, String sql) {
        // 复用代码上下文里的表名提取: 两处正则不一致时会出现
        // "卡片上明明写着这张表, 豁免规则却匹配不到"这种查不出原因的失效
        for (String table : CodeContextProvider.extractTables(sql, MAX_TABLES_PER_MATCH)) {
            if (Wildcards.match(table, pattern)) {
                return true;
            }
        }
        return false;
    }

    /** 正则匹配文本 = 异常消息 + 首行消息(两者都可能带唯一键名这类稳定特征) */
    private String messageText(ErrorEvent e) {
        String msg = e.getExceptionMsg();
        String first = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return first == null ? "" : first;
        }
        if (first == null || first.isBlank()) {
            return msg;
        }
        return msg + "\n" + first;
    }

    /**
     * 累计命中次数(写库, 不只是内存)。
     * 进程重启后"这条规则吞了多少"不该清零, 否则无法判断它是不是早已变成无人知晓的黑洞。
     */
    public void recordHit(Rule rule, int delta) {
        if (rule == null || delta <= 0) {
            return;
        }
        String sql = "UPDATE exemption SET hit_count=COALESCE(hit_count,0)+?, last_hit_at=? WHERE id=?";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, delta);
            ps.setLong(2, System.currentTimeMillis() / 1000);
            ps.setLong(3, rule.id());
            ps.executeUpdate();
        } catch (Exception ex) {
            // 计数失败不该影响主流程: 少记一次命中, 远不如漏掉一次真问题推送严重
            log.warn("豁免命中计数失败 #{}: {}", rule.id(), ex.getMessage());
        }
    }

    /**
     * 新增/复活规则。同 (scope,pattern) 已存在时更新 reason 并置为启用 ——
     * 用户显式重新添加, 语义上就是要它生效, 不该被之前的停用状态挡住。
     */
    public Optional<Rule> add(ExemptScope scope, String pattern, String reason, String source) {
        if (scope == null || pattern == null || pattern.isBlank()) {
            return Optional.empty();
        }
        String p = pattern.trim();
        String sql = "INSERT INTO exemption (scope, pattern, reason, source, enabled, created_at)" +
                " VALUES (?,?,?,?,1,?) ON CONFLICT(scope, pattern) DO UPDATE SET" +
                " reason=excluded.reason, source=excluded.source, enabled=1";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, scope.name());
            ps.setString(2, p);
            // reason 兜底填占位而不是留空: 半年后没人记得为什么加, 就无法判断该不该删
            ps.setString(3, blankTo(reason, "(未填写原因)"));
            ps.setString(4, source == null || source.isBlank() ? "MANUAL" : source);
            ps.setLong(5, System.currentTimeMillis() / 1000);
            ps.executeUpdate();
        } catch (Exception ex) {
            log.error("豁免规则新增失败 {}:{} - {}", scope, p, ex.getMessage());
            return Optional.empty();
        }
        reload();
        return find(scope, p);
    }

    /**
     * 把"某个历史方法不治理"沉淀成 LOCATION 规则。
     *
     * 为什么标了 EXEMPTED 还要再沉淀一条规则: 状态绑在**指纹**上, 而同一个历史方法
     * 换个异常类型(NullPointer 变 IllegalState)就是新指纹, 会重新刷屏。
     * LOCATION 规则不含行号、不限异常类型, 才能真正跨发版压住"这个功能不动"。
     *
     * @return 沉淀出的规则; anchorKey 为空(老台账行没有锚点)时返回 empty, 由调用方提示人工补
     */
    public Optional<Rule> sinkLocation(String anchorKey, String reason) {
        if (anchorKey == null || anchorKey.isBlank()) {
            return Optional.empty();
        }
        return add(ExemptScope.LOCATION, anchorKey.trim(), reason, "SINK");
    }

    public Optional<Rule> find(ExemptScope scope, String pattern) {
        if (scope == null || pattern == null) {
            return Optional.empty();
        }
        String sql = "SELECT * FROM exemption WHERE scope=? AND pattern=? LIMIT 1";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, scope.name());
            ps.setString(2, pattern.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        } catch (Exception ex) {
            log.error("豁免规则查询失败 {}:{} - {}", scope, pattern, ex.getMessage());
        }
        return Optional.empty();
    }

    /**
     * 启用/停用。停用而非物理删除: 规则连同 reason 与命中历史一起留着,
     * 才能回答"当初为什么加、生效期间吞了多少条"。
     */
    public boolean setEnabled(long id, boolean enabled) {
        String sql = "UPDATE exemption SET enabled=? WHERE id=?";
        boolean updated;
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, enabled ? 1 : 0);
            ps.setLong(2, id);
            updated = ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("豁免规则启停失败 #{}: {}", id, ex.getMessage());
            return false;
        }
        if (updated) {
            reload();
            log.info("豁免规则 #{} 已{}", id, enabled ? "启用" : "停用");
        }
        return updated;
    }

    /**
     * 标记/取消"刻意豁免"。与 setEnabled 一样必须 reload:
     * match() 返回的是内存态 active 里的 Rule 实例, 不重载则管道会一直用旧的 expected 值,
     * 表现为"接口返回 updated=true 但告警依旧红"。
     *
     * 注意与 CONFIG 规则的优先级: 在 yml 里声明了 expected 的规则, 重启会被 syncFromConfig
     * 按配置改回去。这是刻意的——团队级策略以版本库为准, 接口改的是没进 yml 的 MANUAL/SINK 规则。
     */
    public boolean setExpected(long id, boolean expected) {
        String sql = "UPDATE exemption SET expected=? WHERE id=?";
        boolean updated;
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, expected ? 1 : 0);
            ps.setLong(2, id);
            updated = ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("豁免规则 expected 标记失败 #{}: {}", id, ex.getMessage());
            return false;
        }
        if (updated) {
            reload();
            log.info("豁免规则 #{} 已{}刻意豁免标记(命中量{}计入告警占比)",
                    id, expected ? "加上" : "取消", expected ? "不" : "");
        }
        return updated;
    }

    /** 全部规则(含停用), 启用优先、命中多的靠前 —— 管理接口与汇总卡共用 */
    public List<Rule> list() {
        return query("SELECT * FROM exemption ORDER BY enabled DESC, hit_count DESC, id", null);
    }

    /** 汇总卡用: 吞得最多的启用规则(排前面的才值得人工复核是不是变成了黑洞) */
    public List<Rule> topHits(int limit) {
        return query("SELECT * FROM exemption WHERE enabled=1 AND hit_count>0" +
                " ORDER BY hit_count DESC, id LIMIT ?", limit);
    }

    /** 启用规则条数(不看命中)。汇总卡靠它区分"没有规则"与"有规则但还没命中过" */
    public int enabledCount() {
        String sql = "SELECT COUNT(*) FROM exemption WHERE enabled=1";
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception ex) {
            log.error("豁免规则计数失败: {}", ex.getMessage());
            return 0;
        }
    }

    /** 启用规则的累计命中总数, 汇总卡上与"本轮事件数"对比算占比 */
    public long totalHits() {
        return sumHits("SELECT COALESCE(SUM(hit_count),0) FROM exemption WHERE enabled=1");
    }

    /**
     * 未标 expected 的启用规则累计命中数 —— 占比告警只该看这一部分。
     *
     * 分母仍用 totalHits(刻意豁免的事件也是系统看见的错误, 不能从分母里拿掉),
     * 所以这个占比读作"看见的错误里, 有多少被**没人背书过**的规则吞了"。
     */
    public long unexpectedHits() {
        return sumHits("SELECT COALESCE(SUM(hit_count),0) FROM exemption" +
                " WHERE enabled=1 AND IFNULL(expected,0)=0");
    }

    private long sumHits(String sql) {
        try (Connection c = db.open();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception ex) {
            log.error("豁免命中统计失败: {}", ex.getMessage());
            return 0;
        }
    }

    private List<Rule> query(String sql, Integer limit) {
        List<Rule> out = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (limit != null) {
                ps.setInt(1, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        } catch (Exception ex) {
            log.error("豁免规则列表查询失败: {}", ex.getMessage());
        }
        return out;
    }

    private Rule read(ResultSet rs) throws Exception {
        return new Rule(rs.getLong("id"),
                ExemptScope.parse(rs.getString("scope")),
                rs.getString("pattern"),
                rs.getString("reason"),
                rs.getString("source"),
                rs.getInt("enabled") != 0,
                rs.getInt("hit_count"),
                rs.getLong("last_hit_at"),
                rs.getLong("created_at"),
                rs.getInt("expected") != 0);
    }

    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }
}

