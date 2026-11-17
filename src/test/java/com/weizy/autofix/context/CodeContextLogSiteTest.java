package com.weizy.autofix.context;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.signal.ErrorEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ERROR 日志记录点必须进代码上下文(即使它不在异常堆栈里)。
 *
 * 钉住的缺陷: 业务帧只来自异常堆栈, 而堆栈是抛出那一刻的快照 —— 捕获并打 ERROR 的
 * 全局异常处理器(@RestControllerAdvice)根本不在里面。实测 AF-20261117-294
 * (cloudonlineapi, MissingServletRequestParameterException) 只切到 LoginFilter 与
 * RequestFilter 两段, 模型拿不到 CloudOnlineApiExceptionHandler 源码, 按 diff 契约
 * (路径必须逐字照抄切片标题)只能把顶层 patch 留空 → 补丁链路 ABORTED。
 * 台账实测这类工单占非归档总量的 19/180 ≈ 11%, 当日 6 张新单里占 3 张。
 *
 * 用真实临时目录 + 工作区回退路径: 这里要验的正是「按简名把文件找出来」这段文件系统逻辑,
 * mock 掉就等于什么都没测。
 */
class CodeContextLogSiteTest {

    private static final String HANDLER_REL_PATH =
            "src/main/java/com/xiaoluyy/cloudonlineapi/common/exception/handler/CloudOnlineApiExceptionHandler.java";

    @TempDir
    Path tmp;

    private CodeContextProvider provider() {
        // 后两个依赖 sliceLogSite 用不到; 传 null 而不是 mock, 一旦将来这个方法开始依赖它们,
        // 测试会以 NPE 明确失败, 而不是被一个什么都不返回的 mock 悄悄掩盖
        return new CodeContextProvider(new AutoFixProperties(), null, null);
    }

    private Path repo() throws IOException {
        return repo(HANDLER_BODY);
    }

    private Path repo(String handlerContent) throws IOException {
        Path root = tmp.resolve("cloudonlineapi");
        Path dir = root.resolve(HANDLER_REL_PATH).getParent();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("CloudOnlineApiExceptionHandler.java"), handlerContent);
        return root;
    }

    private static ErrorEvent event(String file, int line) {
        return ErrorEvent.builder()
                .logstore("cloudonlineapi").level("ERROR")
                // 生产日志里的 logger 就是这种缩写全名, 照抄进来才能验到路径推导
                .logger("c.x.c.c.e.h.CloudOnlineApiExceptionHandler")
                .file(file).line(line)
                .exceptionType("org.springframework.web.bind.MissingServletRequestParameterException")
                .exceptionMsg("Required request parameter 'patientId' for method parameter type String is not present")
                .timestamp(1_800_000_000L)
                .build();
    }

    /** 取真实 CloudOnlineApiExceptionHandler 的结构(89 行, 约 3KB), 记录点在第 85 行 */
    private static final String HANDLER_BODY = """
            package com.xiaoluyy.cloudonlineapi.common.exception.handler;

            import com.xiaoluyy.cloudonlineapi.common.domain.vo.ReturnMsgVO;
            import com.xiaoluyy.cloudonlineapi.common.exception.ExceptionCode;
            import com.xiaoluyy.cloudonlineapi.common.util.ResultUtil;
            import org.apache.catalina.connector.ClientAbortException;
            import org.springframework.validation.BindException;
            import org.springframework.web.bind.annotation.ExceptionHandler;
            import org.springframework.web.bind.annotation.RestControllerAdvice;

            @RestControllerAdvice
            public class CloudOnlineApiExceptionHandler {

            \tprivate static final ILog logger = LogFactory.getLog(CloudOnlineApiExceptionHandler.class);

            \t@ExceptionHandler(ClientAbortException.class)
            \tpublic ReturnMsgVO handleClientAbortException(ClientAbortException e) {
            \t\tlogger.warn("前端关闭请求异常", e);
            \t\treturn ResultUtil.wrapFailure(ExceptionCode.UnknownErr.getCode(), "请求已关闭");
            \t}

            \t@ExceptionHandler
            \tpublic ReturnMsgVO handleException(Exception e) {
            \t\tlogger.error("cloudonlineapi异常", e);
            \t\treturn ResultUtil.wrapFailure(ExceptionCode.UnknownErr);
            \t}
            }
            """;

    // ==================== 核心: 堆栈外的记录点也要切到 ====================

    @Test
    void handlerAbsentFromStackTraceIsStillSliced() throws IOException {
        Path root = repo();

        CodeContext.CodeSlice slice = provider().sliceLogSite(root, null, null,
                event("CloudOnlineApiExceptionHandler.java", 25));

        assertNotNull(slice, "记录点不在异常堆栈里也必须切到, 否则模型给不出 diff");
        assertEquals(HANDLER_REL_PATH, slice.getFile(),
                "必须是仓库内相对路径——diff 契约要求模型逐字照抄它, 带绝对路径 git apply 会报 does not exist");
        assertEquals("CloudOnlineApiExceptionHandler", slice.getClassName());
        assertTrue(slice.getCode().contains("logger.error(\"cloudonlineapi异常\""),
                "记录点那一行本身必须在切片里");
        assertFalse(slice.isLineMatched(),
                "记录点方法名未知、只能按行号取窗口, 必须恒为 false 以免污染 selectRef 的版本计分");
    }

    /**
     * 小文件给**全文**而不是行号附近窗口。
     *
     * 全局处理器的修复通常要同时动 import 与方法体(新增一个 @ExceptionHandler 就得加 import),
     * 只给 ±16 行窗口看不到文件头的 import 段, 模型产出的 diff 会缺 import 而编译不过。
     */
    @Test
    void smallFileIsSlicedWholeSoImportsAreVisible() throws IOException {
        Path root = repo();

        CodeContext.CodeSlice slice = provider().sliceLogSite(root, null, null,
                event("CloudOnlineApiExceptionHandler.java", 25));

        assertNotNull(slice);
        assertEquals(1, slice.getStartLine(), "全文切片起始行必须是 1");
        assertTrue(slice.getCode().contains("import org.springframework.web.bind.annotation.ExceptionHandler;"),
                "import 段必须在切片里, 否则新增 handler 的 diff 会缺 import: " + slice.getCode());
        assertTrue(slice.getCode().startsWith("package "), "应从文件第一行开始");
    }

    /** 文件超过切片上限时退回窗口, 但窗口必须**真的覆盖记录点那一行** */
    @Test
    void oversizedFileFallsBackToWindowAroundLogLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 400; i++) {
            // 每行约 40 字符, 400 行 ≈ 16KB, 远超 SLICE_MAX_CHARS(6000)
            sb.append(i == 200 ? "\t\tlogger.error(\"MARKER_LINE_200\", e);\n"
                    : String.format("\t\t// padding line %03d abcdefghijklmnopqrstuvwxyz%n", i));
        }
        Path root = repo(sb.toString());

        CodeContext.CodeSlice slice = provider().sliceLogSite(root, null, null,
                event("CloudOnlineApiExceptionHandler.java", 200));

        assertNotNull(slice);
        assertEquals(185, slice.getStartLine(), "窗口应为记录点前 16 行起(200-16+1)");
        assertTrue(slice.getCode().contains("MARKER_LINE_200"), "窗口必须覆盖记录点本身");
        assertTrue(slice.getCode().length() <= 6000 + 40, "窗口切片不该超过上限太多: " + slice.getCode().length());
    }

    // ==================== 边界与降级 ====================

    @Test
    void returnsNullWhenEventCarriesNoFileOrLine() throws IOException {
        Path root = repo();
        CodeContextProvider p = provider();

        assertNull(p.sliceLogSite(root, null, null, event(null, 85)), "没有文件名无法定位");
        assertNull(p.sliceLogSite(root, null, null, event("  ", 85)), "空白文件名同样无法定位");
        assertNull(p.sliceLogSite(root, null, null, event("CloudOnlineApiExceptionHandler.java", 0)),
                "行号缺失(0)时不该切, 否则整文件都会被当成记录点");
        assertNull(p.sliceLogSite(root, null, null, null), "事件为 null 时必须安静返回, 不许 NPE");
    }

    /** 定位不到源码时返回 null: 调用方按原样只用业务帧切片, 行为与本次改动前完全一致 */
    @Test
    void returnsNullWhenSourceCannotBeLocated() throws IOException {
        Path root = repo();

        assertNull(provider().sliceLogSite(root, null, null, event("NoSuchHandler.java", 10)));
    }

    // ==================== 追加与去重 ====================

    private static CodeContext.CodeSlice sliceOf(String file) {
        return CodeContext.CodeSlice.builder()
                .className("X").file(file).methodName("m").startLine(1).code("code").build();
    }

    @Test
    void logSiteIsAppendedAfterStackFrames() {
        List<CodeContext.CodeSlice> frames = List.of(sliceOf("a/LoginFilter.java"), sliceOf("a/RequestFilter.java"));

        List<CodeContext.CodeSlice> out = CodeContextProvider.appendLogSite(frames, sliceOf(HANDLER_REL_PATH));

        assertEquals(3, out.size());
        assertEquals(HANDLER_REL_PATH, out.get(2).getFile(),
                "记录点追加在末尾: 帧序即栈序, 抛出点优先级更高, 不该被记录点挤掉");
        assertEquals(2, frames.size(), "不得原地修改入参——那是 selectRef 参与版本计分的集合");
    }

    /** 记录点本身就是业务帧之一时(业务类自己 catch 后打 ERROR)不能切两遍 */
    @Test
    void duplicateLogSiteIsNotAppendedTwice() {
        List<CodeContext.CodeSlice> frames = List.of(sliceOf(HANDLER_REL_PATH), sliceOf("a/Other.java"));

        List<CodeContext.CodeSlice> out = CodeContextProvider.appendLogSite(frames, sliceOf(HANDLER_REL_PATH));

        assertSame(frames, out, "已切过就应原样返回, 重复切片白占 token 预算还可能挤掉真正的抛出点");
    }

    @Test
    void nullLogSiteLeavesFramesUntouched() {
        List<CodeContext.CodeSlice> frames = List.of(sliceOf("a/LoginFilter.java"));

        assertSame(frames, CodeContextProvider.appendLogSite(frames, null));
    }
}
