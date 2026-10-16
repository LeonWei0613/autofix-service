#!/usr/bin/env bash
# AutoFix 服务停止脚本
pkill -f "spring-boot:run.*autofix" 2>/dev/null
pkill -f "autofix-service" 2>/dev/null
sleep 2
curl -s -m 2 http://localhost:18090/health > /dev/null 2>&1 && echo "仍在运行, 请手动检查" || echo "已停止"
