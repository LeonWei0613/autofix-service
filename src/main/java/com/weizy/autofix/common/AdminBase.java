package com.weizy.autofix.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 管理接口的本机基址, 供诊断卡与日报拼"给人抄的 curl 命令"用。
 *
 * 为什么不直接在卡片文案里写死 localhost:18090: 端口由 server.port 决定,
 * 写死之后一旦改端口, 群里那条 curl 就连不上 —— 而现象看起来像"服务挂了"
 * 或"标记接口没生效", 很少有人会先怀疑是卡片把端口印错了。
 * 三处文案各写一遍, 改端口时必然漏掉其中一两处。
 */
@Component
public class AdminBase {

    private final String host;

    public AdminBase(@Value("${server.port:18090}") int port) {
        this.host = "localhost:" + port;
    }

    /** 形如 localhost:18090, 不带协议前缀(卡片里越短越好读, curl 也认) */
    public String host() {
        return host;
    }

    /**
     * 拼一条 /admin 下的本机地址。
     *
     * @param path 工单号/子路径, 可带 query, 如 {@code AF-1/status?to=RESOLVED}
     */
    public String admin(String path) {
        return host + "/admin/" + path;
    }
}
