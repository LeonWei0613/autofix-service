package com.weizy.autofix.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
    private Filter filter = new Filter();
    private Schedule schedule = new Schedule();
    private Dgate dgate = new Dgate();
    private Mcp mcp = new Mcp();
    private Git git = new Git();
    private Status status = new Status();
    private Digest digest = new Digest();
    private Exempt exempt = new Exempt();
    private Pattern pattern = new Pattern();
    private Report report = new Report();
    private Patch patch = new Patch();
    private Grading grading = new Grading();
    private Tier tier = new Tier();
    private Reproduction reproduction = new Reproduction();
    private Mr mr = new Mr();
    private Transiency transiency = new Transiency();
    private Pipeline pipeline = new Pipeline();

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
        /**
         * SLS 全文查询语句。
         * 禁加 logId 等 AND 条件: 定时任务/MQ 消费/Redis 订阅/异步线程池的 ERROR 无 logId,
         * 加了会整类漏报。级别过滤由 SlsErrorPuller.parse() 按解析出的级别字段二次校验。
         */
        private String query = "\" ERROR \"";
        /** 无游标时首次回看窗口 */
        private int lookbackMinutes = 60;
    }

    @Data
    public static class Env {
        /** 网段通配(逗号分隔); 空表示不过滤 */
        private String ipFilters = "";
        /** 环境标签(展示用), 如 生产/预发; 空则只显示机器 IP。网段语义由配置决定, 不写死在代码里 */
        private String label = "";
    }

    @Data
    public static class Transiency {
        /**
         * 总开关(回滚用): false 时判定恒不疑似、观察态不复查, 完全恢复现状链路。
         * 机制自身的风险不是误拦(升级路径兜底)而是口径变化, 留一个一键退出的口。
         */
        private boolean enabled = true;
        /**
         * 观察窗(分钟) = 调度周期 30min + 余量: 到期复查时下一轮拉取窗口必然已覆盖
         * 观察行的 last_seen 之后, 复现会被 bump 记到, 未复现则可安全归档。
         */
        private int observeMinutes = 35;
        /**
         * 疑似判定的事件 span 上限(分钟): 发版是分钟级事件, 真业务错误随流量零散分布。
         * 分水岭是短命聚集 vs 持续复现, 不是异常类型(同类型持续 226 分钟的 AF-20261022-732
         * 是真故障, 必须推)。
         */
        private int spanMinutes = 10;
    }

    @Data
    public static class Mask {
        private boolean enabled = true;
    }

    @Data
    public static class Llm {
        private String baseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";
        private String apiKey = "";
        /** 代码兜底默认模型(配置缺字段时回落); 主用模型以 application*.yml 的 llm.model 为准, 必须落在 token plan 固定模型集合内 */
        private String model = "qwen3.8-max";
        private int timeoutSeconds = 120;
        /** 喂给 LLM 的代码上下文总字符上限, 防止 token 超限 */
        private int maxInputChars = 18000;
    }

    @Data
    public static class DingTalk {
        private String webhook = "";
        private String secret = "";
        /** Stream 模式: 企业内部应用 AppKey(开放平台应用凭证页) */
        private String appKey = "";
        /** Stream 模式: 企业内部应用 AppSecret */
        private String appSecret = "";
        /** 机器人编码(通常等于 AppKey) */
        private String robotCode = "";
        /** Stream 入站开关: false 时不建长连接(不影响 webhook 出站) */
        private boolean streamEnabled = false;
        /** 会话白名单(逗号分隔 conversationId): 空=全部响应 */
        private String allowedConversations = "";

        public boolean streamConfigured() {
            return streamEnabled && appKey != null && !appKey.isBlank()
                    && appSecret != null && !appSecret.isBlank();
        }
    }

    @Data
    public static class Dedup {
        /** 同一指纹重推最小间隔(小时); 仅在 remindBackoffHours 为空时作兜底 */
        private int rePushHours = 24;
        /**
         * OPEN 状态的提醒退避序列(小时, 逗号分隔)。
         * 第 N 次推送后隔 backoff[N-1] 小时才允许再提醒, 超出序列长度用最后一个值。
         * 目的: 未修的问题不该每 24h 刷一次群(一周 7 张同样的卡片),
         * 但也不能彻底沉默——退避后每次提醒都带累计次数, 反而更能推动人去修。
         */
        private String remindBackoffHours = "24,72,168";
    }

    /** 问题解决状态机: 自动静默探测与转正 */
    @Data
    public static class Status {
        /** 是否启用自动静默探测(关闭后只能人工标状态) */
        private boolean autoDetectEnabled = true;
        /**
         * 连续多少小时未复现 -> 自动转 SILENT(待确认已解决)。
         * 必须设得比低频错误的周期长: 一个日级错误若用 24h 会 OPEN/SILENT 反复横跳。
         */
        private int silenceHours = 72;
        /** SILENT 满多少天 -> 自动转 RESOLVED(不再进待确认清单) */
        private int autoResolveDays = 7;
    }

    /** 每日状态汇总卡片: webhook 机器人改不了已发消息, 只能新发一张反映全局的 */
    @Data
    public static class Digest {
        private boolean enabled = true;
        /** Spring cron 表达式, 默认每天 09:00 */
        private String cron = "0 0 9 * * ?";
        /** 无任何未关闭项时是否仍发(心跳价值: 证明拉取与推送链路还活着) */
        private boolean sendWhenEmpty = true;
        /** 长期未修 Top N */
        private int topStale = 3;
    }

    /**
     * 豁免: 确有问题但业务上不治理(历史功能不能随便改/风险已接受)。
     *
     * 与 IGNORED(误报)必须分开统计: 误报是工具判错了, 计入误报率;
     * 豁免是工具判对了但不可动, 计入误报率会白白拉低工具质量指标。
     * 两者都不提醒, 但豁免项仍累计命中次数, 命中激增时在汇总卡高亮。
     */
    @Data
    public static class Exempt {
        private boolean enabled = true;
        /** 声明式规则(随工程进版本库); 运行时通过 HTTP 加的规则存 SQLite, 两处合并生效 */
        private List<Rule> rules = new ArrayList<>();
        /** 单轮豁免命中占总事件比例超过该值时, 在汇总卡里告警(防止豁免变成黑洞)。
         *  只统计**未标 expected** 的规则——刻意豁免的量已有人背书, 算进来会让告警永远红着 */
        private int alertRatioPercent = 50;

        @Data
        public static class Rule {
            /** FINGERPRINT | EXCEPTION | LOCATION | SQL_TABLE | MESSAGE_REGEX */
            private String scope = "";
            private String pattern = "";
            /** 豁免原因(必填: 无原因就无法事后审计这条规则该不该继续生效) */
            private String reason = "";
            /**
             * true = 刻意豁免(团队已明确决议不治理, 如支付/退款全链路),
             * 其命中量不计入 alert-ratio-percent 占比告警。
             *
             * 默认 false 是刻意的: 告警的存在意义就是抓"规则写宽了悄悄吞真 bug",
             * 新规则默认应被它盯着, 要人显式背书才能免监督。
             *
             * **以配置为准**(与 reason 不同): 启动时会把已存在行的 expected 对齐到这里的值。
             * 理由与陷阱详见 ExemptionStore.syncFromConfig 注释。
             */
            private boolean expected = false;
        }
    }

    /** 信号过滤: 在指纹聚合前丢弃不该进入诊断的事件 */
    @Data
    public static class Filter {
        /**
         * 抑制的异常类名(逗号分隔, endsWith 匹配, 简单名或全限定名均可)。
         * 用于业务代码主动抛出的挡板/校验异常——它们是预期保护行为, 推送即误报。
         */
        private String suppressExceptions = "";
    }

    @Data
    public static class Schedule {
        private int pullIntervalMinutes = 30;
        /** @Scheduled fixedDelay 毫秒 */
        private long fixedDelayMs = 1800000;
    }

    /**
     * 流水线级护栏。
     *
     * 为什么需要单独一段: patch.max-per-run 只管补丁链路(worktree/mvn/MR), 而**诊断与卡片
     * 推送此前没有任何闸门**——processOne 里豁免/延迟确认/退避三道门之后, 每条新指纹都会
     * 无条件跑一次 LLM 诊断并推一张钉钉卡片。接大流量 logstore 时这就是失控点。
     */
    @Data
    public static class Pipeline {
        /**
         * 每轮最多诊断几条(建上下文 + 调 LLM + 推卡片); 超出的只累计台账计数, 顺延下轮。
         *
         * 这是**防失控护栏而非日常限流**: 实测 31 轮里每轮只有 1~3 个指纹, 日常根本碰不到。
         * 它挡的是"接入新 logstore 首轮"这种爆发——doctor-service 一周 15873 行 ERROR,
         * 8h 回看窗口一次性涌进来就是几十个新指纹, 每个约 90s 诊断 + 一张卡片,
         * 单轮拖到 45 分钟且把钉钉群刷爆, 而**推送是不可逆的**(发出去的卡片收不回)。
         *
         * 设 10 而不是更小: 排序按命中次数降序, 预算太小会让低频问题长期排不上号(饥饿)。
         * 真要日常触发, 说明信号源暴涨, 该看日志而不是调大这个值。
         */
        private int maxDiagnosePerRun = 10;
    }

    /**
     * 代码切片读取的 git 引用。
     * 生产一般跑 master, 而本地工作副本常停在功能分支 —— 直读工作区文件会造成
     * 行号漂移、方法体与线上不一致, 诊断结论不可信。固定按 ref 用 git 只读命令取文件内容,
     * 既不干扰本地开发分支, 也天然支持多模块仓库(路径从 git 索引里拿, 不假设 src/main/java 在根)。
     */
    @Data
    public static class Git {
        /** 默认引用(分支名/tag/commit 均可); 留空则直读工作区文件 */
        private String ref = "master";
        /** 仓库名 -> 覆盖默认引用(某仓库主干不叫 master 时用) */
        private Map<String, String> refs = new LinkedHashMap<>();
        /** 本地缺该引用时是否回退读工作区文件(否则该类无代码切片) */
        private boolean fallbackToWorktree = true;
    }

    /** dgate 数据网关: 表元数据实查(索引/行数/体积), 用于 LLM 诊断前核对 */
    @Data
    public static class Dgate {
        private boolean enabled = false;
        /** dgate 可执行文件(PATH 或绝对路径) */
        private String executable = "dgate";
        private int timeoutSeconds = 30;
        /** 兜底库名(候选均不命中时用, cloud 系 his_* 表多在 tcm_ms) */
        private String defaultDatabase = "";
        /**
         * 服务(logstore) -> 候选库名(逗号分隔, 按序试到命中为止)。
         * dgate 元数据无"全局表搜索", 必须知道表在哪个库才能查; 一个服务常跨多库。
         */
        private Map<String, String> serviceDatabases = new LinkedHashMap<>();
        /** 表名/前缀通配(如 xlyy_order_*) -> 库名; 优先级高于 serviceDatabases, 用于跳库例外 */
        private Map<String, String> tableDatabases = new LinkedHashMap<>();
        /** 库名 -> databaseUuid (元数据查询) */
        private Map<String, String> databaseUuids = new LinkedHashMap<>();
        /** 库名 -> dataSourceUuid (元数据同步触发) */
        private Map<String, String> dataSourceUuids = new LinkedHashMap<>();
    }

    /**
     * linglu MCP 客户端(2026-11-16 接入)。
     * linglu 是公司生产工单排查平台, 经 MCP 暴露 sls_search / search_knowledge 等 14 个工具。
     * 对本工程的价值不是"多一个日志源"(SLS 已用 aliyun-log SDK 直连), 而是能按 logId
     * 或任意 query 反查**同一次请求的其它日志行**——ERROR 行本身往往不含入参,
     * 而根因常在入参里(AF-20261109-335 就是把空 orderId 误判成 patientAge 缺失)。
     */
    @Data
    public static class Mcp {
        /** 总开关。令牌缺失时必须保持 false, 否则每轮都会连接失败刷错误日志 */
        private boolean enabled = false;
        /** MCP 服务基址(不含路径)。SDK 要求 baseUrl 与 endpoint 分开传 */
        private String baseUrl = "https://linglu.xiaoluyy.com";
        /** MCP 端点路径 */
        private String endpoint = "/mcp";
        /** Bearer 令牌, **不含** "Bearer " 前缀(前缀由代码拼), 值走环境变量或 application-local.yml */
        private String token = "";
        /** 单次 tools/call 超时。sls_search 查大时间窗可能几十秒, 故显著大于 dgate 的 30s */
        private int requestTimeoutSeconds = 90;
        /**
         * 工具白名单。**空 = 一个都不允许**, 不是全放开:
         * 自动链路里一旦让 LLM 自主选工具, 白名单是唯一挡住副作用的闸门
         * (14 个工具里 dws/submit_feedback/dgate_exec_sql 都有写副作用),
         * 所以这道的默认必须是"关"而不是"开"。
         */
        private List<String> allowedTools = new ArrayList<>();

        /** 按 logId 反查同请求上下文的参数(诊断输入增强) */
        private RequestContext requestContext = new RequestContext();

        /** 开关开着且令牌非空才可用; 二者缺一律视为未接入(调用方应静默降级) */
        public boolean usable() {
            return enabled && token != null && !token.isBlank();
        }

        public boolean toolAllowed(String name) {
            if (name == null || name.isBlank()) {
                return false;
            }
            String n = name.trim();
            for (String t : allowedTools) {
                if (t != null && n.equals(t.trim())) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 按 logId 反查同请求上下文的参数。
         *
         * 为何要独立开关(而不是只看 mcp.enabled): 这一步会给**每条有 logId 的工单**加一次
         * 外部调用, 而诊断预算本就是瓶颈(实测出现过"4 个指纹因预算用尽被顺延")。
         * 单独一个开关能关掉这一步而保留 MCP 其他用法(如人工 probe 排障)。
         */
        @Data
        public static class RequestContext {
            private boolean enabled = true;
            /**
             * 时间窗: ERROR 之前多少秒。[begin] 与 ERROR 属同一次请求, 通常只差秒级,
             * 留 5 分钟余量是容忍慢接口与队列等待。窗太窄会漏掉 [begin], 太宽则召回无关行。
             */
            private int windowBeforeSeconds = 300;
            /** 时间窗: ERROR 之后多少秒。留给 [end] 行(含耗时)与异常后的收尾日志 */
            private int windowAfterSeconds = 60;
            /**
             * 拉多少行。实测一次请求可达 20+ 行(含 OSS 上传等子步骤), 给到 40 留余量。
             * 注意: linglu 返回的"共 N 条"是**实际返回条数**而不是总命中数,
             * 这个值小了会静默丢掉 [begin] 行(它是最早的一条, 而默认最新在前)。
             */
            private int maxLines = 40;
            /** 时间线保留行数上限。超出时按优先级裁剪(首尾 > ERROR/WARN > 其余按时间序) */
            private int timelineMaxLines = 15;
            /** 时间线每行消息的最大长度。15 行 * 160 字 ≈ 2.4K, 不至于把 prompt 撑爆 */
            private int timelineLineMaxChars = 160;
            /** requestParam 最大长度: 有的接口入参是整个大 JSON, 不裁会单独吃掉几千字符 */
            private int paramMaxChars = 600;
        }
    }

    /**
     * 模式库(V2.1): 已知问题的根因/修复模板。
     * 声明态 markdown 文件随版本库(人/agent 可直接读写、git 可 review);
     * 成熟度(案例数/回滚率)是运行时数据, V2.2 落 pattern_case 表, 不在文件里存。
     */
    @Data
    public static class Pattern {
        private boolean enabled = true;
        /** 模式库目录(相对工作目录或绝对路径); 文件格式见 patterns/ 内示例 */
        private String location = "patterns";
    }

    /** 报告产出 */
    @Data
    public static class Report {
        /**
         * 完整诊断报告双写至被治理工程 {repo}/.autofix/AF-xxx_修复报告.md,
         * 让一线开发在自己仓库里就能 grep 到历史诊断; dryRun 不双写。
         */
        private boolean repoCopyEnabled = true;
    }

    /**
     * V2.2 半自动闭环总开关。三态而不是两个 bool:
     * off/dry-run/full 描述的是同一条链路走到哪一段, 用 mode 能避免
     * "enabled=false 但其实还想跑 gate"这种靠 bool 组合猜语义的配置。
     * 上线步骤要求先 dry-run 干跑一周(只产补丁与 gate 报告, 不碰远端), 再切 full。
     */
    @Data
    public static class Patch {
        /** off = 纯诊断(V1 形态); dry-run = 补丁+审查+报告, 不建分支不提 MR; full = 分支+MR 全链路 */
        private String mode = "off";

        public boolean off() {
            return "off".equalsIgnoreCase(mode);
        }

        public boolean dryRun() {
            return "dry-run".equalsIgnoreCase(mode) || "dryrun".equalsIgnoreCase(mode);
        }

        public boolean full() {
            return "full".equalsIgnoreCase(mode);
        }

        /** 每轮最多跑几条补丁链路: mvn compile 是分钟级动作, 不限额会把整轮拉取拖死 */
        private int maxPerRun = 1;
        /** 审查轮数上限(方案决策 4: 轮数上限 5 是成本护栏) */
        private int maxReviewRounds = 5;
        /**
         * 通过所需的最少连续全绿轮数。默认 1(单轮通过)。
         *
         * 原设计是 2("防止一次侥幸通过"), 但 4 个 gate 里 compile/unit-test/security-scan
         * 都是**确定性**判定——同一补丁重跑结果必然相同, 第二轮零信息增量;
         * 唯一随机的 diff-checklist 重跑只是再掷一次骰子, LLM 每轮都能生成新 nitpick,
         * greenStreak 随时归零。T3 实测 -637 第 3 轮全绿、第 4 轮又红, 4 轮烧掉 1173s
         * 仍 REVIEW_FAILED——双轮全绿在随机裁判下是低概率出口, 不是稳定性证据。
         *
         * 兜底改由四处承担: confidence 必须 high、lineVerified 必须为 true(代码版本校验,
         * **客观**信号——confidence 是模型自评的, 2026-11-09 实测只换模型就能在证据
         * 一字未变时把它从 medium 翻到 high, 单靠它守不住这道门; 详见 ReviewPipeline 类注释)、
         * full 模式 MR 由人工点合并、pattern_case 积累成熟度。配 <1 按 1 处理。
         */
        private int minGreenRounds = 1;
        /**
         * 审查/修订 prompt 里 diff 的字符预算。
         *
         * 原为硬编码 6000。T3 实测 -637 带新增测试文件的 diff 被截断, 审查 finding 直接写
         * "被截断...证据不足", 而 REVIEW_SYSTEM_PROMPT 铁律第 3 条要求"证据不足宁可
         * passed=false"——**截断自己制造了否决理由**; revise prompt 同样截断, 模型看不到
         * 自己的完整补丁, 却被要求输出"完整 diff", 无从遵守。
         *
         * 与 llm.max-input-chars 无关(那个只管诊断阶段的代码切片预算)。
         */
        private int reviewDiffChars = 12000;
        /** 被治理工程 JDK 目录; 空=继承本进程 JAVA_HOME(autofix 与被治理工程同为 JDK21) */
        private String javaHome = "";
        /**
         * worktree 根目录; 空=各被治理仓库同级 .autofix-wt。
         * 注意这里配的是**根**, 子目录名由 WorktreeManager 拼成
         * {service}-{afNo}-{runId}(带随机 runId 做并发隔离), 不可配。
         */
        private String worktreeRoot = "";
        /** 补丁提交的 git author(独立于开发机全局配置, MR 里一眼能认出是系统产出) */
        private String gitAuthorName = "autofix-bot";
        private String gitAuthorEmail = "autofix@xiaoluyy.local";
        /** 只对这些 logstore 工程启用补丁链路(干跑灰度用); 空=全部 */
        private List<String> includeServices = new ArrayList<>();
        /**
         * corrupt patch 的格式重试次数(PatchFormatFixer)。
         * 0 = 关掉, 恢复"生成预校验失败即 ABORTED"的原行为(回滚开关)。
         * 默认 1: 格式订正是确定性任务, 一次不成就说明模型能力不足, 多轮只是烧 token。
         */
        private int formatFixAttempts = 1;
        /** 补丁链路各步命令超时(秒) */
        private int compileTimeoutSeconds = 300;
        private int testTimeoutSeconds = 600;
        private int gitTimeoutSeconds = 60;
        /**
         * git apply 是否忽略**上下文行**的空白差异(--ignore-whitespace)。默认 true。
         *
         * 2026-11-06 AF-20261106-425 回放的字节级取证: 补丁的修复逻辑与目标文件路径全对,
         * 只因为 LLM 把最后两行上下文的缩进各少写 1 个空格(7 vs 8、3 vs 4)就被 git apply
         * 整条拒绝。38 份历史回放快照里"上下文不匹配"占 4 份(≈10%)。
         *
         * 放宽的边界必须说清: 该标志只影响**上下文行的匹配**, '+' 行仍逐字插入——它不会改写
         * 补丁内容, 只是不再因为空白差异拒绝落盘。代价是理论上存在"匹配到空白不同但形状相同的
         * 另一处"的错位风险, 由后续 compile / unit-test 门兜住。
         *
         * 设 false 即恢复严格匹配, 无需改代码(与 max-diagnose-per-run 同样的回滚口径)。
         */
        private boolean applyIgnoreWhitespace = true;
    }

    /** 分级判定(V2.2): 对象是补丁 diff 的性质, 不是问题类型(方案决策 2) */
    @Data
    public static class Grading {
        /** 敏感包路径片段(逗号分隔, 不分大小写): 命中即强制红线, 宁可误降不可误放 */
        private String sensitivePackages =
                "pay,refund,price,fee,balance,account,trade,bill,invoice,"
                        + "auth,login,token,session,credential,secret,"
                        + "prescribe,diagnosis,recipe,medical,patient,"
                        + "transaction,lock,idempotent";
        /** 补丁行数(+行)超过该值降级人工 */
        private int maxDiffLines = 80;
        /** 补丁文件数超过该值降级人工 */
        private int maxDiffFiles = 3;
    }

    /**
     * 问题级分级判定(诊断阶段, 生成补丁之前): 决定走自动交付 / 人工核对 / 仅告警。
     *
     * 与 {@link Grading} 的区别: Grading 判的是**补丁 diff 的性质**(生成后, 红线/半径),
     * Tier 判的是**问题本身能不能自动修**(生成前, 类别/置信度/跨服务/敏感链路)。
     * 两道闸串联: Tier 放行的问题, 其补丁仍要过 Grading 红线与 ReviewPipeline 四门。
     *
     * 保守默认: 任何不确定的信号都往低档压(宁可误降不可误放)。enabled=false 时
     * 分级器返回 T1(等价于不分级), 恢复"凡 patchReady 都尝试补丁链路"的原行为。
     */
    @Data
    public static class Tier {
        /** 总开关: false 时不分级, 所有 patchReady 工单按原逻辑尝试补丁链路 */
        private boolean enabled = true;
        /** 自动交付(T1)要求的最低置信度: high/medium。低于此值一律 T2 */
        private String autoMinConfidence = "high";
        /** 允许自动交付的问题类别白名单(逗号分隔): 只有这些类别且高置信才 T1 */
        private String autoCategories = "NPE,LOGIC";
        /** 强制仅告警(T3)的类别: 安全/数据迁移不可逆, 连补丁都不生成 */
        private String alertCategories = "SECURITY,DATA";
        /** 强制人工核对(T2)的类别: 契约/并发/业务语义/未知, 不自动交付 */
        private String reviewCategories = "CONTRACT,CONCURRENCY,BUSINESS,UNKNOWN";
        /** 调用链业务帧深度超过此值视为复杂, 降 T2 */
        private int maxCallChainDepth = 4;
        /** T1 补丁半径预估上限(文件数): 诊断 patch 预估超过则降 T2 */
        private int autoMaxFiles = 2;
        /** T1 补丁半径预估上限(+行数): 诊断 patch 预估超过则降 T2 */
        private int autoMaxLines = 40;
        /** 远程调用识别片段(逗号分隔): 调用链/代码切片命中则判涉契约, 降 T2 */
        private String remoteCallMarkers = "thrift,dubbo,reference,iface,thriftRpcClient";
        /** 公共模块/配置中心片段(逗号分隔): 命中则影响范围不可评估, 升 T3 */
        private String publicModuleMarkers = "xiaolu_common,common-constant,config_center,configcenter";
    }

    /**
     * 复现先行门(可信度硬闸): T1 自动交付必须有"复现测试红→绿"的客观证据,
     * 把"补丁对症"从模型自评升级为测试证明。对齐业界 TwinFix/SapFix 的
     * "reproduce before fix + independent verification"。
     *
     * 证据链: 生成复现测试 → 带修复跑绿(green) → 撤掉修复跑红(red) → 还原修复。
     * 红绿都由 mvn 实际执行判定, 不由 LLM 自评。无证据则 T1 降级 T2(不自动交付)。
     */
    @Data
    public static class Reproduction {
        /** 总开关: false 时不跑复现门, 恢复原行为(回滚开关) */
        private boolean enabled = true;
        /** 是否作为 T1 自动交付的硬闸: true 时无红→绿证据则降级 T2 不自动交付 */
        private boolean requiredForAuto = true;
        /** 复现测试运行超时(秒): 独立于 patch.test-timeout, 复现门要跑两次 mvn */
        private int testTimeoutSeconds = 600;
    }

    /** MR 发布(V2.2): 无 API 凭证时降级为 push 分支 + 卡片贴链接 */
    @Data
    public static class Mr {
        /** 云效个人访问令牌(pt- 开头); 空=降级 MR_FALLBACK */
        private String apiToken = "";
        /** 云效 OpenAPI 服务接入点(中心版统一: https://openapi-rdc.aliyuncs.com) */
        private String apiUrl = "https://openapi-rdc.aliyuncs.com";
        /** 中心版组织 ID(path 必填) */
        private String organizationId = "";
        /** 服务 -> 代码库数字 ID; 未映射的服务走 fallback(贴链接人工建) */
        private Map<String, String> projectIds = new LinkedHashMap<>();
        /** MR 目标分支(默认 b_merge, 与团队发布分支规范一致) */
        private String targetBranch = "b_merge";
    }

    public boolean ready() {
        return !sls.getAccessKeyId().isBlank()
                && !sls.getAccessKeySecret().isBlank()
                && !llm.getApiKey().isBlank()
                && !dingtalk.getWebhook().isBlank();
    }
}
