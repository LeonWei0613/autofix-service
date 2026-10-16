package com.weizy.autofix.signal;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条解析后的 ERROR 日志事件。
 * 日志 pattern: %d [%thread] %-5level %logger [%file : %line] - %msg
 */
@Data
@Builder
public class ErrorEvent {
    /** 来源 logstore(即服务名) */
    private String logstore;
    /** 原始全文(多行含堆栈) */
    private String raw;
    /** 日志时间(epoch 秒) */
    private long timestamp;
    private String timeText;
    private String level;
    private String thread;
    private String logger;
    private String file;
    private int line;
    /** 首行消息 */
    private String message;

    /** logId: 00044-172.16.1.249_uuid */
    private String logId;
    /** 从 logId 提取的机器 IP, 无 logId 时为空 */
    private String hostIp;

    /** 异常类型, 如 org.springframework.dao.QueryTimeoutException */
    private String exceptionType;
    private String exceptionMsg;

    /** 全部 at 帧行 */
    private List<String> stackLines = new ArrayList<>();
    /** com.xiaoluyy.* 业务帧, 形如 com.xiaoluyy.xxx.YyyClass$Inner.method(YyyClass.java:123) */
    private List<String> businessFrames = new ArrayList<>();

    /** MyBatis 异常中 ### SQL: 提取的语句, 无则空 */
    private String sqlText;

    public String location() {
        if (file != null && line > 0) {
            return file + ":" + line;
        }
        return logger != null ? logger : "unknown";
    }
}
