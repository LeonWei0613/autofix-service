package com.weizy.autofix;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * AutoFix V1 验证版入口。
 *
 * 职责边界: 全链路只读(SLS 读 + 本地仓库读), 不执行 git 写操作、不开 MR、不修改任何业务仓库代码。
 * LLM 产出的修复方案仅为卡片文本与本地报告, 落盘修复由人(粘贴工单到 Qoder 会话)执行。
 */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class AutoFixApplication {

    public static void main(String[] args) {
        SpringApplication.run(AutoFixApplication.class, args);
    }
}
