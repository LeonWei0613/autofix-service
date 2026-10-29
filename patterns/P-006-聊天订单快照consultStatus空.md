---
pattern_key: java.lang.NullPointerException#com.xiaoluyy.order.biz.impl.ChatOrderSnapshotBizServiceImpl#saveChatOrderSnapshot
title: 聊天订单快照-consultStatus为null
problem_type: NPE
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 聊天订单快照-consultStatus为null

> 归集自 AF-20261022-727(累计15次)

## 根因模板

doctorConsultService.getDoctorConsultStatus 返回 null 时, saveChatOrderSnapshot
直接读 isOnline 字段抛 NPE。上游服务查不到该 consult 时返回 null 是常态路径而非异常。

## 修复模板

判空兜底: null 时按"离线"处理并记 WARN(带 consultId 便于反查缺失原因), 不中断快照落库;
快照完整性优先于在线状态准确性。
