#!/usr/bin/env bash
set -euo pipefail

APP_DIR="/opt/currentmonitor"
SVC="currentmonitor.service"
DROPIN_DIR="/etc/systemd/system/${SVC}.d"
BACKUP_DIR="${APP_DIR}/backups/$(date +%Y%m%d_%H%M%S)"

[[ $EUID -eq 0 ]] || { echo "Run with sudo: sudo bash $0"; exit 1; }
[[ -f "/etc/systemd/system/${SVC}" ]] || { echo "Missing ${SVC}"; exit 1; }

mkdir -p "${BACKUP_DIR}" "${DROPIN_DIR}"
cp -p "/etc/systemd/system/${SVC}" "${BACKUP_DIR}/"
[[ -f "${APP_DIR}/config.json" ]] && cp -p "${APP_DIR}/config.json" "${BACKUP_DIR}/"

cat << 'EOF' > "${APP_DIR}/wait-for-server.sh"
#!/usr/bin/env bash
CFG="/opt/currentmonitor/config.json"
[[ -f "$CFG" ]] || exit 0
URL=$(python3 -c 'import json; c=json.load(open("/opt/currentmonitor/config.json")); h=(c.get("host") or "").strip().rstrip("/"); u=(c.get("username") or "").strip(); print("" if not h or not u else (h+"/auth" if h.endswith("/currentmonitor") else h+"/currentmonitor/auth"))' 2>/dev/null || true)
[[ -z "$URL" ]] && exit 0
for i in $(seq 1 60); do
  CODE=$(curl -sk -m 3 -o /dev/null -w "%{http_code}" "$URL" || true)
  [[ "$CODE" != "000" && -n "$CODE" ]] && exit 0
  sleep 2
done
EOF
chmod 755 "${APP_DIR}/wait-for-server.sh"

cat << 'EOF' > "${APP_DIR}/wifi-watchdog.sh"
#!/usr/bin/env bash
/sbin/iwconfig wlan0 power off >/dev/null 2>&1 || true
FAIL_FILE="/run/wifi-watchdog-fails"
GW=$(ip route | awk '/default/ {print $3; exit}')
[[ -z "$GW" ]] && GW=$(awk '/^nameserver/ {print $2; exit}' /etc/resolv.conf 2>/dev/null || true)
if [[ -n "$GW" ]] && ping -c 2 -W 3 "$GW" >/dev/null 2>&1; then
  rm -f "$FAIL_FILE"; exit 0
fi
FAILS=$(( $(cat "$FAIL_FILE" 2>/dev/null || echo 0) + 1 ))
echo "$FAILS" > "$FAIL_FILE"
logger -t wifi-watchdog "Gateway ${GW:-unknown} unreachable (attempt $FAILS)"
wpa_cli -i wlan0 reconfigure >/dev/null 2>&1 || true
ip link set wlan0 down && sleep 2 && ip link set wlan0 up
[[ "$FAILS" -ge 3 ]] && logger -t wifi-watchdog "Wi-Fi dead 15m; rebooting" && /sbin/reboot
EOF
chmod 755 "${APP_DIR}/wifi-watchdog.sh"

cat << 'EOF' > /etc/systemd/system/lantern-wifi-watchdog.service
[Unit]
Description=LANtern Hub Wi-Fi Link Watchdog
[Service]
Type=oneshot
LogLevelMax=warning
ExecStart=/opt/currentmonitor/wifi-watchdog.sh
EOF

cat << 'EOF' > /etc/systemd/system/lantern-wifi-watchdog.timer
[Unit]
Description=Check Wi-Fi gateway every 5 minutes
[Timer]
OnBootSec=2min
OnUnitActiveSec=5min
[Install]
WantedBy=timers.target
EOF

cat << 'EOF' > "${DROPIN_DIR}/override.conf"
[Unit]
After=syslog.target network-online.target
Wants=network-online.target
[Service]
ExecStartPre=/opt/currentmonitor/wait-for-server.sh
TimeoutStartSec=150
Restart=always
RestartSec=15
EOF

cat << 'EOF' > "${APP_DIR}/restore-boot-fix.sh"
#!/usr/bin/env bash
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "Run with sudo"; exit 1; }
systemctl disable --now lantern-wifi-watchdog.timer 2>/dev/null || true
rm -f /etc/systemd/system/lantern-wifi-watchdog.{timer,service} /opt/currentmonitor/wifi-watchdog.sh /run/wifi-watchdog-fails
rm -f /etc/systemd/system/currentmonitor.service.d/override.conf /opt/currentmonitor/wait-for-server.sh
rmdir --ignore-fail-on-non-empty /etc/systemd/system/currentmonitor.service.d 2>/dev/null || true
systemctl daemon-reload && systemctl restart currentmonitor.service
echo "RESTORED: Original currentmonitor.service configuration active."
EOF
chmod 755 "${APP_DIR}/restore-boot-fix.sh"

systemctl daemon-reload
systemctl enable --now lantern-wifi-watchdog.timer
systemctl restart "${SVC}"
echo "SUCCESS: Hub boot-resilience & Wi-Fi link watchdog installed."
