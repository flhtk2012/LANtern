> **Looking only for the Raspberry Pi Hub power-flicker / Wi-Fi dropout fix?**  
> You do **not** need to install the self-hosted server in this repo. See **[`hub-boot-fix/`](./hub-boot-fix)** for a standalone, reversible `systemd` patch that works with both the official cloud backend and self-hosted servers.

# LANtern — Self-Hosted Lantern Power Monitor Server (v1.2.5)

Self-hosted, drop-in local backend for the **Lantern Power Monitor** Raspberry Pi hub (`MonitorApp v1.1.3`). Preserves full backward compatibility with the stock hub firmware and official Android app while adding a browser-based LAN dashboard (`panelLANmgr.html`), a 15-second communication and grid threshold watchdog, and `ntfy` push notifications.

## Features
* **Zero Hub Firmware Changes:** Works directly with stock Raspberry Pi hubs pointed at your local server IP.
* **Live LAN Dashboard (`panelLANmgr.html`):** Real-time 1-second circuit monitoring, breaker group summaries, visual breaker-panel layout view, and daily kWh energy totals.
* **15-Second Watchdog & `ntfy` Alerts:** Detects hub communication loss (`HUB_COM_LOST` / `HUB_COM_RESTORED`), low grid voltage (`GRID_VOLTAGE_LOW`), and low total wattage (`GRID_POWER_LOW`) with configurable repeat cooldowns and MongoDB alert history.
* **Stock Android App Support via Tailscale HTTPS:** Use `tailscale serve` to retain full **Panel Setup** and **Hub Voltage Calibration** in the official Android app.
* **Prebuilt Multi-Arch Image:** Published to GitHub Container Registry (`ghcr.io/flhtk2012/lantern-server:latest`) for `linux/amd64` and `linux/arm64` (alongside `mongo:4.4.18` for ARMv8.0-A Raspberry Pi compatibility).

## Quick Start
1. Clone the repository and create your `.env` file:
   ```bash
   git clone https://github.com/flhtk2012/LANtern.git
   cd LANtern
   cp .env.example .env
   ```
2. Edit `.env` and set `APP_FOLDER` to your persistent Docker appdata directory (and optionally `PORT`, default `8080`).
3. Deploy with `docker compose up -d` (or via Portainer Stacks).
4. Open `http://<SERVER_IP>:8080/currentmonitor/panelLANmgr.html` to create your account and configure `ntfy` alerts under the **Alerts** tab.
5. *(Optional)* Enable **MagicDNS** and **HTTPS Certificates** in Tailscale and run `tailscale serve --bg http://127.0.0.1:8080` to connect the stock Android Lantern app to `https://<machine>.<tailnet>.ts.net/currentmonitor/`.

## Credits & Upstream
Forked from and modeled after [Mark Bryan Milligan's Lantern Power Monitor](https://github.com/MarkBryanMilligan/LanternPowerMonitor) to preserve full protocol and client compatibility.