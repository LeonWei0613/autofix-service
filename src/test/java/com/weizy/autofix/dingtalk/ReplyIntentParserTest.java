package com.weizy.autofix.dingtalk;

import com.weizy.autofix.dingtalk.ReplyIntentParser.Action;
import com.weizy.autofix.dingtalk.ReplyIntentParser.Intent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 意图解析纯函数测试: 动作识别 + AF 号提取 + 边界。
 */
class ReplyIntentParserTest {

    @Test
    void exemptWithAfNoAndReason() {
        Intent i = ReplyIntentParser.parse("豁免 AF-20261130-593 历史逻辑不动");
        assertEquals(Action.EXEMPT, i.action());
        assertEquals("AF-20261130-593", i.afNo());
    }

    @Test
    void resolved() {
        assertEquals(Action.RESOLVED, ReplyIntentParser.parse("已解决 AF-20261130-593").action());
    }

    @Test
    void deliver() {
        Intent i = ReplyIntentParser.parse("直接修 AF-20261130-593");
        assertEquals(Action.DELIVER, i.action());
        assertEquals("AF-20261130-593", i.afNo());
    }

    @Test
    void recheckWithWindow() {
        Intent i = ReplyIntentParser.parse("复查 AF-20261130-593 24h");
        assertEquals(Action.RECHECK, i.action());
        assertEquals("24h", i.window());
    }

    @Test
    void recheckDefaultWindow() {
        assertEquals("7d", ReplyIntentParser.parse("复查 AF-20261130-593").window());
    }

    @Test
    void serviceExempt() {
        Intent i = ReplyIntentParser.parse("工程豁免 cloudonlineapi");
        assertEquals(Action.SERVICE_EXEMPT, i.action());
        assertEquals("cloudonlineapi", i.target());
        assertNull(i.afNo());
    }

    @Test
    void help() {
        assertEquals(Action.HELP, ReplyIntentParser.parse("帮助").action());
        assertEquals(Action.HELP, ReplyIntentParser.parse("help").action());
        assertEquals(Action.HELP, ReplyIntentParser.parse("").action());
        assertEquals(Action.HELP, ReplyIntentParser.parse(null).action());
    }

    @Test
    void unknownFallsToHelp() {
        assertEquals(Action.UNKNOWN, ReplyIntentParser.parse("今天天气怎么样").action());
    }

    @Test
    void fixingAndIgnored() {
        assertEquals(Action.FIXING, ReplyIntentParser.parse("处理中 AF-20261130-593").action());
        assertEquals(Action.IGNORED, ReplyIntentParser.parse("误报 AF-20261130-593").action());
    }

    @Test
    void deployed() {
        Intent i = ReplyIntentParser.parse("已上线 AF-20261130-593");
        assertEquals(Action.DEPLOYED, i.action());
        assertEquals("AF-20261130-593", i.afNo());
    }

    @Test
    void pendingRelease() {
        assertEquals(Action.PENDING_RELEASE, ReplyIntentParser.parse("待上线").action());
        assertEquals(Action.PENDING_RELEASE, ReplyIntentParser.parse("上线清单").action());
    }

    @Test
    void missingAfNoStillParsesAction() {
        Intent i = ReplyIntentParser.parse("豁免");
        assertEquals(Action.EXEMPT, i.action());
        assertNull(i.afNo());
    }
}