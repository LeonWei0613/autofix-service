package com.weizy.autofix.signal;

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
        for (ErrorEvent e : events) {
            if (!envMatched(e.getHostIp())) {
                continue;
            }
            mask(e);
            String fp = fingerprint(e);
            AggregatedError agg = byFp.computeIfAbsent(fp, k -> AggregatedError.of(fp, e));
            agg.increase(e);
        }
        List<AggregatedError> list = new ArrayList<>(byFp.values());
        list.sort((a, b) -> Long.compare(b.lastSeen, a.lastSeen));
        log.info("指纹聚合完成: {} 条事件 -> {} 个指纹", events.size(), list.size());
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

    static boolean wildcardMatch(String text, String pattern) {
        String regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
        return text.matches(regex);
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

    /** 指纹 = md5(异常类型 + 首业务帧); 无业务帧时退化为 异常类型+日志位置 */
    String fingerprint(ErrorEvent e) {
        String anchor = !e.getBusinessFrames().isEmpty()
                ? e.getBusinessFrames().get(0)
                : (e.getExceptionType() + "@" + e.location());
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
            return frames.isEmpty() ? null : frames.get(0);
        }

        /** 调用链(业务帧序列, 最多 5 层) */
        public List<String> callChain() {
            List<String> frames = last.getBusinessFrames();
            return frames.size() > 5 ? new ArrayList<>(frames.subList(0, 5)) : frames;
        }

        public String envLabel() {
            String ip = last.getHostIp();
            if (ip == null || ip.isBlank()) {
                return "未知";
            }
            return ip.startsWith("172.16.") ? "预发(" + ip + ")" : ip;
        }
    }
}
