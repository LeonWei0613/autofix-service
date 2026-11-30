package com.weizy.autofix.dingtalk;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 群消息意图解析(纯函数, 无副作用): 从 @机器人 的文本提取工单号 + 动作 + 备注。
 *
 * 支持格式:
 *   豁免 AF-20261130-593 历史逻辑不动
 *   已解决 AF-xxx
 *   直接修 AF-xxx
 *   复查 AF-xxx 7d
 *   工程豁免 cloudonlineapi
 *   帮助
 */
public final class ReplyIntentParser {

    private static final Pattern AF_NO = Pattern.compile("AF-\\d{8}-\\d{3,}");
    private static final Pattern WINDOW = Pattern.compile("(\\d+[dhm])");

    public enum Action {
        EXEMPT, RESOLVED, FIXING, IGNORED, WONTFIX,
        DELIVER, RECHECK, SERVICE_EXEMPT, DEPLOYED, PENDING_RELEASE, HELP, UNKNOWN
    }

    /**
     * @param action  解析出的动作
     * @param afNo    工单号(可空: SERVICE_EXEMPT/HELP 不需要)
     * @param target  服务名(SERVICE_EXEMPT 用)
     * @param note    备注/原因(去掉 AF 号和动作词后的剩余文本)
     * @param window  复查时间窗(RECHECK 用, 默认 7d)
     */
    public record Intent(Action action, String afNo, String target, String note, String window) {

        public boolean needsAfNo() {
            return action != Action.HELP && action != Action.SERVICE_EXEMPT
                    && action != Action.PENDING_RELEASE && action != Action.UNKNOWN;
        }
    }

    private ReplyIntentParser() {
    }

    public static Intent parse(String text) {
        if (text == null || text.isBlank()) {
            return new Intent(Action.HELP, null, null, null, "7d");
        }
        String s = text.strip();
        String lower = s.toLowerCase(Locale.ROOT);

        // 帮助
        if (lower.equals("帮助") || lower.equals("help") || lower.equals("?") || lower.equals("？")) {
            return new Intent(Action.HELP, null, null, null, "7d");
        }

        // 待上线清单
        if (lower.contains("待上线") || lower.contains("pending") || lower.contains("上线清单") || lower.contains("发布清单")) {
            return new Intent(Action.PENDING_RELEASE, null, null, null, "7d");
        }

        // 提取 AF 号
        Matcher afM = AF_NO.matcher(s);
        String afNo = afM.find() ? afM.group() : null;

        // 工程豁免(不需要 AF 号)
        if (lower.contains("工程豁免") || lower.contains("服务豁免") || lower.contains("工程加入豁免")) {
            String target = extractServiceName(s);
            return new Intent(Action.SERVICE_EXEMPT, null, target, s, "7d");
        }

        // 动作识别(优先级: 先匹配长词避免"已解决"被"解决"吃掉)
        Action action = Action.UNKNOWN;
        if (lower.contains("豁免") || lower.contains("不治理") || lower.contains("exempt")) {
            action = Action.EXEMPT;
        } else if (lower.contains("已上线") || lower.contains("已发布") || lower.contains("已部署") || lower.contains("deployed")) {
            action = Action.DEPLOYED;
        } else if (lower.contains("已解决") || lower.contains("修好了") || lower.contains("修复了") || lower.contains("resolved")) {
            action = Action.RESOLVED;
        } else if (lower.contains("直接修") || lower.contains("修复") || lower.contains("交付") || lower.contains("deliver")) {
            action = Action.DELIVER;
        } else if (lower.contains("复查") || lower.contains("重扫") || lower.contains("recheck")) {
            action = Action.RECHECK;
        } else if (lower.contains("处理中") || lower.contains("修复中") || lower.contains("fixing")) {
            action = Action.FIXING;
        } else if (lower.contains("误报") || lower.contains("误判") || lower.contains("ignored")) {
            action = Action.IGNORED;
        } else if (lower.contains("不修") || lower.contains("wontfix")) {
            action = Action.WONTFIX;
        }

        // 复查时间窗
        String window = "7d";
        if (action == Action.RECHECK) {
            Matcher wM = WINDOW.matcher(lower);
            if (wM.find()) {
                window = wM.group(1);
            }
        }

        // 备注: 去掉 AF 号后的剩余文本(简化: 取原文去掉 AF 号)
        String note = afNo != null ? s.replace(afNo, "").strip() : s;

        return new Intent(action, afNo, null, note, window);
    }

    /** 从"工程豁免 cloudonlineapi"提取服务名 */
    private static String extractServiceName(String s) {
        String[] parts = s.split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].contains("豁免") && i + 1 < parts.length) {
                return parts[i + 1].trim();
            }
        }
        // 兜底: 最后一个非中文词
        for (int i = parts.length - 1; i >= 0; i--) {
            if (parts[i].matches("[a-zA-Z][a-zA-Z0-9_-]*")) {
                return parts[i];
            }
        }
        return null;
    }
}