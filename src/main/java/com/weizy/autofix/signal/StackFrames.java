package com.weizy.autofix.signal;

/**
 * 堆栈帧解析工具: 指纹计算、豁免规则匹配、代码切片定位三处共用同一套解析,
 * 避免各写一份导致口径不一致(如内部类是否取外部类、行号是否参与)。
 *
 * 帧格式: com.xiaoluyy.order.core.service.impl.PingppCoreServiceImpl.pingppRefund(PingppCoreServiceImpl.java:917)
 */
public final class StackFrames {

    private StackFrames() {
    }

    /**
     * 解析结果。
     *
     * @param outerFqcn  外部类全限定名(内部类 Foo$Bar 取 Foo, 源码文件按外部类命名)
     * @param simpleName 外部类简名
     * @param method     方法名
     * @param line       行号, 解析不到为 -1
     */
    public record Parsed(String outerFqcn, String simpleName, String method, int line) {

        /** 稳定定位键: 类全名#方法, 不含行号 */
        public String locationKey() {
            return outerFqcn + "#" + method;
        }

        /** 稳定定位键(简名版): 类简名#方法, 豁免规则里写起来短 */
        public String simpleLocationKey() {
            return simpleName + "#" + method;
        }
    }

    /** 解析单帧; 格式不符返回 null(不抛异常, 调用方按"无锚点"降级) */
    public static Parsed parse(String frame) {
        if (frame == null || frame.isBlank()) {
            return null;
        }
        String fqcnWithMethod = frame.contains("(") ? frame.substring(0, frame.indexOf('(')) : frame;
        int lastDot = fqcnWithMethod.lastIndexOf('.');
        if (lastDot < 0) {
            return null;
        }
        String method = fqcnWithMethod.substring(lastDot + 1);
        String fqcn = fqcnWithMethod.substring(0, lastDot);
        if (fqcn.isEmpty() || method.isEmpty()) {
            return null;
        }
        // 内部类: 源码文件名取 $ 前的外部类
        String outerFqcn = fqcn.contains("$") ? fqcn.substring(0, fqcn.indexOf('$')) : fqcn;
        String simpleName = outerFqcn.substring(outerFqcn.lastIndexOf('.') + 1);
        return new Parsed(outerFqcn, simpleName, method, parseLine(frame));
    }

    /**
     * 跨版本稳定的定位键: 类全名#方法。
     *
     * 绝不含行号——行号会随任意一次发布漂移(实测 order-service 的 PingppCoreServiceImpl
     * 在 master 与 release 分支之间差 26 行)。一旦行号进了指纹, 每次发版同一个未修问题
     * 都会变成"新指纹", 导致去重失效、豁免静默失效、自动静默把它误判成已解决。
     */
    public static String locationKey(String frame) {
        Parsed p = parse(frame);
        return p == null ? null : p.locationKey();
    }

    /**
     * 从帧尾 (Foo.java:917) 取行号; 取不到返回 -1。
     * 先截到最后一个 ')' 再找冒号: 日志里的帧可能带 '~[classes/:na]' 这类后缀,
     * 直接 lastIndexOf(':') 会落到后缀的 'classes/:' 上。
     */
    public static int parseLine(String frame) {
        if (frame == null) {
            return -1;
        }
        int close = frame.lastIndexOf(')');
        String body = close > 0 ? frame.substring(0, close) : frame;
        int colon = body.lastIndexOf(':');
        if (colon < 0 || colon == body.length() - 1) {
            return -1;
        }
        try {
            return Integer.parseInt(body.substring(colon + 1).trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }
}
