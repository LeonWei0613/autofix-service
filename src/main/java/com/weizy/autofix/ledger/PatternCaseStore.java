package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 模式案例库(执行态, V2.2): 每次自动修复记一条案例。
 *
 * 这是模式**成熟度**的唯一数据源(方案决策 8): 案例数/回滚率由聚合查询得出,
 * 不在模式文件里冗余存计数, 避免文件与库双写不一致。
 * 只有命中模式的自动修复才记案例(pattern_key 非空)——成熟度衡量的是
 * "这个模式的历史判断可信度", 未命中模式的通用修复没有模式可归属。
 *
 * outcome 三态: STABLE(产出并通过审查) / REJECTED(审查未通过) / ROLLED_BACK(合入后被回滚)。
 */
@Slf4j
@Component
public class PatternCaseStore {

    private final LedgerDb db;

    public PatternCaseStore(LedgerDb db) {
        this.db = db;
    }

    @PostConstruct
    public void init() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS pattern_case (
                  case_id INTEGER PRIMARY KEY AUTOINCREMENT,
                  pattern_key TEXT NOT NULL,
                  af_no TEXT NOT NULL,
                  diff_summary TEXT,
                  outcome TEXT NOT NULL,
                  occurred_at INTEGER
                );
                CREATE INDEX IF NOT EXISTS idx_case_pattern ON pattern_case(pattern_key);
                """;
        try {
            db.execDdl(ddl);
            log.info("模式案例库就绪: {}", db.dbFile());
        } catch (Exception ex) {
            // 与 fix_record 同纪律: 案例写不进去 = 成熟度统计失真, V2.3 免审准入会建立在
            // 错误数据上, 这种静默失效必须用启动失败换人来看见
            throw new IllegalStateException("模式案例库初始化失败: " + db.dbFile(), ex);
        }
    }

    /** 记一条案例; 同一工单重跑审查不重复记(af_no 幂等) */
    public void insert(String patternKey, String afNo, String diffSummary, String outcome) {
        if (patternKey == null || patternKey.isBlank() || afNo == null || afNo.isBlank()) {
            return;
        }
        String sql = "INSERT INTO pattern_case (pattern_key, af_no, diff_summary, outcome, occurred_at) " +
                "SELECT ?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM pattern_case WHERE af_no=?)";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, patternKey);
            ps.setString(2, afNo);
            ps.setString(3, diffSummary);
            ps.setString(4, outcome);
            ps.setLong(5, System.currentTimeMillis() / 1000);
            ps.setString(6, afNo);
            ps.executeUpdate();
        } catch (Exception ex) {
            // 案例属增强数据: 写失败不阻断补丁主流程, 但必须留下声音(成熟度会少一笔)
            log.error("模式案例写入失败 {} {}: {}", patternKey, afNo, ex.getMessage());
        }
    }

    /** 合入后被回滚(人工 revert 后调): STABLE -> ROLLED_BACK, 回滚率由此聚合 */
    public boolean markRolledBack(String afNo) {
        String sql = "UPDATE pattern_case SET outcome='ROLLED_BACK' WHERE af_no=? AND outcome='STABLE'";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, afNo);
            return ps.executeUpdate() > 0;
        } catch (Exception ex) {
            log.error("模式案例回滚标记失败 {}: {}", afNo, ex.getMessage());
            return false;
        }
    }

    /** 某模式当前累计案例(总案例/回滚数)——V2.3 免审准入与日报成熟度分节的输入 */
    public Optional<CaseStat> statsOf(String patternKey) {
        String sql = "SELECT COUNT(*) AS total, " +
                "SUM(CASE WHEN outcome='ROLLED_BACK' THEN 1 ELSE 0 END) AS rolled " +
                "FROM pattern_case WHERE pattern_key=?";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, patternKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt("total") > 0) {
                    return Optional.of(new CaseStat(patternKey, rs.getInt("total"), rs.getInt("rolled")));
                }
            }
        } catch (Exception ex) {
            log.error("模式案例统计失败 {}: {}", patternKey, ex.getMessage());
        }
        return Optional.empty();
    }

    /** 全部有案例的模式(按案例数降序); 日报与 admin 用 */
    public List<CaseStat> statsAll() {
        String sql = "SELECT pattern_key, COUNT(*) AS total, " +
                "SUM(CASE WHEN outcome='ROLLED_BACK' THEN 1 ELSE 0 END) AS rolled " +
                "FROM pattern_case GROUP BY pattern_key ORDER BY total DESC";
        List<CaseStat> out = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new CaseStat(rs.getString("pattern_key"), rs.getInt("total"), rs.getInt("rolled")));
            }
        } catch (Exception ex) {
            log.error("模式案例汇总失败: {}", ex.getMessage());
        }
        return out;
    }

    /** @param total 该模式累计案例数(含 REJECTED); @param rolled 其中被回滚的案例数 */
    public record CaseStat(String patternKey, int total, int rolled) {

        /** 回滚率(0~1); 成熟度准入要求 0 */
        public double rollbackRate() {
            return total == 0 ? 0 : rolled * 1.0 / total;
        }

        public String brief() {
            return total + " 例, 回滚 " + rolled;
        }
    }
}
