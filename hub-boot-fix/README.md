# Hub Outage & Wi-Fi Recovery Fix

Prevents stock **Lantern Power Monitor** Raspberry Pi hubs (`MonitorApp v1.1.3`) from stalling after power flickers, premature boot startup, or Wi-Fi drops inside metal breaker panels.

Prevents `MonitorApp v1.1.3` from hanging in `BluetoothConfig()` on boot or power failure. `install-boot-fix.sh` writes two helper scripts—`wait-for-server.sh` and `wifi-watchdog.sh`—along with a `systemd` drop-in and 5-minute timer. The first script waits for network and Lantern server HTTP readiness before launching `MonitorApp`. The second script disables `wlan0` power-save sleep, pings your LAN's default gateway every 5 minutes, resets `wlan0` if unreachable, and reboots the hub if network communication isn't restored within 15 minutes.

* **No Firmware Modification:** Leaves `MonitorApp.jar` completely untouched.
* **Cloud or Self-Hosted:** Works identically with **LanternPowerMonitor.com** and self-hosted **LANtern** servers.

## Root Cause (MonitorApp v1.1.3)
1. **Boot Race Condition:** After a reboot or power flicker, `systemd` starts `currentmonitor.service` (~3.8s after boot) before `wlan0`, DHCP, and DNS finish initializing.
2. **Unhandled Provisioning Crash:** `MonitorApp.main()` (`MonitorApp.java:234`) makes a single non-retrying HTTP call to `/currentmonitor/auth`. When it fails (`UnknownHostException` / `ConnectTimeoutException`), execution falls through to `new BluetoothConfig()` (`MonitorApp.java:251`), throwing an `IndexOutOfBoundsException` when no BLE adapter is ready. The JVM stays alive with `auth_code == null` and never starts polling until manually power-cycled.
3. **Silent Wi-Fi Dropouts:** Metal breaker panels attenuate 2.4 GHz Wi-Fi; if `wlan0` enters power-save sleep or drops its association mid-run, reporting stops until the interface is reset.

## Install (Run on Raspberry Pi Hub)
```bash
curl -fsSL https://raw.githubusercontent.com/flhtk2012/LANtern/main/hub-boot-fix/install-boot-fix.sh | sudo bash
```

### What the Installer Configures
* **Timestamped Backup:** Saves your original `currentmonitor.service` and `config.json` under `/opt/currentmonitor/backups/<TIMESTAMP>/`.
* **Server Readiness Gate (`/opt/currentmonitor/wait-for-server.sh`):** Reads your configured `host` and `username` from `config.json` and polls `/currentmonitor/auth` (up to 120s) before starting `MonitorApp`.
* **`systemd` Drop-In (`/etc/systemd/system/currentmonitor.service.d/override.conf`):** Waits for `network-online.target`, runs `wait-for-server.sh` via `ExecStartPre`, and sets `Restart=always` (`RestartSec=15`).
* **Wi-Fi Link Watchdog (`lantern-wifi-watchdog.timer`):** Disables `wlan0` power-save sleep, pings the default gateway every 5 minutes (with `LogLevelMax=warning` to keep `daemon.log` quiet), bounces `wlan0` if unreachable, and reboots the Pi if connectivity stays down for 15 minutes (3 consecutive checks).
* **Local Rollback Script (`/opt/currentmonitor/restore-boot-fix.sh`):** Saved locally on the Pi for offline removal anytime.

## Uninstall / Rollback
```bash
sudo bash /opt/currentmonitor/restore-boot-fix.sh
```
