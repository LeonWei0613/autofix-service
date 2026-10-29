---
pattern_key: org.apache.thrift.transport.TTransportException#com.xiaoluyy.common.rpc.client.thrift.ClientProxy#invoke
title: Thrift调用-连接被对端关闭
problem_type: RPC_TRANSPORT
risk_level: SEMI
verify_gates: compile,unit,diff
status: ACTIVE
---

# Thrift调用-连接被对端关闭

> 归集自 AF-20261022-732(累计2次)

## 根因模板

ClientProxy#invoke 调用对端(如 DoctorAssignmentService)时连接被关闭,
服务端重启或连接池陈旧连接是主因。

## 修复模板

连接池加健康检测(借用前校验/空闲驱逐); 代理层对 TTransportException 做
有限次重试(重试需确认方法幂等)。
