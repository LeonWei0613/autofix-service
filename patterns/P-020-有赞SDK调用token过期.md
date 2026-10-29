---
pattern_key: com.youzan.cloud.open.sdk.common.exception.SDKException#com.xiaoluyy.order.aop.ExternalApiInvokeAspect#interceptYouzanInvoke
title: 有赞API调用-token已过期
problem_type: TOKEN_EXPIRED
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 有赞API调用-token已过期

> 归集自 AF-20261022-733(累计1次)

## 根因模板

ExternalApiInvokeAspect 拦截的有赞调用抛 SDKException: AccessToken 过期。
获取 token 后未在有效期内刷新/缓存失效。

## 修复模板

token 获取处加过期感知(提前刷新或 401 触发重取一次再重放调用);
注意刷新本身的并发控制(多任务同时过期只刷一次)。
