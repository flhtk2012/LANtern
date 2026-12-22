FROM tomcat:9.0-jdk17 AS builder

RUN apt-get update && apt-get install -y --no-install-recommends git unzip && rm -rf /var/lib/apt/lists/*

RUN git clone --depth 1 https://github.com/MarkBryanMilligan/LanternPowerMonitor.git /tmp/upstream && \
    cd /tmp/upstream/java && chmod +x ./gradlew && \
    ./gradlew :lantern-powermonitor-service:war -x test --no-daemon --stacktrace && \
    mkdir -p /tmp/war_extract /tmp/tools/classes && \
    cd /tmp/war_extract && jar xf /tmp/upstream/java/lantern-powermonitor-service/build/libs/lantern-powermonitor-service-*.war && \
    javac -cp "/tmp/war_extract/WEB-INF/lib/*" -d /tmp/tools/classes \
          /tmp/upstream/java/lantern-powermonitor-config/src/main/java/com/lanternsoftware/powermonitor/CreateAuthKey.java \
          /tmp/upstream/java/lantern-powermonitor-config/src/main/java/com/lanternsoftware/powermonitor/CreateMongoConfig.java

COPY VERSION /tmp/VERSION
COPY src/ /tmp/custom_src/
COPY webapp/ /tmp/custom_webapp/

RUN mkdir -p /tmp/custom_classes /tmp/root_webapp && \
    find /tmp/custom_src -name "*.java" > /tmp/sources.txt && \
    javac -cp "/usr/local/tomcat/lib/servlet-api.jar:/tmp/war_extract/WEB-INF/lib/*:/tmp/war_extract/WEB-INF/classes" \
          -d /tmp/custom_classes @/tmp/sources.txt && \
    cp -r /tmp/custom_classes/* /tmp/war_extract/WEB-INF/classes/ && \
    if [ -d /tmp/custom_webapp/ROOT ]; then cp -r /tmp/custom_webapp/ROOT/* /tmp/root_webapp/ && rm -rf /tmp/custom_webapp/ROOT; fi && \
    cp -r /tmp/custom_webapp/* /tmp/war_extract/ && \
    sed -i "s/__APP_VERSION__/$(tr -d '\r\n' < /tmp/VERSION)/g" /tmp/war_extract/panelLANmgr.html /tmp/war_extract/circuitTimeline.html && \
    sed -i 's|<transport-guarantee>CONFIDENTIAL</transport-guarantee>|<transport-guarantee>NONE</transport-guarantee>|g' /tmp/war_extract/WEB-INF/web.xml && \
    cd /tmp/war_extract && jar cf /tmp/currentmonitor.war .

FROM tomcat:9.0-jdk17
COPY --from=builder /tmp/currentmonitor.war /usr/local/tomcat/webapps/currentmonitor.war
COPY --from=builder /tmp/root_webapp/ /usr/local/tomcat/webapps/ROOT/
COPY --from=builder /tmp/tools/classes/ /opt/lantern-tools/classes/
COPY --from=builder /tmp/war_extract/WEB-INF/lib/ /opt/lantern-tools/lib/
COPY entrypoint.sh /usr/local/bin/entrypoint.sh
RUN sed -i 's/\r$//' /usr/local/bin/entrypoint.sh && chmod +x /usr/local/bin/entrypoint.sh

EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
