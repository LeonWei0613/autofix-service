---
pattern_key: java.util.ServiceConfigurationError#com.xiaoluyy.order.core.service.impl.BaiWangInvoiceServiceImpl#outputEinvoiceQuery
title: 百望发票查询-SPI配置文件缺失
problem_type: SPI_CONFIG
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 百望发票查询-SPI配置文件缺失

> 归集自 AF-20261022-730(累计6次)

## 根因模板

ServiceLoader 加载拦截器时找不到 output/ 下的运行时配置文件(带 commit hash
的临时产物, 发版后被清理), 抛 ServiceConfigurationError。

## 修复模板

该文件是打包副产物, 依赖它属于部署脚本的脆弱设计: 改为读取 classpath 稳定资源;
短期可在启动脚本生成固定名文件。
