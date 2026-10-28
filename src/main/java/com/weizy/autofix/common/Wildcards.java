package com.weizy.autofix.common;

import java.util.regex.Pattern;

/**
 * 通配匹配(* = 任意字符), 供 IP 网段过滤与豁免规则共用。
 *
 * 抽出来的理由: 两处各写一份正则转换的话, 迟早有一处忘了转义特殊字符,
 * 表现为"豁免规则里写了个带 . 的类名, 结果匹配范围比预期大得多"
 * (未转义的 . 在正则里匹配任意字符)。
 */
public final class Wildcards {

    private Wildcards() {
    }

    /**
     * @param text    被匹配文本
     * @param pattern 含 * 的通配模式; 不含 * 时等价于全等
     * @return text/pattern 为 null 时返回 false(空值不该静默命中任何规则)
     */
    public static boolean match(String text, String pattern) {
        if (text == null || pattern == null || pattern.isEmpty()) {
            return false;
        }
        // Pattern.quote 把整段当字面量, 再把 * 抠出来换成 .* —— 这样 . $ ( 等都不需要调用方转义
        String regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
        return text.matches(regex);
    }
}
