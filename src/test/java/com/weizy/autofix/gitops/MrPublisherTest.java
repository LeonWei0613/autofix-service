package com.weizy.autofix.gitops;

import com.weizy.autofix.config.AutoFixProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MrPublisher 的 oapi v1 协议契约: 本地 HttpServer stub 断言真实 HTTP 交互
 * (头/body/URL), 而不是 mock HttpClient——URL 拼错/头错/字段名错只有真请求能抓出。
 */
class MrPublisherTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private AutoFixProperties props;
    private MrPublisher publisher;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastToken = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        props = new AutoFixProperties();
        var mr = props.getMr();
        mr.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort());
        mr.setApiToken("pt-stub-token");
        mr.setOrganizationId("org123");
        mr.setProjectIds(Map.of("cloudonlineapi", "5343024"));
        publisher = new MrPublisher(props);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void stub(int status, String respBody) {
        server.createContext("/", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastToken.set(ex.getRequestHeaders().getFirst("x-yunxiao-token"));
            lastPath.set(ex.getRequestURI().getPath());
            byte[] out = respBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
    }

    @Test
    void createdParsesDetailUrlAndSendsOapiContract() {
        stub(200, "{\"detailUrl\":\"https://codeup.aliyun.com/x/change/7\",\"webUrl\":\"w\"}");
        MrPublisher.MrResult r = publisher.create("AF-1", "cloudonlineapi", tmp, "merge/AF-1", "标题\"引号\"");
        assertEquals("MR_CREATED", r.outcome());
        assertEquals("https://codeup.aliyun.com/x/change/7", r.url());
        // 协议契约: oapi v1 路径 + 组织/库 ID + x-yunxiao-token 头
        assertEquals("/oapi/v1/codeup/organizations/org123/repositories/5343024/changeRequests", lastPath.get());
        assertEquals("pt-stub-token", lastToken.get());
        // body 契约: 分支/库 ID/标题, 中文引号经 Jackson 正确转义
        String body = lastBody.get();
        assertTrue(body.contains("\"sourceBranch\":\"merge/AF-1\""), body);
        assertTrue(body.contains("\"targetBranch\":\"b_merge\""), body);
        assertTrue(body.contains("\"sourceProjectId\":5343024"), body);
        assertTrue(body.contains("AF-1"), body);
    }

    @Test
    void unmappedServiceFallsBackWithoutHttp() {
        stub(200, "{}"); // 不应被调用
        MrPublisher.MrResult r = publisher.create("AF-2", "order-service", tmp, "merge/AF-2", "t");
        assertEquals("MR_FALLBACK", r.outcome());
        assertEquals(null, lastPath.get()); // 未发任何请求
    }

    @Test
    void httpErrorReturnsApiFailedWithBranchHint() {
        stub(500, "{\"errorCode\":\"PERMISSION_DENIED\"}");
        MrPublisher.MrResult r = publisher.create("AF-3", "cloudonlineapi", tmp, "merge/AF-3", "t");
        assertEquals("API_FAILED", r.outcome());
        assertTrue(r.url().contains("人工建 MR"), r.url());
    }

    @Test
    void missingTokenFallsBack() {
        props.getMr().setApiToken("");
        MrPublisher.MrResult r = publisher.create("AF-4", "cloudonlineapi", tmp, "merge/AF-4", "t");
        assertEquals("MR_FALLBACK", r.outcome());
    }

    @Test
    void titleOmitsRedundantAfNoWhenTitleMissing() {
        // 2026-11-10 首次真实交付踩到的: AF-20261109-335 无模式命中 → title=null,
        // 旧实现拼出 "fix: AF-20261109-335 (AF-20261109-335)"——工单号重复、信息量为零
        stub(200, "{\"detailUrl\":\"https://codeup.aliyun.com/x/change/9\"}");
        publisher.create("AF-9", "cloudonlineapi", tmp, "merge/AF-9", null);
        String body = lastBody.get();
        assertTrue(body.contains("\"title\":\"fix: AF-9\""), body);
        assertFalse(body.contains("AF-9 (AF-9)"), "工单号不得重复出现: " + body);
    }

    @Test
    void titleCarriesSummaryWhenPresent() {
        stub(200, "{\"detailUrl\":\"https://codeup.aliyun.com/x/change/10\"}");
        publisher.create("AF-10", "cloudonlineapi", tmp, "merge/AF-10", "病历PDF打印年龄空值致解析失败");
        assertTrue(lastBody.get().contains("\"title\":\"fix: 病历PDF打印年龄空值致解析失败 (AF-10)\""),
                lastBody.get());
    }

    @Test
    void blankTitleTreatedSameAsMissing() {
        // isBlank 而不只是 null: 模式表里的空字符串 title 同样会拼出重复的工单号
        stub(200, "{\"detailUrl\":\"https://codeup.aliyun.com/x/change/11\"}");
        publisher.create("AF-11", "cloudonlineapi", tmp, "merge/AF-11", "   ");
        assertTrue(lastBody.get().contains("\"title\":\"fix: AF-11\""), lastBody.get());
    }
}
