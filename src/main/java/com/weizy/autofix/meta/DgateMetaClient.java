package com.weizy.autofix.meta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.context.CodeContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * dgate 数据网关表元数据客户端(元数据 API 通道, 不走 SQL 资源权限):
 *   dgate meta table list   <databaseUuid> --keyword <table>   → 行数/体积/描述
 *   dgate meta table indexes --database-uuid <uuid> --table <table> → 索引清单
 *   dgate meta crawl <dataSourceUuid> --db <db> --table <db.table>  → 元数据同步(异步)
 *
 * 只读元数据查询; 任何失败均优雅降级(返回 empty, 不阻断诊断流程)。
 * 成功结果进程内缓存(表结构变更频率低)。
 */
@Slf4j
@Component
public class DgateMetaClient {

    private final AutoFixProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    /** tableName -> TableMeta, 进程内缓存 */
    private final Map<String, CodeContext.TableMeta> cache = new ConcurrentHashMap<>();

    public DgateMetaClient(AutoFixProperties props) {
        this.props = props;
    }

    public boolean enabled() {
        return props.getDgate().isEnabled();
    }

    /**
     * 查一张表的元数据(索引/行数/体积/描述)。
     */
    public Optional<CodeContext.TableMeta> tableMeta(String database, String tableName) {
        if (!enabled()) {
            return Optional.empty();
        }
        String db = (database == null || database.isBlank())
                ? props.getDgate().getDefaultDatabase() : database;
        String dbUuid = props.getDgate().getDatabaseUuids().get(db);
        if (dbUuid == null) {
            log.debug("[dgate] 库 {} 未配置 databaseUuid, 跳过元数据", db);
            return Optional.empty();
        }
        CodeContext.TableMeta cached = cache.get(tableName);
        if (cached != null) {
            return Optional.of(cached);
        }
        try {
            CodeContext.TableMeta meta = queryTableMeta(db, dbUuid, tableName);
            if (meta != null) {
                cache.put(tableName, meta);
                return Optional.of(meta);
            }
        } catch (Exception ex) {
            log.warn("[dgate] 表 {} 元数据查询失败(降级跳过): {}", tableName, ex.getMessage());
        }
        return Optional.empty();
    }

    private CodeContext.TableMeta queryTableMeta(String db, String dbUuid, String tableName) throws Exception {
        // 1. 表信息(行数/体积/描述); TABLE_NOT_FOUND 时先触发元数据同步再重试一次
        JsonNode tableNode = findTable(db, dbUuid, tableName);
        if (tableNode == null) {
            log.info("[dgate] 表 {} 元数据未同步, 触发同步后重试", tableName);
            if (syncTableMeta(db, tableName)) {
                tableNode = findTable(db, dbUuid, tableName);
            }
        }
        if (tableNode == null) {
            return null;
        }
        CodeContext.TableMeta.TableMetaBuilder b = CodeContext.TableMeta.builder()
                .tableName(tableName)
                .description(tableNode.path("description").asText(null));
        JsonNode engine = tableNode.path("engineMeta");
        if (engine.has("numRows")) {
            b.numRows(engine.path("numRows").asLong());
        }
        if (engine.has("dataBytes")) {
            b.dataMb(engine.path("dataBytes").asLong() / 1024 / 1024);
        }

        // 2. 索引清单
        JsonNode data = run("meta", "table", "indexes",
                "--database-uuid", dbUuid, "--table", tableName);
        List<String> indexes = new ArrayList<>();
        if (data != null && data.isArray()) {
            for (JsonNode idx : data) {
                String name = idx.path("indexName").asText();
                List<String> cols = new ArrayList<>();
                idx.path("columnNames").forEach(c -> cols.add(c.asText()));
                indexes.add(name + "(" + String.join(",", cols) + ")");
            }
        }
        b.indexes(indexes);
        CodeContext.TableMeta meta = b.build();
        log.info("[dgate] 表 {} 元数据就绪: {}行 {}MB 索引{}个", tableName,
                meta.getNumRows(), meta.getDataMb(), indexes.size());
        return meta;
    }

    /** list --keyword 精确匹配表名 */
    private JsonNode findTable(String db, String dbUuid, String tableName) throws Exception {
        JsonNode data = run("meta", "table", "list", dbUuid, "--keyword", tableName);
        if (data != null && data.isArray()) {
            for (JsonNode t : data) {
                if (tableName.equals(t.path("name").asText())) {
                    return t;
                }
            }
        }
        return null;
    }

    /** 触发表级元数据同步并轮询任务(最多约20秒) */
    private boolean syncTableMeta(String db, String tableName) {
        try {
            String dsUuid = props.getDgate().getDataSourceUuids().get(db);
            if (dsUuid == null) {
                log.debug("[dgate] 库 {} 未配置 dataSourceUuid, 无法触发同步", db);
                return false;
            }
            JsonNode crawl = run("meta", "crawl", dsUuid, "--db", db, "--table", db + "." + tableName);
            String taskId = crawl == null ? null : crawl.path("taskId").asText(null);
            if (taskId == null || taskId.isBlank()) {
                return false;
            }
            for (int i = 0; i < 10; i++) {
                TimeUnit.SECONDS.sleep(2);
                JsonNode task = run("meta", "crawl", "--task", taskId);
                // 任务完成信号: completedAt 非空(信封 status 只表示命令执行成功, 不是任务状态)
                String completedAt = task == null ? "" : task.path("completedAt").asText("");
                String state = task == null ? "" : task.path("status").asText("");
                if (!completedAt.isBlank() || "COMPLETED".equalsIgnoreCase(state)) {
                    return true;
                }
                if ("FAILED".equalsIgnoreCase(state)) {
                    return false;
                }
            }
            return false;
        } catch (Exception ex) {
            log.warn("[dgate] 元数据同步失败: {}", ex.getMessage());
            return false;
        }
    }

    /** 执行 dgate 命令并解析 JSON 信封; status!=SUCCEEDED 抛异常 */
    private JsonNode run(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(props.getDgate().getExecutable());
        cmd.addAll(List.of(args));
        cmd.add("-o");
        cmd.add("json");

        Process p = new ProcessBuilder(cmd).start();
        String out;
        try {
            boolean done = p.waitFor(props.getDgate().getTimeoutSeconds(), TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                throw new IllegalStateException("dgate 超时: " + String.join(" ", args));
            }
            out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            p.destroyForcibly();
        }
        JsonNode root = mapper.readTree(out);
        String status = root.path("status").asText("");
        if (!"SUCCEEDED".equals(status)) {
            throw new IllegalStateException("dgate " + root.path("error").path("errorCode").asText(status)
                    + ": " + root.path("error").path("errorMessage").asText(""));
        }
        return root.get("data");
    }
}
