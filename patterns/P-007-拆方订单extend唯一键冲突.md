---
pattern_key: org.springframework.dao.DuplicateKeyException#com.xiaoluyy.order.biz.impl.HerbOrderBizServiceImpl#submitSplitOrder
title: 拆方订单提交-extend表唯一键冲突
problem_type: DUP_KEY_SPLIT
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 拆方订单提交-extend表唯一键冲突

> 归集自 AF-20261020-683(累计14次)

## 根因模板

提交拆方订单插 xlyy_order_for_herb_extend 撞 idx_order_id:
同 orderId 的 extend 行已存在, 重复提交或并发拆方是主因。

## 修复模板

存在即幂等返回已有结果(拆方是低频操作, 重复提交大概率是前端重试);
或改为"存在则更新"语义, 依据业务对账后定。
