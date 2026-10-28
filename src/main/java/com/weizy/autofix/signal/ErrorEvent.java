package com.weizy.autofix.signal;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条解析后的 ERROR 日志事件。
 * 日志 pattern: %d [%thread] %-5level %logger [%file : %line] - %msg
 *
 * 集合字段必须带 @Builder.Default: Lombok 的 @Builder 会忽略字段初始化表达式,
 * 未显式 set 时得到 null 而非空集合。当前 SlsErrorPuller.parse() 总会显式赋值,
 * 但任何新增的构造路径(如纯文本 ERROR 通道、单测造数据)一旦漏 set,
 * locateRepo() 里的 businessFrames.isEmpty() 就会 NPE。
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

    /** logId: 00044-172.16.1.249_uuid; 非 HTTP 入口(定时任务/MQ/Redis订阅)时为空 */
    private String logId;
    /** 机器 IP: SLS __source__ 优先, 缺失时回退 logId 内嵌 IP */
    private String hostIp;

    /** 异常类型, 如 org.springframework.dao.QueryTimeoutException */
    private String exceptionType;
    private String exceptionMsg;

    /** 全部 at 帧行 */
    @Builder.Default
    private List<String> stackLines = new ArrayList<>();
    /** com.xiaoluyy.* 业务帧, 形如 com.xiaoluyy.xxx.YyyClass$Inner.method(YyyClass.java:123) */
    @Builder.Default
    private List<String> businessFrames = new ArrayList<>();

    /** MyBatis 异常中 ### SQL: 提取的语句, 无则空 */
    private String sqlText;

    public String location() {
        if (file != null && line > 0) {
            return file + ":" + line;
        }
        return logger != null ? logger : "unknown";
    }

    /**
     * 不含行号的位置标识, 用于指纹计算。
     * 行号会随发布漂移, 进了指纹会让同一个未修问题每次发版都变成新指纹。
     * 展示用 location()(带行号, 方便定位), 指纹用本方法。
     */
    public String stableLocation() {
        if (file != null && !file.isBlank()) {
            return file;
        }
        return logger != null ? logger : "unknown";
    }
}
