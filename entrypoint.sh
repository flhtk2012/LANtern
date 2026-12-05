#!/usr/bin/env bash
set -e
mkdir -p /opt/tomcat

CP="/opt/lantern-tools/lantern-config.jar:/usr/local/tomcat/webapps/currentmonitor/WEB-INF/lib/*"
if [ ! -d /usr/local/tomcat/webapps/currentmonitor/WEB-INF/lib ]; then
  mkdir -p /tmp/war_libs
  unzip -q -j /usr/local/tomcat/webapps/currentmonitor.war "WEB-INF/lib/*" -d /tmp/war_libs
  CP="/opt/lantern-tools/lantern-config.jar:/tmp/war_libs/*"
fi

if [ ! -f /opt/tomcat/authKey.dat ]; then
  echo "Initializing /opt/tomcat/authKey.dat..."
  java -cp "$CP" com.lanternsoftware.powermonitor.CreateAuthKey
fi

if [ ! -f /opt/tomcat/mongo.cfg ]; then
  echo "Initializing /opt/tomcat/mongo.cfg..."
  java -cp "$CP" com.lanternsoftware.powermonitor.CreateMongoConfig \
    "${MONGO_HOST:-lantern-mongo}" "${MONGO_USER:-lanternadmin}" "${MONGO_PASS:-pass}"
fi

rm -rf /tmp/war_libs
exec catalina.sh run
