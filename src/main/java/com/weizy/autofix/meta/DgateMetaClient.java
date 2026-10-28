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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * dgate 数据网关表元数据客户端(元数据 API 通道, 不走 SQL 资源权限):
 *   dgate meta table list   <databaseUuid> --keyword <table>   → 行数/体积/描述
 *   dgate meta table indexes --database-uuid <uuid> --table <table> → 索引清单
 *   dgate meta crawl <dataSourceUuid> --db <db> --table <db.table>  → 元数据同步(异步)
 *
 * 元数据接口没有"全局表搜索", 查一张表必须先知道它在哪个库;
 * 库由候选序自动定位(表级显式映射 > 服务级候选 > 兜底库), 按序试到命中为止。
 *
 * 只读元数据查询; 任何失败均优雅降级(返回 empty, 不阻断诊断流程)。
 * 成功/未命中结果进程内缓存(表结构变更频率低)。
 */
@Slf4j
@Component
public class DgateMetaClient {

    private final AutoFixProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    /** tableName -> TableMeta, 进程内缓存 */
    private final Map<String, CodeContext.TableMeta> cache = new ConcurrentHashMap<>();
    /** 查不到的表: 避免每轮对同一张表重复跑完整个候选库序列 */
    private final Set<String> missCache = ConcurrentHashMap.newKeySet();

    public DgateMetaClient(AutoFixProperties props) {
        this.props = props;
    }

    public boolean enabled() {
        return props.getDgate().isEnabled();
    }

    /**
     * 查一张表的元数据(索引/行数/体积/描述), 库自动定位。
     *
     * @param tableName 表名
     * @param logstore  服务名(用于 serviceDatabases 候选定位), 可为 null
     */
    public Optional<CodeContext.TableMeta> tableMeta(String tableName, String logstore) {
        if (!enabled() || tableName == null || tableName.isBlank()) {
            return Optional.empty();
        }
        CodeContext.TableMeta cached = cache.get(tableName);
        if (cached != null) {
            return Optional.of(cached);
        }
        if (missCache.contains(tableName)) {
            return Optional.empty();
        }
        for (String db : candidateDatabases(tableName, logstore)) {
            String dbUuid = props.getDgate().getDatabaseUuids().get(db);
            if (dbUuid == null) {
                log.debug("[dgate] 库 {} 未配置 databaseUuid, 跳过", db);
                continue;
            }
            try {
                CodeContext.TableMeta meta = queryTableMeta(db, dbUuid, tableName);
                if (meta != null) {
                    meta.setDatabase(db);
                    cache.put(tableName, meta);
                    return Optional.of(meta);
                }
            } catch (Exception ex) {
                log.warn("[dgate] 表 {} 在库 {} 元数据查询失败(试下一个候选库): {}", tableName, db, ex.getMessage());
            }
        }
        log.info("[dgate] 表 {} 在候选库{}中均未命中, 本轮降级为无元数据诊断",
                tableName, candidateDatabases(tableName, logstore));
        missCache.add(tableName);
        return Optional.empty();
    }

    /** 候选库序: 表级显式映射(精确 > 前缀通配) > 服务级候选 > 兜底库 */
    List<String> candidateDatabases(String tableName, String logstore) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> en : props.getDgate().getTableDatabases().entrySet()) {
            String key = en.getKey() == null ? "" : en.getKey().trim();
            boolean hit = key.endsWith("*")
                    ? tableName.startsWith(key.substring(0, key.length() - 1))
                    : key.equals(tableName);
            if (hit) {
                addDb(out, en.getValue());
            }
        }
        String svc = logstore == null ? null : props.getDgate().getServiceDatabases().get(logstore);
        if (svc != null) {
            for (String db : svc.split(",")) {
                addDb(out, db);
            }
        }
        addDb(out, props.getDgate().getDefaultDatabase());
        return out;
    }

    private static void addDb(List<String> out, String db) {
        if (db != null && !db.isBlank() && !out.contains(db.trim())) {
            out.add(db.trim());
        }
    }

    private CodeContext.TableMeta queryTableMeta(String db, String dbUuid, String tableName) throws Exception {
        // 1. 表信息(行数/体积/描述); TABLE_NOT_FOUND 时先触发元数据同步再重试一次
        JsonNode tableNode = findTable(db, dbUuid, tableName);
        if (tableNode == null) {
            // 未命中先试一次元数据同步; 未配 dataSourceUuid 的库会直接返回 false(候选序试下一个库)
            log.debug("[dgate] 表 {} 在库 {} 未命中, 尝试同步元数据后重试", tableName, db);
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
        log.info("[dgate] 表 {}.{} 元数据就绪: {}行 {}MB 索引{}个", db, tableName,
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
