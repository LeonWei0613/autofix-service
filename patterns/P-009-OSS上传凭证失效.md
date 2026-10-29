---
pattern_key: com.aliyun.oss.OSSException#com.xiaoluyy.tractor.AliCloudUploader#upload
title: OSS上传-访问密钥被禁用
problem_type: OSS_CREDENTIAL
risk_level: REDLINE
verify_gates: compile,unit,diff
status: ACTIVE
---

# OSS上传-访问密钥被禁用

> 归集自 AF-20261021-721(累计9次)

## 根因模板

AliCloudUploader.upload 抛 OSSException, 根因是 OSS AccessKey 被禁用。
凭证类故障表现为全部上传持续失败, 伴随凭证错误码。

## 修复模板

核对 OSS 控制台 AccessKey 状态并轮换密钥; 配置侧走环境变量/local 配置注入,
代码不改动。凭证变更须人工执行并验证。
