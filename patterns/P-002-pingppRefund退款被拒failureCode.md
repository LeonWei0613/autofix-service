---
pattern_key: com.xiaoluyy.order.common.exception.order.OrderRefundException#com.xiaoluyy.order.core.service.impl.PingppCoreServiceImpl#pingppRefund
title: Ping++退款被拒-failureCode非空
problem_type: REFUND_REJECTED
risk_level: REDLINE
verify_gates: compile,unit,diff
status: ACTIVE
---

# Ping++退款被拒-failureCode非空

> 归集自 AF-20261020-675(累计1309次)

## 根因模板

退款请求已送达 Ping++ 但被拒: refund.getFailureCode() 非空且不为字符串"null",
pingppRefund 将其包装为 OrderRefundException 抛出。真实拒绝原因在 failureMsg。

## 修复模板

抛出前带上 failureCode/failureMsg 完整上下文(当前截断丢失关键信息);
区分可重试(网络/临时)与不可重试(余额不足/订单状态)两类拒绝, 不可重试直接幂等落终态。
