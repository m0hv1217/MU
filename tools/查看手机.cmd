@echo off
chcp 65001 >nul
setlocal
rem ============================================================
rem  目-MU · 查看手机（双击运行，Windows / macOS / Linux 都能用 py 版）
rem  优先用 Python；没装 Python 就退回 PowerShell 版
rem  加参数例：查看手机.cmd --ai 123456      （顺便看一次模型推理结果）
rem ============================================================
title 目-MU · 查看手机
set "HERE=%~dp0"
set "ARGS=%*"

where python >nul 2>nul
if %errorlevel%==0 (
  python "%HERE%工具-查看手机.py" %ARGS%
  goto done
)
where py >nul 2>nul
if %errorlevel%==0 (
  py -3 "%HERE%工具-查看手机.py" %ARGS%
  goto done
)

echo 没找到 Python，改用 PowerShell 版（功能一样，只是不能跨平台）。
powershell -NoProfile -ExecutionPolicy Bypass -File "%HERE%工具-查看手机.ps1"

:done
echo.
pause
