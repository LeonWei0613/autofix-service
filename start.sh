#!/usr/bin/env bash
# AutoFix 服务启动脚本
# 用法: ./start.sh   (日志: logs/autofix-日期.log, 端口 18090)
JAVA_HOME=/Users/weizy/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
export JAVA_HOME
cd "$(dirname "$0")"
mkdir -p logs
LOG="logs/autofix-$(date +%Y%m%d).log"
nohup mvn spring-boot:run -q > "$LOG" 2>&1 &
echo "已启动, PID=$!"
echo "日志: $LOG"
echo "健康检查: curl http://localhost:18090/health"
echo "手动触发: curl -X POST http://localhost:18090/run/now"
