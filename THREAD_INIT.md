# LANtern — Thread Initialization & Operational Handoff (`v1.3.3`)

## 1. Current Environment & Deployment State
* **GitHub (`flhtk2012/LANtern`, `main`):** At `v1.3.3` (`VERSION` = `1.3.3`). Includes Java 17 `HttpClient` push delivery (`User-Agent: LANtern-PowerMonitor/1.3`), `SITE_NAME` alert prefixes (`[flomvpi]` / `[omv-pi-c]`), `?action=timeline` backend, and compact 8-inch tablet `circuitTimeline.html`.
* **Production Server (`flomvpi` / `192.168.254.6`):** Running `ghcr.io/flhtk2012/lantern-server:1.3.3` (`lantern-tomcat` + `lantern-mongo`) via Portainer stack with `SITE_NAME=flomvpi` verified end-to-end.
* **Sandbox Server (`omv-pi-c` / `192.168.254.5`):** Running `ghcr.io/flhtk2012/lantern-server:1.3.3` via Portainer stack with `SITE_NAME=omv-pi-c` verified end-to-end.
* **Lantern Hub (`raspberrypi` / `192.168.254.13`):** Raspberry Pi 3 running `MonitorApp v1.1.3` (`/opt/currentmonitor/lantern-currentmonitor.jar`) + `lantern-dual.service` failover proxy.

## 2. Upstream Decommission & Disaster-Recovery Artifacts
* **Upstream Offline (`lanternpowermonitor.com` & GitHub 404):** Both `lanternpowermonitor.com` and `MarkBryanMilligan/LanternPowerMonitor` on GitHub are permanently offline (404). Do not rely on upstream URLs during builds or troubleshooting; our self-hosted `ghcr.io/flhtk2012/lantern-server` images (`1.3.0` base + `1.3.3`) and local repo are the canonical source of truth.
* **Verified Live Hub SD Card Clones (`3.0 GB`, `PTUUID=4c6e7ecf`):**
  * `flomvpi` (`192.168.254.6`): `/flomvpibak/lantern/hub/lantern-hub-2026-12-23.img` (+ `.sha256`, verified `OK`).
  * `omv-pi-c` (`192.168.254.5`): `/omv-pi-cbak/lantern/hub/lantern-hub-2026-12-23.img` (+ `.sha256`, verified `OK`).
  * Flashable directly onto any 4 GB+ microSD card via Raspberry Pi Imager or Balena Etcher for immediate Pi 3 hub replacement with zero edits.

## 3. LANtern-Specific Architecture & Pitfalls
* **Container Names & Webapp Path:** Tomcat container is **`lantern-tomcat`**, paired with **`lantern-mongo`** (`mongo:4.4.18`, pinned for ARMv8.0-A compatibility). Live webapps inside the container reside at **`/usr/local/tomcat/webapps/currentmonitor/`**.
* **Universal Compose + `.env` Parity:** `docker-compose.yml` is identical across sites; site-specific `APP_FOLDER`, `PORT`, and `SITE_NAME` live in `lanternomv-flomvpi.env` and `lanternomv-pi-c.env` (tracked template: `.env.example`).
* **Servlet Patch Anchoring (`PanelLanMgrServlet.java`):** `MongoDatabase db = getDb();` appears in multiple methods (`runWatchdog`, `serveGet`, `doPost`). Always anchor replacements to full method signatures and verify via `git --no-pager diff` before committing.

## 4. Pending Objectives & Next Thread Roadmap
1. **Backend Native CT Port Filtering:** Update `serveTimeline` in `PanelLanMgrServlet.java` to skip un-ported breakers (`b.getPort() <= 0`) and include `"port"` natively in the `?action=timeline` JSON payload (`v1.3.4`).
2. **Archive Historical Docs & Schematics:** Query Wayback Machine / public forks to preserve historical `lanternpowermonitor.com` setup docs, CT specs, and wiring diagrams inside `docs/` in this repo.
3. **MongoDB Backup Audit & v2 Architecture Brainstorm:** Audit automated backup retention on `flomvpi`/`omv-pi-c` and evaluate a next-gen lightweight stack (e.g., SQLite/TimescaleDB + Go/Python backend, and Pi 3 vs. ESP32 hub options).
