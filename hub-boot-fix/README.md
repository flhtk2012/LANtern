# Hub Outage & Wi-Fi Recovery Fix

Fixes MonitorApp v1.1.3 hanging at startup before Wi-Fi connects, disables wlan0 power-save sleep, and recovers dropped Wi-Fi links inside metal panels. Works with both cloud and self-hosted backends.

## Install
```bash
curl -fsSL https://githubusercontent.com | sudo bash
```

## Uninstall
```bash
sudo bash /opt/currentmonitor/restore-boot-fix.sh
```
