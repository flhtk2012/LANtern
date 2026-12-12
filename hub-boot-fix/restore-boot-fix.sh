#!/usr/bin/env bash
set -euo pipefail

APP_DIR="/opt/currentmonitor"
SERVICE_NAME="currentmonitor.service"
DROPIN_DIR="/etc/systemd/system/${SERVICE_NAME}.d"
DROPIN_FILE="${DROPIN_DIR}/override.conf"
WAIT_SCRIPT="${APP_DIR}/wait-for-server.sh"

if [[ $EUID -ne 0 ]]; then
  echo "ERROR: Please run with sudo: sudo bash $0"
  exit 1
fi

echo "=== Removing Lantern boot-resilience override ==="
rm -f "${DROPIN_FILE}"
rmdir --ignore-fail-on-non-empty "${DROPIN_DIR}" 2>/dev/null || true
rm -f "${WAIT_SCRIPT}"

systemctl daemon-reload
systemctl restart "${SERVICE_NAME}"
sleep 2
systemctl status "${SERVICE_NAME}" --no-pager -l | head -n 15

echo ""
echo "RESTORED: Original currentmonitor.service configuration is active again."
echo "Note: Your timestamped backup files remain untouched in ${APP_DIR}/backups/."