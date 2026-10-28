package com.weizy.autofix.exempt;

/**
 * 豁免规则的匹配粒度。
 *
 * 为什么要多粒度而不是只按指纹: 指纹锚点虽然已经去掉行号(见 StackFrames),
 * 但异常类型或方法一旦重构就会变; 而"这张历史表不能改结构""这个唯一键冲突业务已接受"
 * 这类约束往往绑定的是表名或错误消息, 用更粗的粒度才能跨重构持续生效。
 */
public enum ExemptScope {

    /** 指纹全等(最精确, 但异常类型/方法名一改就失效) */
    FINGERPRINT,
    /** 异常类名 endsWith(与 filter.suppress-exceptions 同语义, 但可运行时增删且带原因) */
    EXCEPTION,
    /** 类全名#方法 或 类简名#方法, 支持 * 通配; 跨行号、跨发版稳定 */
    LOCATION,
    /** SQL 涉及的表名, 支持 * 通配; 历史表不能改结构时用 */
    SQL_TABLE,
    /** 对 exceptionMsg + message 做正则 find; 唯一键名这类稳定特征适用 */
    MESSAGE_REGEX;

    /** 容错解析: 未知/空值返回 null, 由调用方拒绝而不是静默当成某种粒度 */
    public static ExemptScope parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
