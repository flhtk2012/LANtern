#!/usr/bin/env bash
set -euo pipefail
[[ $EUID -ne 0 ]] && echo "ERROR: Run with sudo" && exit 1
systemctl disable --now lantern-wifi-watchdog.timer 2>/dev/null || true
rm -f /etc/systemd/system/lantern-wifi-watchdog.{timer,service} /opt/currentmonitor/wifi-watchdog.sh /run/wifi-watchdog-fails
rm -f /etc/systemd/system/currentmonitor.service.d/override.conf /opt/currentmonitor/wait-for-server.sh
rmdir --ignore-fail-on-non-empty /etc/systemd/system/currentmonitor.service.d 2>/dev/null || true
systemctl daemon-reload && systemctl restart currentmonitor.service
echo "RESTORED: Original currentmonitor.service configuration is active again."