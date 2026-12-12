# Optional Raspberry Pi Hub Boot-Resilience Patch (`MonitorApp v1.1.3`)

> **Standalone & Optional:** You do **not** need to run the self-hosted Lantern server in this repository to use this fix. It works with **any** Lantern Power Monitor Raspberry Pi hub—whether you point it at the official cloud backend or a self-hosted server.

## What Problem Does This Solve?
After a power flicker or reboot, Raspberry Pi OS often starts `currentmonitor.service` (~3–4 seconds after boot) **before** Wi-Fi (`wlan0`) and DHCP have finished connecting.
* Because `MonitorApp v1.1.3` only makes a single non-retrying `/auth` request at startup, that early network failure causes it to fall through to Bluetooth setup mode (`BluetoothConfig()`), throw an exception, and sit idle until you manually reboot or restart the service.

## How This Fix Works (Without Modifying Lantern's JAR)
1. **Automatic Backup First:** Saves a timestamped copy of your existing `currentmonitor.service` and `config.json` into `/opt/currentmonitor/backups/`.
2. **Pre-Flight Readiness Gate (`wait-for-server.sh`):** Uses a standard `systemd` drop-in override (`override.conf`) to wait until your Pi's network is up and your configured Lantern host responds to HTTP/HTTPS before launching `MonitorApp`. *(If your hub is brand new and unconfigured, it skips waiting so Bluetooth pairing works normally.)*
3. **Automatic Recovery:** Adds `Restart=always` and `RestartSec=15` so `systemd` automatically recovers the service if it ever exits unexpectedly.

---

## Quick Install (Run on Your Raspberry Pi Hub)

SSH into your Lantern Raspberry Pi hub and run:

```bash
curl -fsSL https://https://githubusercontent.comflhtk2012/LANtern/main/hub-boot-fix/install-boot-fix.sh -o /tmp/install-boot-fix.sh && sudo bash /tmp/install-boot-fix.sh
```

### Verify It Worked
Check the startup logs to confirm the readiness gate ran cleanly:
```bash
journalctl -u currentmonitor -n 20 --no-pager
```
You should see a line similar to:
`[wait-for-server] Server https://.../currentmonitor/auth responded (HTTP 200) after 0s.`

---

## One-Command Rollback / Uninstall

To remove the drop-in override and return `currentmonitor.service` to its exact original behavior:

```bash
curl -fsSL https://https://githubusercontent.comflhtk2012/LANtern/main/hub-boot-fix/install-boot-fix.sh -o /tmp/restore-boot-fix.sh && sudo bash /tmp/restore-boot-fix.sh
```
*(Your original timestamped backups remain safely stored in `/opt/currentmonitor/backups/`.)*