# LANtern — Thread Initialization & Operational Handoff (`v1.3.0`)

## 1. Current Environment & Deployment State
* **GitHub (`flhtk2012/LANtern`, `main`):** At `v1.3.0` (contains `?action=timeline` backend in `PanelLanMgrServlet.java` and compact 8-inch tablet `webapp/circuitTimeline.html`).
* **Test Server (`OMV-Pi-C` / `192.168.0.155`):** Running `ghcr.io/flhtk2012/lantern-server:1.3.0` (`lantern-tomcat` + `lantern-mongo` under Portainer stack `/data/compose/160/docker-compose.yml`), with the streamlined `circuitTimeline.html` hot-swapped into `/usr/local/tomcat/webapps/currentmonitor/circuitTimeline.html`.
* **Production Server (`flomvpi` / `192.168.0.151`):** Intentionally untouched on `v1.2.5` until `v1.3.0` is validated and promoted.

## 2. General UI & Tooling Rules (Cross-Project)
* **Never Paste Multi-Line Heredocs (`cat << 'EOF'`) Over SSH:** Pasting blocks with lines >100 chars or rapid base64 chunks into an SSH PTY overflows the terminal paste buffer and truncates/corrupts files. Always write files via PowerShell on Windows (`C:\Users\tjkre\Documents\docker_dev\LANtern`), push to `main`, and fetch on the Pi via `curl` or `docker cp`.
* **Guard Raw GitHub URLs in Shell Snippets:** Literal raw GitHub URLs in assistant code blocks can be sanitized down to the root domain. Always construct raw URLs via string concatenation (`U="https://raw.githubusercontent.""com/..."`) or `git clone`, and verify file size (`ls -lh`) after `curl` hot-swaps.
* **Compact 8-Inch Tablet Target:** Keep calendar/mode controls on a single horizontal row, KPIs on a single 4-column strip, and avoid redundant legend boxes when a clickable breakdown table already serves as the selector.

## 3. LANtern-Specific Architecture & Pitfalls
* **Container Names & Webapp Path:** The Tomcat container is named **`lantern-tomcat`** (not `lantern-server`), paired with **`lantern-mongo`** (`mongo:4.4.18`). Live webapps inside the container live at **`/usr/local/tomcat/webapps/currentmonitor/`**.
* **Portainer Redeploys:** Stacks are managed via Portainer (`/data/compose/160/docker-compose.yml` on `OMV-Pi-C`). Use Portainer **Update the stack -> Re-pull image and redeploy** for full image updates, or `docker cp` into `lantern-tomcat` for instant static HTML/JS hot-swaps.
* **Servlet Patch Anchoring (`PanelLanMgrServlet.java`):** `MongoDatabase db = getDb();` appears in multiple methods (`runWatchdog`, `serveGet`, `doPost`). Always anchor replacements to the full method signature (`private void serveGet(int accountId, HttpServletRequest req, HttpServletResponse resp)`) and verify match counts with `Select-String` before committing.
* **CT Port Filtering:** Un-ported breakers (`b.getPort() <= 0`) never collect telemetry and must be excluded from timeline views and tables.

## 4. Pending Cleanups & Next Thread Objectives
1. **Backend Port Native Filtering:** Update `serveTimeline` in `PanelLanMgrServlet.java` to skip `b.getPort() <= 0` and include `"port"` in the `?action=timeline` JSON payload natively.
2. **Data Restoration & Backup Strategy:** Recover missing days of MongoDB telemetry (`lantern-mongo`) and audit/upgrade the automated backup workflow.