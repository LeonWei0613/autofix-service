---
pattern_key: com.pingplusplus.exception.InvalidRequestException#com.xiaoluyy.order.core.service.impl.PingppCoreServiceImpl#pingppRefund
title: Ping++退款-已全额退款后重复发起
problem_type: REFUND_DUP
risk_level: REDLINE
verify_gates: compile,unit,diff
status: ACTIVE
---

# Ping++退款-已全额退款后重复发起

> 归集自 AF-20261020-674(累计5291次)

## 根因模板

订单已全额退款后再次发起退款, pingppRefund 未先校验剩余可退金额, Ping++ 以 InvalidRequest 拒绝。
高频来源是退款回调/重试链路对同一订单的重复触发。

## 修复模板

发起退款前先查已退总额与剩余可退: 剩余为 0 走幂等返回(直接判已完成)而非再调 Ping++;
回调与人工重试入口共用同一校验。资金链路, 修复必须人工评审。
