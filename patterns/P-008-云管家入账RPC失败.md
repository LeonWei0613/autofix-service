---
pattern_key: com.xiaoluyy.order.common.exception.order.BaseOrderException#com.xiaoluyy.order.core.service.cloud.impl.CloudAccountCoreServiceImpl#updateCloudOrganAccount
title: 云管家入账-account_service调用失败
problem_type: RPC_DOWNSTREAM
risk_level: REDLINE
verify_gates: compile,unit,diff
status: ACTIVE
---

# 云管家入账-account_service调用失败

> 归集自 AF-20261021-722(累计11次)

## 根因模板

updateCloudOrganAccount 调 account_service 云管家入账失败(服务异常或网络),
包装为 BaseOrderException 抛出。入账属资金链路, 失败必须可追溯。

## 修复模板

区分可重试(超时/连接)与不可重试(业务拒)分别处理; 可重试做退避重试+失败落补偿表;
重试前必须先查对方是否已入账成功(查询幂等), 防重复入账。
