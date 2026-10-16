# autofix-service (V1 验证版)

SLS ERROR 拉取 → 堆栈指纹聚合 → 本地代码上下文切片 → LLM 根因与修复方案 → 钉钉诊断卡片（含可粘贴到 Qoder 的修复工单）。

**边界：本服务全程只读（SLS 读 + 本地仓库读），不碰 git 写操作、不开 MR、不改代码。产出仅为卡片文本与本地报告。**

## 启动

```bash
# 1. 填配置(二选一):
#    a. 环境变量: AUTOFIX_LLM_KEY / AUTOFIX_DINGTALK_WEBHOOK / AUTOFIX_DINGTALK_SECRET /
#                AUTOFIX_SLS_AK_ID / AUTOFIX_SLS_AK_SECRET
#    b. 或创建 src/main/resources/application-local.yml(已 gitignore):
#       autofix.llm.api-key: sk-xxx
#       autofix.dingtalk.webhook: https://oapi.dingtalk.com/robot/send?access_token=xxx
#       autofix.dingtalk.secret: SECxxx
#       autofix.sls.access-key-id / access-key-secret: (复用慢SQL日报 AK)
mvn spring-boot:run
```

## 本地调试

| 接口 | 说明 |
|---|---|
| `GET /health` | 健康检查 + 配置就绪状态 |
| `POST /run/now` | 手动触发一轮拉取诊断（不用等定时） |

服务日志直接控制台输出。首个验收用例：cloudonlineapi 预发 `NotifyUnReceiveHerbOrderTask` 每小时超时。

## 产物位置

| 产物 | 路径 |
|---|---|
| 诊断卡片 | 钉钉「AutoFix 验证群」 |
| 完整报告(证据+代码切片+LLM全文) | `~/.autofix/reports/AF-*.md` |
| 台账(SQLite) | `~/.autofix/ledger.db` |
| 拉取游标 | `~/.autofix/state.json` |

## 配置速查（application.yml 全量占位）

- `autofix.sls.*`：SLS endpoint/AK/project/logstores/query。**新服务接入 = logstores 加一项 + repos 加映射**
- `autofix.env.ip-filters`：环境网段过滤（当前仅预发 172.16.1.*；切生产改这里）
- `autofix.repos.*`：logstore→本地仓库路径映射（代码上下文源，只读）
- `autofix.llm.*`：百炼 OpenAI 兼容 endpoint/model/key（将来切公司资源只改这两个值）
- `autofix.dingtalk.*`：群机器人 webhook + 加签密钥
- `autofix.dedup.re-push-hours`：同一指纹重推间隔（降噪）
