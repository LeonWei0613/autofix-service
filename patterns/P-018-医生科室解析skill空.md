---
pattern_key: java.lang.NullPointerException#com.xiaoluyy.common.kit.comment.kit.ToolStringUtils#getDoctorDepartment
title: 医生科室解析-skill字段为null
problem_type: NPE
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# 医生科室解析-skill字段为null

> 归集自 AF-20261022-728(累计2次)

## 根因模板

XlyyOrderForHerbPO#convertToBO 中 this.skill 为 null 时,
getDoctorDepartment 直接 split 抛 NPE。老订单无 skill 字段是合法数据形态。

## 修复模板

getDoctorDepartment 入参判空: null/空串返回空串(科室显示为空比 500 好);
convertToBO 对历史数据字段缺失整体容错。
