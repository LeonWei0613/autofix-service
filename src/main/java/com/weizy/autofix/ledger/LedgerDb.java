package com.weizy.autofix.ledger;

import com.weizy.autofix.config.AutoFixProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 台账库连接入口: fix_record(工单) 与 exemption(豁免规则) 同库不同表。
 *
 * 抽出来是为了让"库文件在哪"只有一处定义。两个 Store 各写一遍 open() 的话,
 * 改文件名或加连接参数时极易只改一处, 结果两张表落进两个 db 文件 ——
 * 表现为"豁免规则明明加了却不生效"这类查不出原因的故障。
 *
 * 每次操作开新连接(短连接): 单机低频(默认 30 分钟一轮, 每轮几十次查询),
 * SQLite 建连成本可忽略, 换来的是不必管理连接生命周期, 也不存在跨线程复用一个
 * Connection 的隐患(定时任务与 HTTP 管理接口是两个线程)。
 */
@Slf4j
@Component
public class LedgerDb {

    private final AutoFixProperties props;

    public LedgerDb(AutoFixProperties props) {
        this.props = props;
    }

    public Path dbFile() {
        return Path.of(props.getWorkdir()).resolve("ledger.db");
    }

    public Connection open() throws SQLException {
        try {
            Files.createDirectories(Path.of(props.getWorkdir()));
        } catch (IOException ex) {
            // 目录建不出来时 SQLite 会报一个更含糊的 "path to ... does not exist", 提前说清楚
            throw new SQLException("台账目录创建失败: " + props.getWorkdir(), ex);
        }
        return DriverManager.getConnection("jdbc:sqlite:" + dbFile());
    }

    /**
     * 执行以 ';' 分隔的 DDL 脚本。
     * 建表语句必须是 IF NOT EXISTS —— init() 每次启动都会跑, 重复执行不能报错。
     */
    public void execDdl(String ddl) throws SQLException {
        try (Connection c = open(); Statement st = c.createStatement()) {
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    st.execute(sql);
                }
            }
        }
    }
}
