package com.weizy.autofix.card;

/**
 * 钉钉 markdown 渲染约束的唯一出口。
 *
 * 这些约束都是实测出来的, 且违反后**不报错、只是渲染错乱**: 单个 \n 不换行、
 * 成对 * 被吃成斜体、代码块不渲染。所以必须集中在一处 —— 诊断卡与汇总卡各写一份的话,
 * 迟早有一张卡出现 "count(*) 显示成 count()" 这类看着像数据错、其实是转义漏了的故障。
 */
public final class DingMarkdown {

    /** 行尾两空格 = 钉钉换行(单个 \n 不换行) */
    public static final String BR = "  \n";

    /** 钉钉 markdown 卡片正文上限(超长会被拒收), 留余量给拼接误差 */
    public static final int MAX_CARD_CHARS = 5500;

    private DingMarkdown() {
    }

    /**
     * 卡片正文转义: [] 换中文括号, 成对 * 换全角＊(防斜体吞字)。
     * 仅用于展示正文; 工单与本地报告不走此方法(那两处要复制粘贴保真)。
     */
    public static String escape(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replace("[", "（").replace("]", "）").replace("*", "＊");
    }

    /** 超长截断: 钉钉不会告诉你被截了, 所以自己截并留一行说明, 免得读者以为是完整内容 */
    public static String fit(String card) {
        if (card == null) {
            return "";
        }
        return card.length() <= MAX_CARD_CHARS
                ? card
                : card.substring(0, MAX_CARD_CHARS) + "\n...(超长截断, 见完整报告)";
    }
}
