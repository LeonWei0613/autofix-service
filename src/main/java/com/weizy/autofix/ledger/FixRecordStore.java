package com.weizy.autofix.ledger;

import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.signal.FingerprintAggregator;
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

/**
 * SQLite 修复台账(单文件, 零运维): 降噪去重依据 + 状态机 + 误报率/治理率统计底账。
 *
 * 一个指纹可以有多行(每次推送一行, af_no 为工单号); "当前状态"取该指纹 rowid 最大的一行。
 * 保留历史行而不是原地更新, 是为了能回溯"这个问题被提醒过几次、每次的结论是什么"。
 */
@Slf4j
@Component
public class FixRecordStore {

    /**
     * 观察态标记(延迟确认机制): 出现在 note 列。前缀式约定 ——
     * 写入方固定本常量, 查询方用 LIKE 'observe=transient%' 兼容后缀变体(如归档后追加文字)。
     */
    public static final String NOTE_OBSERVE = "observe=transient";

    /** note 是否为观察态标记(前缀匹配) */
    public static boolean isObservation(String note) {
        return note != null && note.startsWith(NOTE_OBSERVE);
    }

    private final LedgerDb db;

    public FixRecordStore(LedgerDb db) {
        this.db = db;
    }

    /**
     * 台账一行的只读视图。
     *
     * @param anchorKey    稳定定位键(类全名#方法, 不含行号); 标豁免时据此沉淀 LOCATION 规则
     * @param hitCount     累计命中次数(跨轮累加, 不是单轮)
     * @param pushCount    累计提醒次数(第几次推送/重推)
     * @param nextRemindAt 下次允许提醒的时间(epoch 秒); 退避未到期则跳过
     */
    public record FixRecord(String afNo, String fingerprint, String service, String env,
                            String exception, String location, String anchorKey,
                            int hitCount, int pushCount,
                            long firstSeen, long lastSeen, String rootCause, String confidence,
                            ResolveStatus status, String pushStatus, String reportPath,
                            long nextRemindAt, String note, long createdAt, long updatedAt) {

        /** 一句话摘要, 汇总卡片用 */
        public String brief() {
            String cls = exception == null ? "?" : exception.substring(exception.lastIndexOf('.') + 1);
            return service + " · " + cls + " · " + (location == null ? "?" : location);
        }
    }

    /**
     * 全局统计(按指纹当前状态去重后计数)。
     *
     * resolvedTickets 是**工单口径**的例外: 按行计数、不按指纹去重。
     * 原因(2026-11-16, 《优化》待办 8): currentSnapshot 每指纹只取 MAX(rowid),
     * 同指纹新立的重复单会把已 RESOLVED 的旧行遮蔽——AF-20261109-335(rowid 130,
     * RESOLVED, MR 310 已合并)被 11-12 新立的 AF-20261112-028(rowid 160, SILENT)遮住,
     * 导致 resolved 与 resolveRate 恒显 0, 对外汇报系统性低估成效。
     * 两个口径并存、各说各话: resolved 回答"现在有多少问题处于已解决状态",
     * resolvedTickets 回答"累计有多少张工单走完过闭环"。
     */
    public record Stats(int open, int fixing, int silent, int resolved,
                        int ignored, int wontfix, int exempted, int recurred, int archived,
                        int transientCount, int validBugs, int falsePositives, long totalHits,
                        int resolvedTickets) {

        public int unresolved() {
            return open + fixing + recurred;
        }

        public int closed() {
            return resolved + ignored + wontfix + exempted + archived + transientCount;
        }

        /** 误报率 = 误报 / (有效bug + 误报)。豁免不进分母: 它是判对了但不可动 */
        public String falsePositiveRate() {
            int denom = validBugs + falsePositives;
            return denom == 0 ? "—" : String.format("%.0f%%", falsePositives * 100.0 / denom);
        }

        /** 治理率 = 已解决 / 有效bug */
        public String resolveRate() {
            return validBugs == 0 ? "—" : String.format("%.0f%%", resolved * 100.0 / validBugs);
        }
    }

    private Connection open() throws Exception {
        return db.open();
    }

    /**
     * 自己管自己的 schema。
     *
     * 以前这个方法由 AutoFixPipeline 的 @PostConstruct 调, 现在读台账的不再只有流水线
     * (还有日报与管理接口), 那种隐式初始化顺序会变成"谁先被创建谁读不到表"的陷阱。
     */
    @PostConstruct
    public void init() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS fix_record (
                  af_no TEXT PRIMARY KEY,
                  fingerprint TEXT NOT NULL,
                  service TEXT, env TEXT, exception TEXT, location TEXT, anchor_key TEXT,
                  hit_count INTEGER, first_seen INTEGER, last_seen INTEGER,
                  root_cause TEXT, confidence TEXT,
                  status TEXT, report_path TEXT,
                  push_status TEXT, resolve_status TEXT, push_count INTEGER,
                  next_remind_at INTEGER, note TEXT, resolved_at INTEGER,
                  created_at INTEGER, updated_at INTEGER
                );
                """;
        // 索引必须在 migrate() **之后**建: idx_fix_resolve 引用 resolve_status,
        // 而这一列是 migrate 才给旧库补上的。放在前面会让旧库升级时直接抛
        // "no such column: resolve_status", 异常被 catch 后 migrate 根本跑不到,
        // 列永远加不上 —— 而全新空库因为 CREATE TABLE 一次成型, 测不出这条路径。
        String indexes = """
                CREATE INDEX IF NOT EXISTS idx_fix_fp ON fix_record(fingerprint);
                CREATE INDEX IF NOT EXISTS idx_fix_resolve ON fix_record(resolve_status);
                """;
        try (Connection c = open(); Statement st = c.createStatement()) {
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    st.execute(sql);
                }
            }
            migrate(c);
            for (String sql : indexes.split(";")) {
                if (!sql.isBlank()) {
                    st.execute(sql);
                }
            }
            log.info("台账就绪: {}", db.dbFile());
        } catch (Exception ex) {
            // 这里**不能** fail-open(与 ExemptionStore 的选择相反):
            // 豁免库挂了顶多是"该静音的没静音", 吵但不漏;
            // 台账挂了则去重/状态/统计全部失效 —— 每轮把同样的问题重推一遍(刷屏),
            // 人工标记与日报全是空的。"服务在跑但记账全废"的静默失效比启动失败难发现得多。
            throw new IllegalStateException("台账初始化失败, 拒绝启动: " + db.dbFile()
                    + " (库文件损坏或被另一个 AutoFix 进程占用? 备份后删除该文件可让其重建)", ex);
        }
    }

    /**
     * 幂等 schema 迁移: 老库只有 status(PUSHED/LOCAL_ONLY), 缺状态机相关列。
     * 用 PRAGMA table_info 判存在再 ALTER, 而不是靠捕获异常——重复启动不该刷错误日志。
     * 老 status 列保留不删(删列在旧版 SQLite 上不可用), 值迁进 push_status 后不再写入。
     */
    private void migrate(Connection c) throws Exception {
        Set<String> cols = new HashSet<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(fix_record)")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        String[][] adds = {
                {"push_status", "TEXT"},
                {"resolve_status", "TEXT"},
                {"push_count", "INTEGER DEFAULT 1"},
                {"next_remind_at", "INTEGER DEFAULT 0"},
                {"note", "TEXT"},
                {"resolved_at", "INTEGER DEFAULT 0"},
                // 老行没有锚点键, 只能留 NULL: 行号已随发版漂移, 事后无法可靠反推当时的类#方法
                {"anchor_key", "TEXT"},
                // V2.2 半自动闭环: 工单从"报警记录"升级为"执行记录"。
                // 老行/纯诊断行这些列为 NULL —— NULL 即"未进补丁流程", 与空字符串区分开
                {"mode", "TEXT"},               // MANUAL / SEMI / AUTO(修复方式)
                {"branch_name", "TEXT"},          // fix/AF-xxx 与 merge/AF-xxx
                {"mr_url", "TEXT"},               // MR 或降级后的仓库链接
                {"review_rounds", "INTEGER DEFAULT 0"},
                {"merged_by", "TEXT"},            // human / autofix(V2.3 自动合入才会有 autofix)
                {"reverted", "INTEGER DEFAULT 0"},
                {"revert_of", "TEXT"},             // 被回滚工单的 af_no, 防回滚动作自己再开单死循环
                // 问题级分级档位(T1_AUTO/T2_REVIEW/T3_ALERT): 诊断阶段判定, 与 resolve_status 正交。
                // 老行/未进分级评估的行为 NULL —— NULL 即"未评定", 与具体档位区分开
                {"tier", "TEXT"},
                // 生产部署时间: 人调 /deployed 确认后写入。NULL = 尚未上生产(待上线清单成员)
                {"deployed_at", "INTEGER DEFAULT 0"},
        };
        try (Statement st = c.createStatement()) {
            for (String[] a : adds) {
                if (!cols.contains(a[0])) {
                    st.execute("ALTER TABLE fix_record ADD COLUMN " + a[0] + " " + a[1]);
                    log.info("台账迁移: 新增列 {}", a[0]);
                }
            }
            // 一次性数据迁移: 老行没有 push_status/resolve_status。
            // 旧表的 status 存的是投递结果, 搬到新列 push_status(新代码里两个状态已拆开)
            st.executeUpdate("UPDATE fix_record SET push_status=status WHERE push_status IS NULL");
            // resolve_status 绝不能填 OPEN: 老行的指纹含行号, 与新算法的指纹对不上,
            // 填 OPEN 会造出永远无法更新的僵尸行, 并按 first_seen 霸占日报"长期未修"名额
            int archived = st.executeUpdate(
                    "UPDATE fix_record SET resolve_status='ARCHIVED'," +
                            " note='指纹算法(锚点去行号)变更前的记录; 同一问题若仍在报错会以新工单重新推送'" +
                            " WHERE resolve_status IS NULL");
            if (archived > 0) {
                log.info("台账迁移: {} 条旧指纹记录已归档(ARCHIVED), 不进入日报与治理统计; " +
                        "它们对应的问题若仍在报错, 会以新指纹重新开单", archived);
            }
            st.executeUpdate("UPDATE fix_record SET push_count=1 WHERE push_count IS NULL OR push_count=0");
        }
    }

    /** 兼容旧签名: 默认 OPEN 状态、第 1 次推送 */
    public void insert(String afNo, FingerprintAggregator.AggregatedError agg,
                       Optional<LlmDiagnosis> diagnosis, boolean pushed, String reportPath) {
        insert(afNo, agg, diagnosis, pushed, reportPath, ResolveStatus.OPEN, 1, 0);
    }

    /**
     * @param resolveStatus 本次推送后的状态(新问题=OPEN, 复发=RECURRED)
     * @param pushCount     累计第几次提醒
     * @param nextRemindAt  下次允许提醒时间(epoch 秒), 由退避序列算出
     */
    public void insert(String afNo, FingerprintAggregator.AggregatedError agg,
                       Optional<LlmDiagnosis> diagnosis, boolean pushed, String reportPath,
                       ResolveStatus resolveStatus, int pushCount, long nextRemindAt) {
        insertRow(afNo, agg, diagnosis, pushed, reportPath, resolveStatus, pushCount, nextRemindAt, null);
    }

    /**
     * 进观察态(延迟确认): 复用 SILENT 语义 + note=observe=transient 标记 + next_remind_at 承载观察窗。
     * 不诊断不推送不写报告 —— 发版噪声连 LLM 都不该跑。
     * push_count 存 1 是口径兼容(读侧 Math.max(1,..) 强制最小 1): 观察行从未提醒,
     * 升级后首推会被记为第 2 次, 轻微失真但避免为它单开一套计数语义。
     */
    public void insertObservation(String afNo, FingerprintAggregator.AggregatedError agg,
                                  long observeUntilSec) {
        insertRow(afNo, agg, Optional.empty(), false, null,
                ResolveStatus.SILENT, 1, observeUntilSec, NOTE_OBSERVE);
    }

    /**
     * 观察行写入后的行数落库核心(推送行 note 为 null, 观察行 note 为 observe=transient)。
     */
    private void insertRow(String afNo, FingerprintAggregator.AggregatedError agg,
                           Optional<LlmDiagnosis> diagnosis, boolean pushed, String reportPath,
                           ResolveStatus resolveStatus, int pushCount, long nextRemindAt, String note) {
        String sql = "INSERT INTO fix_record (af_no, fingerprint, service, env, exception, location, anchor_key," +
                " hit_count, first_seen, last_seen, root_cause, confidence, report_path," +
                " push_status, resolve_status, push_count, next_remind_at, resolved_at, note," +
                " created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            var e = agg.getLast();
            ps.setString(1, afNo);
            ps.setString(2, agg.getFingerprint());
            ps.setString(3, e.getLogstore());
            ps.setString(4, agg.envLabel());
            ps.setString(5, e.getExceptionType());
            ps.setString(6, e.location());
            ps.setString(7, agg.anchorKey());
            ps.setInt(8, agg.getCount());
            ps.setLong(9, agg.getFirstSeen());
            ps.setLong(10, agg.getLastSeen());
            ps.setString(11, diagnosis.map(LlmDiagnosis::getRootCause).orElse(null));
            ps.setString(12, diagnosis.map(LlmDiagnosis::confidenceLabel).orElse(null));
            ps.setString(13, reportPath);
            ps.setString(14, pushed ? "PUSHED" : "LOCAL_ONLY");
            ps.setString(15, resolveStatus.name());
            ps.setInt(16, pushCount);
            ps.setLong(17, nextRemindAt);
            ps.setLong(18, resolveStatus == ResolveStatus.RESOLVED ? now : 0);
            ps.setString(19, note);
            ps.setLong(20, now);
            ps.setLong(21, now);
            ps.executeUpdate();
        } catch (Exception ex) {
            // 不能吃掉异常: 台账是降噪去重的唯一依据, 写失败必须让上游知道(否则下一轮重推)
            throw new IllegalStateException("台账写入失败 " + afNo + ": " + ex.getMessage(), ex);
        }
    }

    /** 工单号是否已存在(发号防重: af_no 是主键, 撞号会静默覆盖或失败) */
    public boolean exists(String afNo) {
        String sql = "SELECT 1 FROM fix_record WHERE af_no=? LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception ex) {
            log.error("台账查重失败 {}: {}", afNo, ex.getMessage());
            // 查不了就当已存在, 让调用方换一个号(宁可多发号, 不可静默丢记录)
            return true;
        }
    }

    /** 按工单号取当前行; 管理接口靠它拿 fingerprint 与 anchorKey(标豁免时要沉淀 LOCATION 规则) */
    public Optional<FixRecord> byAfNo(String afNo) {
        String sql = "SELECT * FROM fix_record WHERE af_no=? LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        } catch (Exception ex) {
            log.error("按工单号查询失败 {}: {}", afNo, ex.getMessage());
        }
        return Optional.empty();
    }

    /**
     * 补丁执行信息(V2.2 扩列的只读视图)。独立于 FixRecord 的原因: 那个 record 已 20 字段,
     * 大多数消费方(去重/状态机/日报)不需要这七列; 硬塞进去会让每个构造点都背上噪音。
     * NULL 语义: 未进补丁流程(纯诊断工单)。
     */
    public record PatchInfo(String mode, String branchName, String mrUrl,
                            int reviewRounds, String mergedBy, int reverted, String revertOf) {

        public boolean patchAttempted() {
            return mode != null && !mode.isBlank();
        }
    }

    /** 按工单号查补丁执行信息 */
    public Optional<PatchInfo> patchInfo(String afNo) {
        String sql = "SELECT mode, branch_name, mr_url, review_rounds, merged_by, reverted, revert_of " +
                "FROM fix_record WHERE af_no=? LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new PatchInfo(
                        rs.getString("mode"), rs.getString("branch_name"), rs.getString("mr_url"),
                        rs.getInt("review_rounds"), rs.getString("merged_by"),
                        rs.getInt("reverted"), rs.getString("revert_of")));
            }
        } catch (Exception ex) {
            log.error("补丁执行信息查询失败 {}: {}", afNo, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 回写问题级分级档位(诊断阶段判定后)。独立于 FixRecord 主记录: 与 PatchInfo 同模式,
     * 大多数消费方(去重/状态机/日报)不需要这列, 硬塞进 record 会让每个构造点背上噪音。
     * NULL 语义: 未进分级评估(预算耗尽/白名单外/无诊断)。
     */
    public boolean updateTier(String afNo, String tier) {
        String sql = "UPDATE fix_record SET tier=?, updated_at=? WHERE af_no=?";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tier);
            ps.setLong(2, System.currentTimeMillis() / 1000);
            ps.setString(3, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("分级档位回写失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /** 按工单号查分级档位; 未评定返回 empty */
    public Optional<String> tierOf(String afNo) {
        String sql = "SELECT tier FROM fix_record WHERE af_no=? LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String t = rs.getString("tier");
                return t == null || t.isBlank() ? Optional.empty() : Optional.of(t);
            }
        } catch (Exception ex) {
            log.error("分级档位查询失败 {}: {}", afNo, ex.getMessage());
            return Optional.empty();
        }
    }

    /** 标记修复已部署到生产(人确认后调用): 写入 deployed_at, 之后由既有 SILENT→RESOLVED 自动闭环 */
    public boolean markDeployed(String afNo) {
        String sql = "UPDATE fix_record SET deployed_at=?, updated_at=? WHERE af_no=?";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now);
            ps.setLong(2, now);
            ps.setString(3, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("部署标记失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /** 部署时间查询; 未部署返回 0 */
    public long deployedAt(String afNo) {
        String sql = "SELECT COALESCE(deployed_at,0) FROM fix_record WHERE af_no=? LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (Exception ex) {
            log.error("部署时间查询失败 {}: {}", afNo, ex.getMessage());
            return 0;
        }
    }

    /**
     * 上线待发布清单: 有 fix 分支或 MR 但尚未部署生产的工单(人上线时选分支的参考)。
     * 含 FIXING(修完等上线) 和 RESOLVED(代码已好但按保守规则仍在观测)。
     * 不含已标 deployed_at 的(它们进入"已上线观测中"状态, 由 SILENT→RESOLVED 自动闭环)。
     */
    public List<PendingProduction> pendingProduction() {
        String sql = "SELECT af_no, service, branch_name, mr_url, resolve_status, " +
                "COALESCE(deployed_at,0) AS deployed, updated_at, mr_url IS NOT NULL AND mr_url <> '' AS has_mr " +
                "FROM fix_record " +
                "WHERE (branch_name IS NOT NULL AND branch_name <> '' OR has_mr) " +
                "AND COALESCE(deployed_at,0) = 0 " +
                "AND resolve_status IN ('FIXING','RESOLVED') " +
                "ORDER BY service, updated_at ASC";
        List<PendingProduction> out = new ArrayList<>();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new PendingProduction(rs.getString("af_no"), rs.getString("service"),
                        rs.getString("branch_name"), rs.getString("mr_url"),
                        rs.getString("resolve_status"), rs.getLong("updated_at")));
            }
        } catch (Exception ex) {
            log.error("待上线清单查询失败: {}", ex.getMessage());
        }
        return out;
    }

    /** 一条待上线的工单(按服务分组后给人选分支) */
    public record PendingProduction(String afNo, String service, String branchName,
                                    String mrUrl, String resolveStatus, long updatedAt) {

        public boolean mrCreated() {
            return mrUrl != null && !mrUrl.isBlank();
        }
    }

    /**
     * 补丁链路结束后回写执行信息(作用于该工单行; af_no 是主键直接定位)。
     * 字段可空: 不改的传 null, 用 COALESCE 保留原值——重跑审查只更新轮数时不冲掉分支名。
     */
    public boolean updatePatchInfo(String afNo, String mode, String branchName,
                                   String mrUrl, Integer reviewRounds) {
        String sql = "UPDATE fix_record SET mode=COALESCE(?,mode), branch_name=COALESCE(?,branch_name), " +
                "mr_url=COALESCE(?,mr_url), review_rounds=COALESCE(?,review_rounds), updated_at=? " +
                "WHERE af_no=?";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, mode);
            ps.setString(2, branchName);
            ps.setString(3, mrUrl);
            ps.setObject(4, reviewRounds);
            ps.setLong(5, System.currentTimeMillis() / 1000);
            ps.setString(6, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("补丁执行信息回写失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /**
     * 人工合入后标记(merged_by=human); V2.3 自动合入才会写 autofix。
     * 合入检测先不自动化: 靠人调用 admin 接口或查 MR 状态。
     */
    public boolean markMerged(String afNo, String mergedBy) {
        String sql = "UPDATE fix_record SET merged_by=?, updated_at=? WHERE af_no=?";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, mergedBy);
            ps.setLong(2, System.currentTimeMillis() / 1000);
            ps.setString(3, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("合人标记失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /**
     * 误合并回滚标记(V2.2 阶段人工对 merge/AF-* 分支 revert 后调):
     * reverted=1 + revert_of 链回原工单——防同一问题回滚动作又触发新工单、形成自动修复死循环。
     */
    public boolean markReverted(String afNo, String revertOf) {
        String sql = "UPDATE fix_record SET reverted=1, revert_of=?, updated_at=? " +
                "WHERE af_no=? AND COALESCE(reverted,0)=0";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, revertOf);
            ps.setLong(2, System.currentTimeMillis() / 1000);
            ps.setString(3, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("回滚标记失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /** 指纹的当前状态行(rowid 最大者); 无记录返回 empty(= 新问题) */
    public Optional<FixRecord> latestByFingerprint(String fingerprint) {
        String sql = "SELECT * FROM fix_record WHERE fingerprint=? ORDER BY rowid DESC LIMIT 1";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fingerprint);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        } catch (Exception ex) {
            log.error("台账查询失败 {}: {}", fingerprint, ex.getMessage());
        }
        return Optional.empty();
    }

    /**
     * 重复指纹: 累计计数不重推。
     * hit_count 用 += 累加而不是覆盖——原来直接 set 成"本轮命中数", 会把历史总量冲掉,
     * 汇总卡上的"累计 N 次"就永远只是最近一轮的量。
     */
    public void bump(String fingerprint, int countDelta, long lastSeen) {
        String sql = "UPDATE fix_record SET hit_count=COALESCE(hit_count,0)+?, last_seen=?, updated_at=? " +
                "WHERE rowid=(SELECT MAX(rowid) FROM fix_record WHERE fingerprint=?)";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, countDelta);
            ps.setLong(2, lastSeen);
            ps.setLong(3, System.currentTimeMillis() / 1000);
            ps.setString(4, fingerprint);
            ps.executeUpdate();
        } catch (Exception ex) {
            log.error("台账累计失败: {}", ex.getMessage());
        }
    }

    /**
     * 观察态到期记录(供每轮开头的主动复查 —— 不依赖错误再现触发, 未再现的观察态才不会永远挂着)。
     * 只取各指纹最新行: 观察行必然是该指纹当前行(后续任何写入都会改变其状态或产生新行)。
     */
    public List<FixRecord> dueObservations(long nowSec) {
        String sql = "SELECT * FROM fix_record WHERE rowid IN " +
                "(SELECT MAX(rowid) FROM fix_record GROUP BY fingerprint)" +
                " AND resolve_status='SILENT' AND note LIKE ? AND COALESCE(next_remind_at,0) <= ?";
        List<FixRecord> out = new ArrayList<>();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, NOTE_OBSERVE + "%");
            ps.setLong(2, nowSec);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        } catch (Exception ex) {
            log.error("观察态扫描失败: {}", ex.getMessage());
        }
        return out;
    }

    /**
     * 观察窗内归零 → 发版窗口瞬时错误归档: resolve_status=TRANSIENT(与 EXEMPTED 同级,
     * 不计有效 bug)。root_cause 记归档原因, 让台账上这条无诊断记录的行有可读的解释。
     *
     * WHERE 限定观察行(幂等): 复查与人工双写不会覆盖, 普通自动静默的 SILENT 行也不会被误动。
     */
    public boolean markTransient(String afNo, String rootCauseNote) {
        String sql = "UPDATE fix_record SET resolve_status='TRANSIENT', root_cause=?, " +
                "note=note || ' 已归档', resolved_at=?, updated_at=? " +
                "WHERE af_no=? AND resolve_status='SILENT' AND note LIKE ?";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, rootCauseNote);
            ps.setLong(2, now);
            ps.setLong(3, now);
            ps.setString(4, afNo);
            ps.setString(5, NOTE_OBSERVE + "%");
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("瞬时归档失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /**
     * 人工/自动改状态(作用于该指纹的最新一行)。
     *
     * @return 是否真的改到了行(false 说明指纹不存在, 调用方应报"找不到工单")
     */
    public boolean markStatus(String fingerprint, ResolveStatus status, String note) {
        String sql = "UPDATE fix_record SET resolve_status=?, note=?, updated_at=?, " +
                "resolved_at=CASE WHEN ? THEN ? ELSE COALESCE(resolved_at,0) END " +
                "WHERE rowid=(SELECT MAX(rowid) FROM fix_record WHERE fingerprint=?)";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setString(2, note);
            ps.setLong(3, now);
            ps.setBoolean(4, status.closed());
            ps.setLong(5, now);
            ps.setString(6, fingerprint);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("状态更新失败 {} -> {}: {}", fingerprint, status, ex.getMessage());
            return false;
        }
    }

    /**
     * 按工单号改状态(接口层用 af_no 定位更直观, 内部转成指纹)。
     *
     * 必须先读完 fingerprint 关掉外层连接再调 markStatus —— 曾经在 ResultSet 未关闭的
     * try 块内嵌套调用, 外层连接持有 SQLite 读锁, 内层 UPDATE 拿不到写锁,
     * busy_timeout 超时后抛 SQLITE_BUSY, 表现为每次按工单号改状态都失败(实测暴露)。
     */
    public boolean markStatusByAfNo(String afNo, ResolveStatus status, String note) {
        String fingerprint = null;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT fingerprint FROM fix_record WHERE af_no=? LIMIT 1")) {
            // 绑定不能省: 重构时曾把 setString 挤出 try-with-resources 的资源声明,
            // 参数未绑定 → WHERE af_no=NULL 永假 → 每次都静默 false(无异常无日志, 极难发现)
            ps.setString(1, afNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    fingerprint = rs.getString(1);
                }
            }
        } catch (Exception ex) {
            log.error("按工单号改状态失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
        return fingerprint != null && markStatus(fingerprint, status, note);
    }

    /**
     * 自动静默探测: OPEN/RECURRED 且 last_seen 早于阈值的 -> SILENT。
     *
     * 只动这两个状态: FIXING 有人在修不该被机器改判, 终态已经关了不用再动。
     * 调用方必须自己把住安全门(拉取成功 + 本轮有事件 + 游标在推进),
     * 否则拉取链路一挂, 所有问题都会被误判成"已解决"。
     *
     * @param silenceBefore last_seen 早于该时刻(epoch 秒)才算静默
     * @return 转了状态的条数
     */
    public int autoSilence(long silenceBefore) {
        String sql = "UPDATE fix_record SET resolve_status='SILENT', updated_at=?, " +
                "note='自动探测: 连续未复现(阈值由 status.silence-hours 控制)' " +
                "WHERE resolve_status IN ('OPEN','RECURRED') AND COALESCE(last_seen,0) < ? " +
                "AND rowid IN (SELECT MAX(rowid) FROM fix_record GROUP BY fingerprint)";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, System.currentTimeMillis() / 1000);
            ps.setLong(2, silenceBefore);
            int n = ps.executeUpdate();
            if (n > 0) {
                log.info("自动静默: {} 个问题连续未复现, 转 SILENT 待确认", n);
            }
            return n;
        } catch (Exception ex) {
            log.error("自动静默探测失败: {}", ex.getMessage());
            return 0;
        }
    }

    /**
     * SILENT 满期自动转正 RESOLVED(仍会因复现而转 RECURRED, 不是终点)。
     *
     * 观察行(复用 SILENT + note 前缀标记)被显式排除: 它们的去留只能由观察到期复查
     * 判定(归零→TRANSIENT / 再现→OPEN), 自动转正没经过任何一次「归零确认」——
     * 把「疑似瞬时」判成「已解决」是语义错误。正常调度下观察行活不过 1-2 轮, 走不到
     * 这里的 7 天阈值; 但 transiency 开关关闭后复查不再跑, 若无此排除, 存量观察行
     * 会被静默误转正(复盘 N6, 2026-11-23 修)。
     *
     * 另一处连带修复(复盘 N8): 原实现在此有 3 个占位符却只绑了 2 个参数,
     * 未绑定参数在 xerial SQLite JDBC 下按 NULL 参与比较, COALESCE(updated_at,0) < NULL
     * 恒不命中 —— 每次调用都静默返回 0, 无异常无日志, 静默自动转正从未生效过
     * (实证: 生产日志零「静默转正失败」, 台账 SILENT 长期堆积而 RESOLVED 全来自人工)。
     * 这与 N1 的 bump 吞异常同构: 写路径失败静默化, 靠回归单测钉住。
     */
    public int autoResolve(long silentBefore) {
        String sql = "UPDATE fix_record SET resolve_status='RESOLVED', resolved_at=?, updated_at=?, " +
                "note='静默期满自动转正(阈值由 status.auto-resolve-days 控制)' " +
                "WHERE resolve_status='SILENT' AND COALESCE(updated_at,0) < ? " +
                "AND (note IS NULL OR note NOT LIKE ?) " +
                "AND rowid IN (SELECT MAX(rowid) FROM fix_record GROUP BY fingerprint)";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now);
            ps.setLong(2, now);
            ps.setLong(3, silentBefore);
            ps.setString(4, NOTE_OBSERVE + "%");
            int n = ps.executeUpdate();
            if (n > 0) {
                log.info("静默期满: {} 个问题自动转 RESOLVED", n);
            }
            return n;
        } catch (Exception ex) {
            log.error("静默转正失败: {}", ex.getMessage());
            return 0;
        }
    }

    /**
     * 当前快照: 每个指纹取最新一行。汇总卡片与统计都基于它,
     * 不能直接 SELECT * —— 那样同一个问题会按历史推送次数重复计数。
     */
    public List<FixRecord> currentSnapshot() {
        String sql = "SELECT * FROM fix_record WHERE rowid IN " +
                "(SELECT MAX(rowid) FROM fix_record GROUP BY fingerprint) ORDER BY updated_at DESC";
        List<FixRecord> out = new ArrayList<>();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        } catch (Exception ex) {
            log.error("台账快照查询失败: {}", ex.getMessage());
        }
        return out;
    }

    /**
     * 待人工接手的交付清单: 已建 MR 或已推分支, 但台账尚未确认合入的工单。
     *
     * 为何需要它: 交付卡片可能被群消息刷过去, 而 MR 不会自己合。没人在日报里看到它,
     * 它就会静默烂掉: 工单永远 OPEN、复现时继续提醒、日报"待处理"永远不降。
     * 日报每日重列一次就是它的兜底。
     *
     * 为何不能从 currentSnapshot() 推: {@link FixRecord} 里根本没有 mr_url/branch_name
     * (那两个列只在 updatePatchInfo/markMerged 路径上读写), 快照拿不到。
     *
     * 不按指纹去重(与 currentSnapshot 不同): updatePatchInfo 是按 **af_no 主键**写的,
     * 分支/MR 属于具体那一条工单行; 按 MAX(rowid) 取会把旧行上的 MR 信息遮掉。
     * 过滤条件用 merged_by IS NULL 而不是 resolve_status: markMerged 按 af_no 写,
     * 而 markStatus 按指纹的 MAX(rowid) 写, 两者可能落在不同行上——merged_by 才是
     * "这条交付确认合入了"的权威字段。
     *
     * 排序按 updated_at **升序**: 挂最久的排最前, 日报要的是催办而不是展示最新成果。
     */
    public List<PendingDelivery> pendingDeliveries() {
        String sql = "SELECT af_no, service, branch_name, mr_url, review_rounds, updated_at " +
                "FROM fix_record WHERE merged_by IS NULL " +
                "AND ((mr_url IS NOT NULL AND mr_url <> '') " +
                "  OR (branch_name IS NOT NULL AND branch_name <> '')) " +
                "ORDER BY updated_at ASC";
        List<PendingDelivery> out = new ArrayList<>();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new PendingDelivery(rs.getString("af_no"), rs.getString("service"),
                        rs.getString("branch_name"), rs.getString("mr_url"),
                        rs.getInt("review_rounds"), rs.getLong("updated_at")));
            }
        } catch (Exception ex) {
            log.error("待交付清单查询失败: {}", ex.getMessage());
        }
        return out;
    }

    /**
     * 待人工接手的一条交付。
     *
     * @param mrUrl 为空而 branchName 非空 = MR_FALLBACK(分支已推但 MR 未建成),
     *              需人工到仓库建 MR —— 这种比已建 MR 的更需要被看见
     */
    public record PendingDelivery(String afNo, String service, String branchName,
                                  String mrUrl, int reviewRounds, long updatedAt) {

        public boolean mrCreated() {
            return mrUrl != null && !mrUrl.isBlank();
        }
    }

    /** 全局统计(按指纹去重) */
    public Stats stats() {
        int open = 0, fixing = 0, silent = 0, resolved = 0, ignored = 0, wontfix = 0, exempted = 0, recurred = 0;
        int archived = 0;
        int transientCount = 0;
        int valid = 0, fp = 0;
        long hits = 0;
        for (FixRecord r : currentSnapshot()) {
            hits += r.hitCount();
            if (r.status().countsAsValidBug()) {
                valid++;
            } else if (r.status() == ResolveStatus.IGNORED) {
                fp++;
            }
            switch (r.status()) {
                case OPEN -> open++;
                case FIXING -> fixing++;
                case SILENT -> silent++;
                case RESOLVED -> resolved++;
                case IGNORED -> ignored++;
                case WONTFIX -> wontfix++;
                case EXEMPTED -> exempted++;
                case RECURRED -> recurred++;
                case ARCHIVED -> archived++;
                case TRANSIENT -> transientCount++;
            }
        }
        return new Stats(open, fixing, silent, resolved, ignored, wontfix, exempted, recurred,
                archived, transientCount, valid, fp, hits, countResolvedTickets());
    }

    /**
     * 工单口径的闭环数: 按行计、不按指纹去重, 故不受 currentSnapshot 的 MAX(rowid) 遮蔽。
     * 查询失败返回 0 而不是抛: 统计是观测性数据, 不该因为一次计数失败把整个 stats 端点拖垮。
     */
    private int countResolvedTickets() {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM fix_record WHERE resolve_status = ?")) {
            ps.setString(1, ResolveStatus.RESOLVED.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (Exception ex) {
            log.error("闭环工单计数失败: {}", ex.getMessage());
            return 0;
        }
    }

    private FixRecord read(ResultSet rs) throws Exception {
        return new FixRecord(
                rs.getString("af_no"),
                rs.getString("fingerprint"),
                rs.getString("service"),
                rs.getString("env"),
                rs.getString("exception"),
                rs.getString("location"),
                rs.getString("anchor_key"),
                rs.getInt("hit_count"),
                Math.max(1, rs.getInt("push_count")),
                rs.getLong("first_seen"),
                rs.getLong("last_seen"),
                rs.getString("root_cause"),
                rs.getString("confidence"),
                ResolveStatus.parse(rs.getString("resolve_status")),
                rs.getString("push_status"),
                rs.getString("report_path"),
                rs.getLong("next_remind_at"),
                rs.getString("note"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"));
    }
}
