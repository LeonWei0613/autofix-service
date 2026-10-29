# 模式库(已知问题的根因/修复模板, V2.1)

模式定义是**声明态知识**：markdown 文件随版本库走，人/agent 可直接读写、git 可 review。
运行时由 `PatternLibrary` 启动全量加载进内存 Map；**成熟度（案例数/回滚率）不在文件里存**——
那是运行时数据，V2.2 落 `pattern_case` 表聚合，避免文件与库双写不一致。

## 文件格式

```markdown
---
pattern_key: 异常全限定名#类全限定名#方法
title: 一句话标题
problem_type: 问题类型短标签(如 NPE / DUP_KEY / RPC_TRANSPORT)
risk_level: REDLINE | SEMI | AUTO_CANDIDATE
verify_gates: compile,unit,diff
status: ACTIVE | RETIRED
---

# 标题

> 归集自 AF-xxxx(历史工单号与累计次数)

## 根因模板

(80~150 字结构性结论, 供 LLM 验证; 禁照抄——prompt 规定证据冲突以证据为准)

## 修复模板

(可执行修复思路, 分步描述)
```

## 纪律

- `pattern_key` 与指纹锚点**同口径**：`异常类型#首业务帧locationKey(类全名#方法)`，
  运行时匹配 = 指纹查 Map。方法重命名/异常类型变更会使模式失效（与指纹同命运，属预期）。
- 文件解析失败 **fail-fast 拒绝启动**（与台账同纪律）——防止带着半套模式静默运行。
- `README.md` 不会被当作模式加载。
- 风险档位是 V2.2 分级判定的初始倾向：资金/鉴权/凭证一律 REDLINE，保守优先。
- 命中计数为内存态（重启清零），只入日报可见性统计；模式命中率 ≠ 成熟度。
