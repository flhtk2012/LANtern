# LANtern

## Hub Outage & Wi-Fi Fix (Cloud or Self-Hosted)
Prevents MonitorApp v1.1.3 from hanging after power flickers or Wi-Fi drops. See [hub-boot-fix](./hub-boot-fix) or run on your Pi:
```bash
curl -fsSL https://githubusercontent.com | sudo bash
```

## Self-Hosted Server (v1.2.5)
Local web dashboard, 15-second watchdog, and ntfy alerts. Set APP_FOLDER in .env, run docker compose up -d, and open http://<SERVER_IP>:8080/currentmonitor/panelLANmgr.html.
