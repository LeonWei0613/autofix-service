package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.signal.FingerprintAggregator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Optional;

/**
 * SQLite 修复台账(单文件, 零运维): 降噪去重依据 + 误报率统计底账。
 */
@Slf4j
@Component
public class FixRecordStore {

    private final AutoFixProperties props;

    public FixRecordStore(AutoFixProperties props) {
        this.props = props;
    }

    private Connection open() throws Exception {
        Path db = Path.of(props.getWorkdir());
        Files.createDirectories(db);
        return DriverManager.getConnection("jdbc:sqlite:" + db.resolve("ledger.db"));
    }

    public void init() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS fix_record (
                  af_no TEXT PRIMARY KEY,
                  fingerprint TEXT NOT NULL,
                  service TEXT, env TEXT, exception TEXT, location TEXT,
                  hit_count INTEGER, first_seen INTEGER, last_seen INTEGER,
                  root_cause TEXT, confidence TEXT,
                  status TEXT, report_path TEXT,
                  created_at INTEGER, updated_at INTEGER
                );
                CREATE INDEX IF NOT EXISTS idx_fix_fp ON fix_record(fingerprint);
                """;
        try (Connection c = open(); Statement st = c.createStatement()) {
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    st.execute(sql);
                }
            }
            log.info("台账就绪: {}", Path.of(props.getWorkdir()).resolve("ledger.db"));
        } catch (Exception ex) {
            log.error("台账初始化失败: {}", ex.getMessage());
        }
    }

    public void insert(String afNo, FingerprintAggregator.AggregatedError agg,
                       Optional<LlmDiagnosis> diagnosis, boolean pushed, String reportPath) {
        String sql = "INSERT INTO fix_record (af_no, fingerprint, service, env, exception, location," +
                " hit_count, first_seen, last_seen, root_cause, confidence, status, report_path," +
                " created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        long now = System.currentTimeMillis() / 1000;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            var e = agg.getLast();
            ps.setString(1, afNo);
            ps.setString(2, agg.getFingerprint());
            ps.setString(3, e.getLogstore());
            ps.setString(4, agg.envLabel());
            ps.setString(5, e.getExceptionType());
            ps.setString(6, e.location());
            ps.setInt(7, agg.getCount());
            ps.setLong(8, agg.getFirstSeen());
            ps.setLong(9, agg.getLastSeen());
            ps.setString(10, diagnosis.map(LlmDiagnosis::getRootCause).orElse(null));
            ps.setString(11, diagnosis.map(LlmDiagnosis::confidenceLabel).orElse(null));
            ps.setString(12, pushed ? "PUSHED" : "LOCAL_ONLY");
            ps.setString(13, reportPath);
            ps.setLong(14, now);
            ps.setLong(15, now);
            ps.executeUpdate();
        } catch (Exception ex) {
            log.error("台账写入失败 {}: {}", afNo, ex.getMessage());
        }
    }

    /** 指纹最近一次推送时间(epoch 秒), 无则 empty */
    public Optional<Long> lastPushTime(String fingerprint) {
        String sql = "SELECT MAX(updated_at) FROM fix_record WHERE fingerprint=? AND status='PUSHED'";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fingerprint);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long t = rs.getLong(1);
                    if (t > 0) {
                        return Optional.of(t);
                    }
                }
            }
        } catch (Exception ex) {
            log.error("台账查询失败: {}", ex.getMessage());
        }
        return Optional.empty();
    }

    /** 重复指纹: 只累计计数不重推 */
    public void bump(String fingerprint, int count, long lastSeen) {
        String sql = "UPDATE fix_record SET hit_count=?, last_seen=?, updated_at=? WHERE fingerprint=? " +
                "AND af_no=(SELECT af_no FROM fix_record WHERE fingerprint=? ORDER BY updated_at DESC LIMIT 1)";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, count);
            ps.setLong(2, lastSeen);
            ps.setLong(3, System.currentTimeMillis() / 1000);
            ps.setString(4, fingerprint);
            ps.setString(5, fingerprint);
            ps.executeUpdate();
        } catch (Exception ex) {
            log.error("台账累计失败: {}", ex.getMessage());
        }
    }
}
