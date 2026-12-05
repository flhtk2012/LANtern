#!/usr/bin/env bash
set -e
mkdir -p /opt/tomcat

CP="/opt/lantern-tools/lantern-config.jar:/opt/lantern-tools/lib/*"

if [ ! -f /opt/tomcat/authKey.dat ]; then
  echo "Initializing /opt/tomcat/authKey.dat..."
  java -cp "$CP" com.lanternsoftware.powermonitor.CreateAuthKey
fi

if [ ! -f /opt/tomcat/mongo.cfg ]; then
  echo "Initializing /opt/tomcat/mongo.cfg..."
  java -cp "$CP" com.lanternsoftware.powermonitor.CreateMongoConfig \
    "${MONGO_HOST:-lantern-mongo}" "${MONGO_USER:-lanternadmin}" "${MONGO_PASS:-pass}"
fi

exec catalina.sh run
