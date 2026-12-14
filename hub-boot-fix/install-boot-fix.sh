#!/usr/bin/env bash
set -euo pipefail

APP_DIR="/opt/currentmonitor"
SERVICE_NAME="currentmonitor.service"
UNIT_FILE="/etc/systemd/system/${SERVICE_NAME}"
DROPIN_DIR="/etc/systemd/system/${SERVICE_NAME}.d"
DROPIN_FILE="${DROPIN_DIR}/override.conf"
WAIT_SCRIPT="${APP_DIR}/wait-for-server.sh"
BACKUP_DIR="${APP_DIR}/backups/$(date +%Y%m%d_%H%M%S)"

if [[ $EUID -ne 0 ]]; then
  echo "ERROR: Please run with sudo: sudo bash $0"
  exit 1
fi

if [[ ! -f "${UNIT_FILE}" ]]; then
  echo "ERROR: ${UNIT_FILE} not found. Is Lantern Current Monitor installed in ${APP_DIR}?"
  exit 1
fi

echo "=== 1. Backing up existing configuration to ${BACKUP_DIR} ==="
mkdir -p "${BACKUP_DIR}"
cp -p "${UNIT_FILE}" "${BACKUP_DIR}/"
[[ -f "${APP_DIR}/config.json" ]] && cp -p "${APP_DIR}/config.json" "${BACKUP_DIR}/"
[[ -d "${DROPIN_DIR}" ]] && cp -rp "${DROPIN_DIR}" "${BACKUP_DIR}/override.d.bak"
echo "Backup complete."

echo "=== 2. Installing network & server readiness gate (${WAIT_SCRIPT}) ==="
cat << 'EOF' > "${WAIT_SCRIPT}"
#!/usr/bin/env bash
# Waits for network + Lantern server HTTP readiness before launching MonitorApp.
# Prevents MonitorApp v1.1.3 from hanging in BluetoothConfig() on boot/power flicker.

CONFIG_FILE="/opt/currentmonitor/config.json"
MAX_WAIT_SEC=120
SLEEP_SEC=2

if [[ ! -f "${CONFIG_FILE}" ]]; then
  echo "[wait-for-server] No config.json found; proceeding immediately for initial setup."
  exit 0
fi

PARSED=$(python3 - << 'PY'
import json, re, os

try:
    with open("/opt/currentmonitor/config.json", "r") as f:
        cfg = json.load(f)
except Exception:
    print("SKIP")
    raise SystemExit(0)

host = (cfg.get("host") or "").strip().rstrip("/")
user = (cfg.get("username") or "").strip()

if not host or not user:
    print("SKIP")
    raise SystemExit(0)

if host.endswith("/currentmonitor"):
    check_url = host + "/auth"
else:
    check_url = host + "/currentmonitor/auth"

upstream_url = ""
if "127.0.0.1" in host or "localhost" in host:
    proxy_path = "/opt/currentmonitor/dual_proxy.py"
    if os.path.exists(proxy_path):
        txt = open(proxy_path, "r", errors="ignore").read()
        m = re.search(r'https?://(?!127\.0\.0\.1|localhost)[0-9a-zA-Z\.\-:]+', txt)
        if m:
            u = m.group(0).rstrip("/")
            upstream_url = u if u.endswith("/currentmonitor") else u + "/currentmonitor/auth"

print(f"CHECK|{check_url}|{upstream_url}")
PY
)

if [[ "${PARSED}" == "SKIP" ]]; then
  echo "[wait-for-server] Hub not yet configured (no host/username); starting normally."
  exit 0
fi

CHECK_URL=$(echo "${PARSED}" | cut -d'|' -f2)
UPSTREAM_URL=$(echo "${PARSED}" | cut -d'|' -f3)

echo "[wait-for-server] Waiting up to ${MAX_WAIT_SEC}s for ${CHECK_URL}..."
ELAPSED=0
while (( ELAPSED < MAX_WAIT_SEC )); do
  CODE=$(curl -sk -m 3 -o /dev/null -w "%{http_code}" "${CHECK_URL}" || true)
  if [[ "${CODE}" != "000" && -n "${CODE}" ]]; then
    if [[ -n "${UPSTREAM_URL}" ]]; then
      UCODE=$(curl -sk -m 3 -o /dev/null -w "%{http_code}" "${UPSTREAM_URL}" || true)
      if [[ "${UCODE}" != "000" && -n "${UCODE}" ]]; then
        echo "[wait-for-server] Local proxy (HTTP ${CODE}) and upstream ${UPSTREAM_URL} (HTTP ${UCODE}) are ready after ${ELAPSED}s."
        exit 0
      fi
    else
      echo "[wait-for-server] Server ${CHECK_URL} responded (HTTP ${CODE}) after ${ELAPSED}s."
      exit 0
    fi
  fi
  sleep "${SLEEP_SEC}"
  ELAPSED=$((ELAPSED + SLEEP_SEC))
done

echo "[wait-for-server] WARNING: Timed out after ${MAX_WAIT_SEC}s waiting for server; launching MonitorApp anyway."
exit 0
EOF

chmod 755 "${WAIT_SCRIPT}"

echo "=== Installing Wi-Fi link watchdog ==="
cat << 'EOF' > /opt/currentmonitor/wifi-watchdog.sh
#!/usr/bin/env bash
FAIL_FILE="/run/wifi-watchdog-fails"
GW=$(ip route | awk '/default/ {print $3; exit}')
[ -z "$GW" ] && GW=$(awk '/^nameserver/ {print $2; exit}' /etc/resolv.conf 2>/dev/null || true)
if [ -n "$GW" ] && ping -c 2 -W 3 "$GW" >/dev/null 2>&1; then
  rm -f "$FAIL_FILE"; exit 0
fi
FAILS=0; [ -f "$FAIL_FILE" ] && FAILS=$(cat "$FAIL_FILE")
FAILS=$((FAILS + 1)); echo "$FAILS" > "$FAIL_FILE"
logger -t wifi-watchdog "Gateway ${GW:-unknown} unreachable (attempt $FAILS)"
wpa_cli -i wlan0 reconfigure >/dev/null 2>&1 || true
ip link set wlan0 down && sleep 2 && ip link set wlan0 up
[ "$FAILS" -ge 5 ] && logger -t wifi-watchdog "Wi-Fi dead for 10m; rebooting hub" && /sbin/reboot
EOF
chmod 755 /opt/currentmonitor/wifi-watchdog.sh
printf "[Unit]\nDescription=LANtern Hub Wi-Fi Link Watchdog\n\n[Service]\nType=oneshot\nExecStart=/opt/currentmonitor/wifi-watchdog.sh\n" > /etc/systemd/system/lantern-wifi-watchdog.service
printf "[Unit]\nDescription=Check Wi-Fi gateway every 2 minutes\n\n[Timer]\nOnBootSec=2min\nOnUnitActiveSec=2min\n\n[Install]\nWantedBy=timers.target\n" > /etc/systemd/system/lantern-wifi-watchdog.timer
echo "=== 3. Applying systemd drop-in override (${DROPIN_FILE}) ==="
mkdir -p "${DROPIN_DIR}"
cat << EOF > "${DROPIN_FILE}"
[Unit]
After=syslog.target network-online.target lantern-dual.service
Wants=network-online.target

[Service]
ExecStartPre=${WAIT_SCRIPT}
TimeoutStartSec=150
Restart=always
RestartSec=15
EOF

echo "=== 4. Reloading systemd and verifying service ==="
systemctl daemon-reload
systemctl enable --now lantern-wifi-watchdog.timer
systemctl restart "${SERVICE_NAME}"
sleep 2
systemctl status "${SERVICE_NAME}" --no-pager -l | head -n 15

echo ""
echo "SUCCESS: Boot-resilience fix installed!"
echo "Backup saved to: ${BACKUP_DIR}"
echo "To undo at any time, run: sudo bash ${APP_DIR}/restore-boot-fix.sh"