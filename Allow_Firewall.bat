@echo off
:: Request Administrator privileges automatically
net session >nul 2>&1
if %errorlevel% neq 0 (
    powershell -Command "Start-Process '%~f0' -Verb RunAs"
    exit /b
)

echo Adding Windows Firewall rules for TouchLink (Private + Public / Hotspot)...
netsh advfirewall firewall delete rule name="TouchLink TCP" >nul 2>&1
netsh advfirewall firewall delete rule name="TouchLink UDP" >nul 2>&1

netsh advfirewall firewall add rule name="TouchLink TCP" dir=in action=allow protocol=TCP localport=27183,27185,27188 profile=any
netsh advfirewall firewall add rule name="TouchLink UDP" dir=in action=allow protocol=UDP localport=27184,27186,27187 profile=any

echo.
echo Done! TouchLink ports (TCP 27183,27185,27188 and UDP 27184,27186,27187) are now allowed on Wi-Fi and Mobile Hotspot.
pause
