---
pattern_key: com.auth0.jwt.exceptions.JWTDecodeException#com.xiaoluyy.passport.common.login.AppleAuthApi#getClaims
title: 苹果登录-idToken格式非法
problem_type: AUTH_DECODE
risk_level: REDLINE
verify_gates: compile,unit,diff
status: ACTIVE
---

# 苹果登录-idToken格式非法

> 归集自 AF-20261021-718(累计2次)

## 根因模板

AppleAuthApi.getClaims 解码 idToken 失败: token 非 3 段标准 JWT 格式。
客户端传错/被截断/被篡改都会走到这里, 属外部输入不可信的常态。

## 修复模板

解码前做格式预校验(按.分段计数), 非法格式返回明确 4xx 而不是 500;
鉴权链路任何修改都必须人工评审。
