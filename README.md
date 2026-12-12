> **Looking only for the Raspberry Pi Hub power-flicker / reboot fix?**  
> You do **not** need to install the self-hosted server in this repo. See [`hub-boot-fix/`](./hub-boot-fix) for a standalone, reversible `systemd` patch that prevents `MonitorApp v1.1.3` from stalling after power outages.
# Self-Hosted Lantern Power Monitor Server (LAN + Watchdog + ntfy Alerts)

Self-hosted backend for the Lantern Power Monitor Raspberry Pi hub featuring a browser-based LAN dashboard (`panelLANmgr.html`), 15-second communication and grid threshold watchdog, and `ntfy` push notifications.

## Quick Start
1. Copy `.env.example` to `.env` and set `APP_FOLDER` to your Docker appdata directory.
2. Deploy with `docker compose up -d --build` (or via Portainer Stacks).
3. Open `http://<SERVER_IP>:8080/currentmonitor/panelLANmgr.html` to create your account and configure `ntfy` alerts.
4. *(Optional)* Use `tailscale serve --bg http://127.0.0.1:8080` to connect the stock Android Lantern app over HTTPS for panel layout and voltage calibration.
