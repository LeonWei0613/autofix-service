package com.weizy.autofix.llm;

import com.weizy.autofix.config.AutoFixProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * token 计量的协议契约: 本地 HttpServer stub 断言真实 HTTP 交互, 而不是 mock HttpClient。
 *
 * chat() 此前**零测试覆盖**(两个 prompt 契约测试只断言字符串、不发请求), 这正是响应里的
 * usage 字段被丢弃了很久却没人发现的原因——没有测试会去检查一个从未被读过的字段。
 * 本文件钉住三件事: usage 真被解析、缺 usage 时不静默退化成 0、计量先于 content 校验发生。
 */
class LlmClientTokenUsageTest {

    /** 标准 OpenAI 兼容响应: usage 三项齐全 */
    private static final String OK_WITH_USAGE = """
            {"choices":[{"message":{"role":"assistant","content":"诊断结论"}}],
             "usage":{"prompt_tokens":1200,"completion_tokens":340,"total_tokens":1540}}
            """;

    /** 网关裁剪/非兼容实现: 有 content 但整个 usage 字段不存在 */
    private static final String OK_WITHOUT_USAGE = """
            {"choices":[{"message":{"role":"assistant","content":"诊断结论"}}]}
            """;

    /** 只给分项不给合计的兼容实现 */
    private static final String OK_PARTIAL_USAGE = """
            {"choices":[{"message":{"role":"assistant","content":"诊断结论"}}],
             "usage":{"prompt_tokens":800,"completion_tokens":200}}
            """;

    /** content 为空但 usage 存在: 输入 token 已经吃掉, 这笔钱必须记下来 */
    private static final String BLANK_CONTENT_WITH_USAGE = """
            {"choices":[{"message":{"role":"assistant","content":""}}],
             "usage":{"prompt_tokens":900,"completion_tokens":0,"total_tokens":900}}
            """;

    private HttpServer server;
    private LlmClient client;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        AutoFixProperties props = new AutoFixProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.getLlm().setApiKey("sk-stub-not-a-real-key");
        props.getLlm().setModel("stub-model");
        client = new LlmClient(props, new DiagnosisPromptBuilder(), new ReviewPromptBuilder(props));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        // 测试间必须清干净: ThreadLocal 残留会让下一个用例继承计数,
        // 而这个测试类自己就在验证累加语义, 串味会造成"看起来通过"的假绿
        TokenMeter.end();
    }

    private void stub(String respBody) {
        server.createContext("/", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastPath.set(ex.getRequestURI().getPath());
            byte[] out = respBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
    }

    @Test
    void usageIsParsedAndAccumulatedIntoTaskSummary() throws Exception {
        stub(OK_WITH_USAGE);
        TokenMeter.begin("AF-T-1");

        String content = client.chat(LlmStage.DIAGNOSE, "错误上下文");

        assertEquals("诊断结论", content);
        TokenMeter.Summary s = TokenMeter.end();
        assertNotNull(s, "调过一次 LLM 却拿不到任务汇总");
        assertEquals("AF-T-1", s.taskKey());
        assertEquals(1, s.calls());
        assertEquals(1200, s.promptTokens(), "输入 token 未取 usage.prompt_tokens");
        assertEquals(340, s.completionTokens(), "输出 token 未取 usage.completion_tokens");
        assertEquals(1540, s.totalTokens());
        assertEquals(0, s.missingUsage());
        assertTrue(s.stageDetail().contains("诊断 1次(in 1200/out 340)"),
                "分阶段明细格式变了, 依赖它 grep 的排查手段会失效: " + s.stageDetail());
    }

    @Test
    void multipleCallsAccumulateAndSplitByStage() throws Exception {
        stub(OK_WITH_USAGE);
        TokenMeter.begin("AF-T-2");

        // 模拟一条工单的真实形态: 1 次诊断 + 2 轮审查 + 1 次修订
        client.chat(LlmStage.DIAGNOSE, "d");
        client.chat(LlmStage.REVIEW, "sys", "r1");
        client.chat(LlmStage.REVISE, "sys", "v1");
        client.chat(LlmStage.REVIEW, "sys", "r2");

        TokenMeter.Summary s = TokenMeter.end();
        assertEquals(4, s.calls());
        assertEquals(4800, s.promptTokens());
        assertEquals(1360, s.completionTokens());
        assertEquals(6160, s.totalTokens());
        // EnumMap 按声明顺序输出, 与链路时序一致(诊断→审查→修订)
        assertTrue(s.stageDetail().contains("诊断 1次"), s.stageDetail());
        assertTrue(s.stageDetail().contains("审查 2次(in 2400/out 680)"),
                "审查轮次未按次数聚合: " + s.stageDetail());
        assertTrue(s.stageDetail().contains("修订 1次"), s.stageDetail());
    }

    @Test
    void missingUsageIsCountedNotSilentlyZero() throws Exception {
        stub(OK_WITHOUT_USAGE);
        TokenMeter.begin("AF-T-3");

        // 缺 usage 绝不能让调用失败: 计量是观测手段, 不该成为主链路的故障点
        String content = client.chat(LlmStage.DIAGNOSE, "d");

        assertEquals("诊断结论", content);
        TokenMeter.Summary s = TokenMeter.end();
        assertEquals(1, s.calls(), "调用次数与 usage 是否存在无关, 必须照样计数");
        assertEquals(0, s.totalTokens());
        assertEquals(1, s.missingUsage(),
                "usage 缺失必须与'消耗为 0'区分开, 否则计量静默退化成永远 0 而日志一切正常");
        assertTrue(s.stageDetail().contains("诊断 1次"));
    }

    @Test
    void totalTokensFallsBackToSumWhenAbsent() throws Exception {
        stub(OK_PARTIAL_USAGE);
        TokenMeter.begin("AF-T-4");

        client.chat(LlmStage.REVIEW, "sys", "r");

        TokenMeter.Summary s = TokenMeter.end();
        assertEquals(1000, s.totalTokens(), "兼容实现不给 total_tokens 时应由分项相加兜底");
        assertEquals(800, s.promptTokens());
        assertEquals(200, s.completionTokens());
        assertEquals(0, s.missingUsage(), "分项存在就算计量成功, 不该记为 usage 缺失");
    }

    @Test
    void usageIsRecordedBeforeContentValidation() {
        stub(BLANK_CONTENT_WITH_USAGE);
        TokenMeter.begin("AF-T-5");

        // content 为空会抛异常(诊断降级为空), 但输入 token 已经计费——
        // 记账必须在 content 校验之前, 否则这笔钱凭空消失。
        // 有人把 record 挪到校验之后, 这条测试就会红
        assertThrows(IllegalStateException.class, () -> client.chat(LlmStage.DIAGNOSE, "d"));

        TokenMeter.Summary s = TokenMeter.end();
        assertNotNull(s, "调用抛异常也必须留下计量记录");
        assertEquals(1, s.calls());
        assertEquals(900, s.promptTokens(), "失败调用的输入 token 未记账");
        assertEquals(900, s.totalTokens());
    }

    @Test
    void requestBodyContractUnchangedByStageParameter() throws Exception {
        stub(OK_WITH_USAGE);

        client.chat(LlmStage.REVISE, "系统人设", "用户内容");

        // stage 只用于日志归因, 绝不能渗进请求体——多一个字段可能被严格的服务端拒绝
        assertEquals("/chat/completions", lastPath.get());
        String body = lastBody.get();
        assertTrue(body.contains("\"model\":\"stub-model\""), body);
        assertTrue(body.contains("\"temperature\":0.2"), body);
        assertTrue(body.contains("\"role\":\"system\""), body);
        assertTrue(body.contains("系统人设"), body);
        assertTrue(body.contains("用户内容"), body);
        assertFalse(body.contains("REVISE"), "stage 枚举名泄漏进请求体");
        assertFalse(body.contains("stage"), "stage 参数泄漏进请求体");
        assertFalse(body.contains("sk-stub-not-a-real-key"), "key 不得进请求体(只进 Authorization 头)");
    }

    @Test
    void httpErrorDoesNotRecordUsage() {
        server.createContext("/", ex -> {
            byte[] out = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(429, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        TokenMeter.begin("AF-T-6");

        assertThrows(IllegalStateException.class, () -> client.chat(LlmStage.DIAGNOSE, "d"));

        // 非 2xx 在读 body 之前就抛了, 没有任何 usage 可记; 此时应当是"零调用"而不是"1 次 0 token"
        assertNull(TokenMeter.end(), "HTTP 失败的调用不该计入任务汇总(未产生可计量的响应)");
    }
}
