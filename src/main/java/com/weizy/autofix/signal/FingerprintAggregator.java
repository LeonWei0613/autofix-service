package com.weizy.autofix.signal;

import com.weizy.autofix.common.Wildcards;
import com.weizy.autofix.config.AutoFixProperties;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 指纹聚合: 异常类型 + 首个业务帧 => 指纹; 环境网段过滤 + 手机号脱敏。
 * 同指纹只保留一条聚合记录, 重复出现累计次数。
 */
@Slf4j
@Component
public class FingerprintAggregator {

    private static final Pattern MOBILE = Pattern.compile("(?<![\\d])1[3-9]\\d{9}(?![\\d])");

    private final AutoFixProperties props;

    public FingerprintAggregator(AutoFixProperties props) {
        this.props = props;
    }

    public List<AggregatedError> aggregate(List<ErrorEvent> events) {
        Map<String, AggregatedError> byFp = new LinkedHashMap<>();
        int suppressedCount = 0;
        for (ErrorEvent e : events) {
            if (!envMatched(e.getHostIp())) {
                continue;
            }
            if (suppressed(e.getExceptionType())) {
                suppressedCount++;
                continue;
            }
            mask(e);
            String fp = fingerprint(e);
            AggregatedError agg = byFp.get(fp);
            if (agg == null) {
                // of() 已经把这条事件算作第 1 次, 不能再走 increase ——
                // 否则每个指纹的频次恒比真实值多 1(只出现过一次的错误卡片上写着"2次"),
                // 且卡片频次、台账 hit_count、豁免命中计数三处全部跟着偏
                agg = AggregatedError.of(fp, e);
                byFp.put(fp, agg);
            } else {
                agg.increase(e);
            }
            // increase 可能把 last 换成更新的事件, 环境标签跟着重算
            agg.setEnvLabelText(envLabel(agg.getLast()));
        }
        List<AggregatedError> list = new ArrayList<>(byFp.values());
        list.sort((a, b) -> Long.compare(b.lastSeen, a.lastSeen));
        log.info("指纹聚合完成: {} 条事件 -> {} 个指纹 (抑制保护性异常 {} 条)",
                events.size(), list.size(), suppressedCount);
        return list;
    }

    /** 网段过滤: ipFilters 为空不过滤; 有 IP 未命中则丢弃; 无 IP(无 logId)保留 */
    boolean envMatched(String hostIp) {
        String filters = props.getEnv().getIpFilters();
        if (filters == null || filters.isBlank()) {
            return true;
        }
        if (hostIp == null || hostIp.isBlank()) {
            return true;
        }
        for (String f : filters.split(",")) {
            String pattern = f.trim();
            if (pattern.isEmpty()) {
                continue;
            }
            if (wildcardMatch(hostIp, pattern)) {
                return true;
            }
        }
        return false;
    }

    /** 委托给 Wildcards: 豁免规则用同一套通配语义, 不在两处各写一份正则转换 */
    static boolean wildcardMatch(String text, String pattern) {
        return Wildcards.match(text, pattern);
    }

    /**
     * 保护性异常抑制: 业务代码主动抛出的挡板/校验异常(如退款额度挡板)属预期行为,
     * 进入诊断即误报; 批量场景下还会一秒刷屏。
     */
    boolean suppressed(String exceptionType) {
        String list = props.getFilter().getSuppressExceptions();
        if (list == null || list.isBlank() || exceptionType == null || exceptionType.isBlank()) {
            return false;
        }
        for (String item : list.split(",")) {
            String p = item.trim();
            // endsWith: 配置写简单名或全限定名都能命中
            if (!p.isEmpty() && exceptionType.endsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** 环境标签 = 配置的 env.label + 机器IP; 网段属于哪个环境由配置说了算, 不在代码里硬编码 */
    String envLabel(ErrorEvent e) {
        String ip = e == null ? null : e.getHostIp();
        String label = props.getEnv().getLabel();
        boolean noLabel = label == null || label.isBlank();
        if (ip == null || ip.isBlank()) {
            return noLabel ? "" : label;
        }
        return noLabel ? ip : label + "(" + ip + ")";
    }

    /** 脱敏: message/exceptionMsg/sql 中手机号打码(本地报告与卡片统一脱敏) */
    void mask(ErrorEvent e) {
        if (!props.getMask().isEnabled()) {
            return;
        }
        e.setMessage(maskMobile(e.getMessage()));
        e.setExceptionMsg(maskMobile(e.getExceptionMsg()));
        e.setSqlText(maskMobile(e.getSqlText()));
        e.setRaw(maskMobile(e.getRaw()));
    }

    static String maskMobile(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        return MOBILE.matcher(s).replaceAll(m -> m.group().substring(0, 3) + "****" + m.group().substring(7));
    }

    /**
     * 指纹 = md5(异常类型 + 稳定锚点)。
     *
     * 锚点取 类全名#方法(有业务帧) 或 异常类型@文件名(无帧), **两边都不含行号**。
     * 行号随发布漂移(实测 PingppCoreServiceImpl 在 master 与 release 分支间差 26 行),
     * 一旦进指纹: 每次发版同一个未修问题都变成新指纹 -> 去重失效、豁免静默失效、
     * 自动静默把它误判成已解决。代价: 同方法同异常类型的两个不同 bug 会合并为一个指纹,
     * 对降噪型系统而言这是可接受的(卡片本来就带整个方法体)。
     */
    String fingerprint(ErrorEvent e) {
        String anchor = null;
        List<String> frames = e.getBusinessFrames();
        if (frames != null && !frames.isEmpty()) {
            anchor = StackFrames.locationKey(frames.get(0));
        }
        if (anchor == null) {
            anchor = e.getExceptionType() + "@" + e.stableLocation();
        }
        return md5(e.getExceptionType() + "|" + anchor);
    }

    static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            // MD5 不可用时退化为 hashcode, 保证流程不中断
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 聚合后的错误(同指纹) */
    @Data
    public static class AggregatedError {
        private String fingerprint;
        private ErrorEvent first;
        private ErrorEvent last;
        private int count;
        private long firstSeen;
        private long lastSeen;
        /** 环境标签(由 FingerprintAggregator 按配置计算后注入) */
        private String envLabelText;

        static AggregatedError of(String fp, ErrorEvent e) {
            AggregatedError a = new AggregatedError();
            a.fingerprint = fp;
            a.first = e;
            a.last = e;
            a.count = 1;
            a.firstSeen = e.getTimestamp();
            a.lastSeen = e.getTimestamp();
            return a;
        }

        /**
         * 回放重建(T3 补丁回放专用): 用台账里的既有事实拼一个聚合对象, 不走实时事件流。
         *
         * 与 of()/increase() 的三处刻意不同:
         * ① 指纹直接取台账值而不重算——回放必须命中的就是那一条记录, 重算一旦因口径微调
         * 得出别的值, 回放结果就对不上工单; ② count/firstSeen/lastSeen 是历史累计值,
         * 不是本次观测值; ③ 不做环境过滤/抑制/脱敏(那是入口的职责, 台账里的已是处理后的事实)。
         */
        public static AggregatedError ofReplay(String fingerprint, ErrorEvent event, int count,
                                               long firstSeen, long lastSeen, String envLabelText) {
            AggregatedError a = new AggregatedError();
            a.fingerprint = fingerprint;
            a.first = event;
            a.last = event;
            a.count = Math.max(count, 1);
            a.firstSeen = firstSeen;
            a.lastSeen = lastSeen;
            a.envLabelText = envLabelText;
            return a;
        }

        /** first=最早事件, last=最新事件(reverse 拉取时到达顺序不定, 按时间戳维护) */
        void increase(ErrorEvent e) {
            this.count++;
            if (e.getTimestamp() >= this.lastSeen) {
                this.last = e;
                this.lastSeen = e.getTimestamp();
            }
            if (e.getTimestamp() <= this.firstSeen) {
                this.first = e;
                this.firstSeen = e.getTimestamp();
            }
        }

        public String firstBusinessFrame() {
            List<String> frames = last.getBusinessFrames();
            return frames == null || frames.isEmpty() ? null : frames.get(0);
        }

        /**
         * 跨版本稳定的定位键(类全名#方法), 与指纹锚点同口径。
         * 豁免规则的 LOCATION 粒度按它匹配, 因此标一次豁免能跨发版持续生效。
         * 无业务帧时返回 null。
         */
        public String anchorKey() {
            String frame = firstBusinessFrame();
            return frame == null ? null : StackFrames.locationKey(frame);
        }

        /** 调用链(业务帧序列, 最多 5 层) */
        public List<String> callChain() {
            List<String> frames = last.getBusinessFrames();
            if (frames == null) {
                return new ArrayList<>();
            }
            return frames.size() > 5 ? new ArrayList<>(frames.subList(0, 5)) : frames;
        }

        public String envLabel() {
            return envLabelText == null || envLabelText.isBlank() ? "未知" : envLabelText;
        }
    }
}
