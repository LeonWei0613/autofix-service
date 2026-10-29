---
pattern_key: org.springframework.dao.DuplicateKeyException#com.xiaoluyy.order.biz.impl.HerbOrderBizServiceImpl#saveBatch
title: 草药订单分批保存-batch_id重复
problem_type: DUP_KEY_BATCH
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 草药订单分批保存-batch_id重复

> 归集自 AF-20261021-725(累计50次)

## 根因模板

saveBatch 生成 batch_id = orderId + "_" + batchNum, 同单内 batchNum 重复
或重复提交导致 xlyy_order_for_herb_batch 唯一键冲突。入参 batchSaveList 未去重。

## 修复模板

保存前对 batchSaveList 按 batchNum 去重(重号直接拒绝并报参数错误, 而不是落库时炸);
接口层加幂等(同订单同批次重复提交返回原结果)。
