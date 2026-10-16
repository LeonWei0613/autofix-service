package com.weizy.autofix.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AutoFix 全量配置。占位值见 application.yml, 密钥走环境变量或 application-local.yml(不入库)。
 */
@Data
@ConfigurationProperties(prefix = "autofix")
public class AutoFixProperties {

    private Sls sls = new Sls();
    private Env env = new Env();
    private Mask mask = new Mask();
    private Llm llm = new Llm();
    private DingTalk dingtalk = new DingTalk();
    private Dedup dedup = new Dedup();
    private Schedule schedule = new Schedule();
    private Dgate dgate = new Dgate();

    /** logstore -> 本地仓库路径, 代码上下文源(只读) */
    private Map<String, String> repos = new LinkedHashMap<>();

    /** 台账/报告/游标目录 */
    private String workdir = System.getProperty("user.home") + "/.autofix";

    @Data
    public static class Sls {
        private String endpoint = "https://cn-beijing.log.aliyuncs.com";
        private String accessKeyId = "";
        private String accessKeySecret = "";
        private String project = "prod-xiaolu-logback";
        /** 逗号分隔 */
        private String logstores = "cloudonlineapi";
        private String query = "\" ERROR \" logId";
        /** 无游标时首次回看窗口 */
        private int lookbackMinutes = 60;
    }

    @Data
    public static class Env {
        /** 网段通配(逗号分隔); 空表示不过滤 */
        private String ipFilters = "";
    }

    @Data
    public static class Mask {
        private boolean enabled = true;
    }

    @Data
    public static class Llm {
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        private String apiKey = "";
        private String model = "qwen-max";
        private int timeoutSeconds = 120;
        /** 喂给 LLM 的代码上下文总字符上限, 防止 token 超限 */
        private int maxInputChars = 18000;
    }

    @Data
    public static class DingTalk {
        private String webhook = "";
        private String secret = "";
    }

    @Data
    public static class Dedup {
        /** 同一指纹重推最小间隔(小时) */
        private int rePushHours = 24;
    }

    @Data
    public static class Schedule {
        private int pullIntervalMinutes = 30;
        /** @Scheduled fixedDelay 毫秒 */
        private long fixedDelayMs = 1800000;
    }

    /** dgate 数据网关: 表元数据实查(索引/行数/体积), 用于 LLM 诊断前核对 */
    @Data
    public static class Dgate {
        private boolean enabled = false;
        /** dgate 可执行文件(PATH 或绝对路径) */
        private String executable = "dgate";
        private int timeoutSeconds = 30;
        /** 默认库名(表→库推导, cloud 系 his_* 表多在 tcm_ms) */
        private String defaultDatabase = "";
        /** 库名 -> databaseUuid (元数据查询) */
        private Map<String, String> databaseUuids = new LinkedHashMap<>();
        /** 库名 -> dataSourceUuid (元数据同步触发) */
        private Map<String, String> dataSourceUuids = new LinkedHashMap<>();
    }

    public boolean ready() {
        return !sls.getAccessKeyId().isBlank()
                && !sls.getAccessKeySecret().isBlank()
                && !llm.getApiKey().isBlank()
                && !dingtalk.getWebhook().isBlank();
    }
}
