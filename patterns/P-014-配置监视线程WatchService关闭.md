---
pattern_key: java.nio.file.ClosedWatchServiceException#com.xiaoluyy.infra.config.ConfigWatcherThread#run
title: 配置监视线程-WatchService已关闭
problem_type: THREAD_LIFECYCLE
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 配置监视线程-WatchService已关闭

> 归集自 AF-20261022-729(累计4次)

## 根因模板

ConfigWatcherThread#run 的 WatchService 被提前关闭(服务关闭钩子与轮询线程
竞态), 线程继续 poll 抛 ClosedWatchServiceException。

## 修复模板

poll 捕获 ClosedWatchServiceException 视为正常退出信号(break 而非抛错);
关闭顺序: 先停线程再关 service。
