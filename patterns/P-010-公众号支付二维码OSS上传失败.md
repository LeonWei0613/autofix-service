---
pattern_key: com.xiaoluyy.cloudonlineapi.common.exception.HisBaseRuntimeException#com.xiaoluyy.cloudonlineapi.core.service.impl.HisOrderCoreServiceImpl#pingPPWxPubQrPay
title: 公众号支付二维码-生成时OSS上传失败
problem_type: PAY_QR_UPLOAD
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 公众号支付二维码-生成时OSS上传失败

> 归集自 AF-20261021-720(累计7次)

## 根因模板

pingPPWxPubQrPay 生成支付二维码后上传 OSS 失败, 包装为 HisBaseRuntimeException。
支付主链路未断, 失败点在二维码文件存储环节。

## 修复模板

OSS 上传失败时降级: 二维码内容直接返回前端本地渲染(跳过存储), 或重试;
不要让文件存储失败阻断支付单创建。
