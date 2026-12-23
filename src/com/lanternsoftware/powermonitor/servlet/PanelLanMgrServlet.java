package com.lanternsoftware.powermonitor.servlet;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.lanternsoftware.powermonitor.context.Globals;
import com.lanternsoftware.powermonitor.datamodel.*;
import com.lanternsoftware.util.dao.DaoSerializer;
import com.lanternsoftware.util.dao.auth.AuthCode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.bson.types.Binary;
import java.nio.ByteBuffer;

@WebServlet(urlPatterns = "/panel_lan_data", loadOnStartup = 1)
public class PanelLanMgrServlet extends SecureServiceServlet {
  private static ScheduledExecutorService scheduler;
  private static volatile MongoClient sharedClient;

  private static final Map<String, Long> lastAlertSentMs = new ConcurrentHashMap<>();
  private static final Map<String, Boolean> activeAlertFlags = new ConcurrentHashMap<>();
  private static final Map<String, Long> circuitActiveSinceMs = new ConcurrentHashMap<>();
  private static final Map<String, Boolean> circuitTimerTripped = new ConcurrentHashMap<>();

  private static MongoDatabase getDb() {
    if (sharedClient == null) {
      synchronized (PanelLanMgrServlet.class) {
        if (sharedClient == null) {
          String host = System.getenv("MONGO_HOST") != null ? System.getenv("MONGO_HOST") : "lantern-mongo";
          String user = System.getenv("MONGO_USER") != null ? System.getenv("MONGO_USER") : "lanternadmin";
          String pass = System.getenv("MONGO_PASS") != null ? System.getenv("MONGO_PASS") : "pass";
          sharedClient = MongoClients.create("mongodb://" + user + ":" + pass + "@" + host + ":27017/?authSource=admin");
        }
      }
    }
    return sharedClient.getDatabase("CURRENT_MONITOR");
  }

  @Override
  public void init() throws ServletException {
    super.init();
    synchronized (PanelLanMgrServlet.class) {
      if (scheduler == null || scheduler.isShutdown()) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
          Thread t = new Thread(r, "lantern-watchdog");
          t.setDaemon(true);
          return t;
        });
        scheduler.scheduleAtFixedRate(PanelLanMgrServlet::runWatchdogCheck, 15, 15, TimeUnit.SECONDS);
      }
    }
  }

  @Override
  public void destroy() {
    synchronized (PanelLanMgrServlet.class) {
      if (scheduler != null) scheduler.shutdownNow();
    }
    super.destroy();
  }

  private static Document getOrCreateAlertConfig(MongoDatabase db, int accountId) {
    String id = String.valueOf(accountId);
    Document doc = db.getCollection("alert_config").find(new Document("_id", id)).first();
    Document defDoc = !"default".equals(id) ? db.getCollection("alert_config").find(new Document("_id", "default")).first() : null;
    String defNtfy = defDoc != null ? objStr(defDoc.get("ntfyUrl")).trim() : "";
    String defHook = defDoc != null ? objStr(defDoc.get("webhookUrl")).trim() : "";
    if (doc == null) {
      doc = new Document("_id", id)
          .append("enabled", true)
          .append("comTimeoutSec", 120)
          .append("minVoltage", 108.0)
          .append("minGridWatts", 0.0)
          .append("cooldownMin", 15)
          .append("ntfyUrl", defNtfy)
          .append("webhookUrl", defHook)
          .append("circuitTimers", new ArrayList<Document>());
      db.getCollection("alert_config").replaceOne(new Document("_id", id), doc, new ReplaceOptions().upsert(true));
    } else if (objStr(doc.get("ntfyUrl")).trim().isEmpty() && !defNtfy.isEmpty()) {
      doc.put("ntfyUrl", defNtfy);
      if (objStr(doc.get("webhookUrl")).trim().isEmpty() && !defHook.isEmpty()) doc.put("webhookUrl", defHook);
      db.getCollection("alert_config").replaceOne(new Document("_id", id), doc, new ReplaceOptions().upsert(true));
    }
    return doc;
  }

  private static void runWatchdogCheck() {
    try {
      MongoDatabase db = getDb();
      long now = System.currentTimeMillis();

      for (Document acctDoc : db.getCollection("account").find()) {
        int accountId = numInt(acctDoc.get("_id"), 0);
        if (accountId <= 0) continue;

        Document cfg = getOrCreateAlertConfig(db, accountId);
        if (!Boolean.TRUE.equals(cfg.get("enabled"))) continue;

        int timeoutSec = numInt(cfg.get("comTimeoutSec"), 120);
        double minVolts = numDbl(cfg.get("minVoltage"), 108.0);
        double minWatts = numDbl(cfg.get("minGridWatts"), 0.0);
        int cooldownMin = Math.max(1, numInt(cfg.get("cooldownMin"), 15));
        long cooldownMs = cooldownMin * 60_000L;

        double latestVoltage = 0.0;
        double totalWatts = 0.0;
        long latestReadTime = 0L;
        Map<Integer, Double> spaceWatts = new HashMap<>();

        for (Document pDoc : db.getCollection("breaker_power").find(new Document("account_id", accountId))) {
          int space = numInt(pDoc.get("space"), 0);
          double w = numDbl(pDoc.get("power"), 0.0);
          long rt = numLong(pDoc.get("read_time"), 0L);
          double v = numDbl(pDoc.get("voltage"), 0.0);
          spaceWatts.put(space, w);
          totalWatts += w;
          if (rt > latestReadTime) latestReadTime = rt;
          if (v > 0 && rt >= latestReadTime) latestVoltage = v;
        }

        if (latestReadTime > 0 && timeoutSec > 0) {
          long ageSec = (now - latestReadTime) / 1000L;
          String kCom = accountId + ":COM";
          if (ageSec > timeoutSec) {
            activeAlertFlags.put(kCom, true);
            recordAndDispatch(db, cfg, accountId, "CRITICAL", "HUB_COM_LOST",
                "Hub communication lost (" + ageSec + "s since last sample)", cooldownMs);
          } else if (Boolean.TRUE.equals(activeAlertFlags.get(kCom))) {
            activeAlertFlags.put(kCom, false);
            lastAlertSentMs.remove(kCom);
            recordAndDispatch(db, cfg, accountId, "INFO", "HUB_COM_RESTORED",
                "Hub communication restored (" + ageSec + "s ago)", 0L);
          }
        }

        if (latestReadTime > 0 && (now - latestReadTime) < 60_000L) {
          if (minVolts > 0 && latestVoltage > 0) {
            String kVolt = accountId + ":VOLT";
            if (latestVoltage < minVolts) {
              activeAlertFlags.put(kVolt, true);
              recordAndDispatch(db, cfg, accountId, "CRITICAL", "GRID_VOLTAGE_LOW",
                  String.format(Locale.US, "Grid voltage low: %.1f V (threshold %.1f V)", latestVoltage, minVolts), cooldownMs);
            } else if (Boolean.TRUE.equals(activeAlertFlags.get(kVolt))) {
              activeAlertFlags.put(kVolt, false);
              lastAlertSentMs.remove(kVolt);
              recordAndDispatch(db, cfg, accountId, "INFO", "GRID_VOLTAGE_RESTORED",
                  String.format(Locale.US, "Grid voltage restored: %.1f V", latestVoltage), 0L);
            }
          }

          if (minWatts > 0) {
            String kPwr = accountId + ":PWR";
            if (totalWatts < minWatts) {
              activeAlertFlags.put(kPwr, true);
              recordAndDispatch(db, cfg, accountId, "WARNING", "GRID_POWER_LOW",
                  String.format(Locale.US, "Total grid load low: %.0f W (threshold %.0f W)", totalWatts, minWatts), cooldownMs);
            } else if (Boolean.TRUE.equals(activeAlertFlags.get(kPwr))) {
              activeAlertFlags.put(kPwr, false);
              lastAlertSentMs.remove(kPwr);
              recordAndDispatch(db, cfg, accountId, "INFO", "GRID_POWER_RESTORED",
                  String.format(Locale.US, "Total grid load restored: %.0f W", totalWatts), 0L);
            }
          }

          Object timersObj = cfg.get("circuitTimers");
          if (timersObj instanceof List) {
            for (Object tObj : (List<?>) timersObj) {
              if (!(tObj instanceof Document)) continue;
              Document td = (Document) tObj;
              if (!Boolean.TRUE.equals(td.getOrDefault("enabled", true))) continue;

              String ruleId = objStr(td.get("id"));
              int space = numInt(td.get("space"), 0);
              String label = objStr(td.get("label")).trim();
              if (label.isEmpty()) label = "Space #" + space;
              double threshW = numDbl(td.get("minWatts"), 50.0);
              int maxMin = Math.max(1, numInt(td.get("maxMinutes"), 30));
              int rCoolMin = Math.max(1, numInt(td.get("cooldownMin"), cooldownMin));
              boolean notifyOff = Boolean.TRUE.equals(td.get("notifyOff"));

              String tKey = accountId + ":TMR:" + ruleId;
              double curW = spaceWatts.getOrDefault(space, 0.0);

              if (curW >= threshW) {
                long since = circuitActiveSinceMs.computeIfAbsent(tKey, k -> now);
                long runSec = (now - since) / 1000L;
                if (runSec >= maxMin * 60L) {
                  circuitTimerTripped.put(tKey, true);
                  long runMin = runSec / 60L;
                  recordAndDispatch(db, cfg, accountId, "WARNING", "CIRCUIT_TIMER_EXCEEDED",
                      String.format(Locale.US, "%s (#%d) active for %d min at %.0f W (limit %d min)",
                          label, space, runMin, curW, maxMin),
                      rCoolMin * 60_000L);
                }
              } else {
                circuitActiveSinceMs.remove(tKey);
                if (Boolean.TRUE.equals(circuitTimerTripped.remove(tKey))) {
                  lastAlertSentMs.remove(accountId + ":CIRCUIT_TIMER_EXCEEDED:" + label);
                  if (notifyOff) {
                    recordAndDispatch(db, cfg, accountId, "INFO", "CIRCUIT_TIMER_CLEARED",
                        String.format(Locale.US, "%s (#%d) turned OFF (%.0f W)", label, space, curW), 0L);
                  }
                }
              }
            }
          }
        }
      }
    } catch (Exception ignored) {}
  }
  private static String recordAndDispatch(MongoDatabase db, Document cfg, int accountId,
                                        String severity, String type, String message, long cooldownMs) {
    String site = System.getenv("SITE_NAME");
    if (site == null || site.trim().isEmpty()) site = System.getenv("HOSTNAME");
    String tag = (site != null && !site.trim().isEmpty()) ? "[" + site.trim() + "] " : "";
    String fullMsg = tag + message;
    long now = System.currentTimeMillis();
    String rateKey = accountId + ":" + type + ":" + message.split("\\(")[0].trim();
    Long prev = lastAlertSentMs.get(rateKey);
    if (cooldownMs > 0 && prev != null && (now - prev) < cooldownMs) return null;
    lastAlertSentMs.put(rateKey, now);

    String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(now));
    Document entry = new Document("account_id", accountId)
        .append("ts", now)
        .append("time", ts)
        .append("severity", severity)
        .append("type", type)
        .append("message", fullMsg);
    db.getCollection("alert_history").insertOne(entry);

    String ntfyUrl = objStr(cfg.get("ntfyUrl")).trim();
    if (!ntfyUrl.isEmpty()) {
      String prio = "CRITICAL".equals(severity) ? "urgent" : ("WARNING".equals(severity) ? "high" : "default");
      String tags = "CRITICAL".equals(severity) ? "rotating_light" : ("WARNING".equals(severity) ? "warning" : "white_check_mark");
      String err = sendHttpPost(ntfyUrl, "text/plain", tag + "Lantern: " + type, prio, tags, fullMsg); if (err != null) return err;
    }

    String webhookUrl = objStr(cfg.get("webhookUrl")).trim();
    if (!webhookUrl.isEmpty()) {
      String json = "{\"severity\":\"" + esc(severity) + "\",\"type\":\"" + esc(type) +
          "\",\"time\":\"" + esc(ts) + "\",\"message\":\"" + esc(fullMsg) + "\"}";
      return sendHttpPost(webhookUrl, "application/json", null, null, null, json);
    }
    return null;
  }

  private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NORMAL).build();

  private static String sendHttpPost(String targetUrl, String contentType, String title, String priority, String tags, String body) {
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(targetUrl))
          .timeout(Duration.ofSeconds(8))
          .header("User-Agent", "LANtern-PowerMonitor/1.3")
          .header("Content-Type", contentType);
      if (title != null) b.header("Title", title);
      if (priority != null) b.header("Priority", priority);
      if (tags != null) b.header("Tags", tags);
      HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
      HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() >= 300) {
        String err = "HTTP " + resp.statusCode() + ": " + resp.body();
        System.err.println("[LANtern Push] Failed -> " + err);
        return err;
      }
      return null;
    } catch (Exception e) {
      System.err.println("[LANtern Push] Error -> " + e);
      return e.toString();
    }
  }

  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
    String ac = req.getHeader("auth_code");
    if (ac == null || ac.trim().isEmpty()) {
      try {
        Document acc = getDb().getCollection("account").find().sort(new Document("_id", 1)).first();
        if (acc != null && acc.get("_id") != null) {
          serveGet(Integer.parseInt(String.valueOf(acc.get("_id"))), req, resp);
          return;
        }
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.getWriter().write("{\"noAccount\":true}");
        return;
      } catch (Exception ignored) {}
    }
    super.doGet(req, resp);
  }

  @Override
  protected void get(AuthCode authCode, HttpServletRequest req, HttpServletResponse resp) {
    serveGet(authCode.getAccountId(), req, resp);
  }

  private void serveGet(int accountId, HttpServletRequest req, HttpServletResponse resp) {
    try {
      MongoDatabase db = getDb();
      if ("timeline".equals(req.getParameter("action"))) { serveTimeline(db, accountId, req, resp); return; }

      BreakerConfig bCfg = Globals.dao.getConfig(accountId);
      String panelName = "Main Panel";
      int panelSpaces = 30;
      if (bCfg != null && bCfg.getPanels() != null && !bCfg.getPanels().isEmpty()) {
        BreakerPanel p = bCfg.getPanels().get(0);
        if (p.getName() != null && !p.getName().isEmpty()) panelName = p.getName();
        if (p.getSpaces() > 0) panelSpaces = p.getSpaces();
      }

      Map<Integer, Double> powerBySpace = new HashMap<>();
      double latestVoltage = 0.0;
      long latestReadTime = 0L;
      for (Document pDoc : db.getCollection("breaker_power").find(new Document("account_id", accountId))) {
        int space = numInt(pDoc.get("space"), 0);
        double w = numDbl(pDoc.get("power"), 0.0);
        long rt = numLong(pDoc.get("read_time"), 0L);
        double v = numDbl(pDoc.get("voltage"), 0.0);
        powerBySpace.put(space, w);
        if (rt > latestReadTime) latestReadTime = rt;
        if (v > 0 && rt >= latestReadTime) latestVoltage = v;
      }

                  Map<String, Double> dayKwhByGroup = new HashMap<>();
      Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("America/New_York"));
      cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0);
      long startOfDay = cal.getTimeInMillis();
      for (Document eDoc : db.getCollection("energy_total").find(new Document("account_id", accountId).append("view_mode", "DAY").append("start", new Document("$gte", startOfDay)))) {
        collectEnergyGroups(eDoc, dayKwhByGroup);
      }

      List<Map<String, Object>> breakers = new ArrayList<>();
      double totalWatts = 0.0;
      double totalDayKwh = 0.0;

      if (bCfg != null && bCfg.getAllBreakerGroups() != null) {
        for (BreakerGroup g : bCfg.getAllBreakerGroups()) {
          String gName = (g.getName() != null && !g.getName().isEmpty()) ? g.getName() : "General";
          if (g.getBreakers() == null) continue;
          for (Breaker b : g.getBreakers()) {
            int space = b.getSpace();
            String typeName = b.getType() != null ? b.getType().name() : "SINGLE_POLE";
            boolean isBottom = "DOUBLE_POLE_BOTTOM".equals(typeName);
            double w = powerBySpace.getOrDefault(space, 0.0);
            double gKwh = g.getId() != null && dayKwhByGroup.containsKey(g.getId()) ? dayKwhByGroup.get(g.getId()) : dayKwhByGroup.getOrDefault("name:" + gName, 0.0); int activeCnt = 0; for (Breaker xb : g.getBreakers()) { if (xb.getType() == null || !"DOUBLE_POLE_BOTTOM".equals(xb.getType().name())) activeCnt++; } double kwh = !isBottom ? gKwh : 0.0;

            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("panel", b.getPanel() > 0 ? b.getPanel() : 1);
            bm.put("space", space);
            bm.put("hub", b.getHub());
            bm.put("port", b.getPort());
            bm.put("name", b.getName() != null ? b.getName() : ("Breaker " + space));
            bm.put("amps", b.getSizeAmps() > 0 ? b.getSizeAmps() : 20);
            bm.put("group", gName);
            bm.put("type", typeName);
            bm.put("doublePower", b.isDoublePower());
            bm.put("isBottom", isBottom);
            bm.put("watts", w);
            bm.put("dayKwh", kwh);
            breakers.add(bm);

            if (!isBottom) {
              totalWatts += w;
              totalDayKwh += kwh;
            }
          }
        }
      }
      breakers.sort(Comparator.comparingInt(m -> ((Number) m.get("space")).intValue()));

      Document alertDoc = getOrCreateAlertConfig(db, accountId);
      Map<String, Object> alertCfgMap = new LinkedHashMap<>();
      alertCfgMap.put("enabled", Boolean.TRUE.equals(alertDoc.getOrDefault("enabled", true)));
      alertCfgMap.put("comTimeoutSec", numInt(alertDoc.get("comTimeoutSec"), 120));
      alertCfgMap.put("minVoltage", numDbl(alertDoc.get("minVoltage"), 108.0));
      alertCfgMap.put("minGridWatts", numDbl(alertDoc.get("minGridWatts"), 0.0));
      alertCfgMap.put("cooldownMin", numInt(alertDoc.get("cooldownMin"), 15));
      alertCfgMap.put("ntfyUrl", objStr(alertDoc.get("ntfyUrl")));
      alertCfgMap.put("webhookUrl", objStr(alertDoc.get("webhookUrl")));

      List<Map<String, Object>> timersList = new ArrayList<>();
      Object rawT = alertDoc.get("circuitTimers");
      if (rawT instanceof List) {
        for (Object item : (List<?>) rawT) {
          if (item instanceof Document) {
            Document td = (Document) item;
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("id", objStr(td.get("id")));
            tm.put("enabled", Boolean.TRUE.equals(td.getOrDefault("enabled", true)));
            tm.put("space", numInt(td.get("space"), 1));
            tm.put("label", objStr(td.get("label")));
            tm.put("minWatts", numDbl(td.get("minWatts"), 50.0));
            tm.put("maxMinutes", numInt(td.get("maxMinutes"), 30));
            tm.put("cooldownMin", numInt(td.get("cooldownMin"), 15));
            tm.put("notifyOff", Boolean.TRUE.equals(td.get("notifyOff")));
            timersList.add(tm);
          }
        }
      }
      alertCfgMap.put("circuitTimers", timersList);

      Map<String, Object> alertState = new LinkedHashMap<>();
      alertState.put("comLost", Boolean.TRUE.equals(activeAlertFlags.get(accountId + ":COM")));
      alertState.put("voltLow", Boolean.TRUE.equals(activeAlertFlags.get(accountId + ":VOLT")));
      alertState.put("pwrLow", Boolean.TRUE.equals(activeAlertFlags.get(accountId + ":PWR")));
      List<String> trippedTimers = new ArrayList<>();
      for (Map.Entry<String, Boolean> en : circuitTimerTripped.entrySet()) {
        if (en.getKey().startsWith(accountId + ":TMR:") && Boolean.TRUE.equals(en.getValue())) {
          trippedTimers.add(en.getKey().substring((accountId + ":TMR:").length()));
        }
      }
      alertState.put("trippedTimers", trippedTimers);

      List<Map<String, Object>> historyList = new ArrayList<>();
      for (Document h : db.getCollection("alert_history")
          .find(new Document("account_id", accountId))
          .sort(new Document("ts", -1))
          .limit(30)) {
        Map<String, Object> hm = new LinkedHashMap<>();
        hm.put("severity", objStr(h.get("severity")));
        hm.put("type", objStr(h.get("type")));
        hm.put("time", objStr(h.get("time")));
        hm.put("message", objStr(h.get("message")));
        historyList.add(hm);
      }

      long ageSec = latestReadTime > 0 ? Math.max(0L, (System.currentTimeMillis() - latestReadTime) / 1000L) : -1L;
      String rawAuthHeader = req.getHeader("auth_code");

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("accountId", accountId); Document accDoc = db.getCollection("account").find(new Document("_id", String.valueOf(accountId))).first(); if (accDoc == null) accDoc = db.getCollection("account").find(new Document("_id", accountId)).first(); out.put("email", accDoc != null ? objStr(accDoc.get("username")) : "");
      out.put("authCode", rawAuthHeader != null ? rawAuthHeader : "");
      out.put("panelName", panelName);
      out.put("panelSpaces", panelSpaces);
      out.put("totalWatts", totalWatts);
      out.put("voltage", latestVoltage);
      out.put("totalDayKwh", totalDayKwh);
      out.put("ageSec", ageSec);
      List<Map<String, Object>> hubsOut = new ArrayList<>();
      if (bCfg != null && bCfg.getBreakerHubs() != null) {
        for (BreakerHub bh : bCfg.getBreakerHubs()) {
          Map<String, Object> hm = new LinkedHashMap<>();
          hm.put("hub", bh.getHub());
          hm.put("voltageCalibrationFactor", bh.getVoltageCalibrationFactor());
          hm.put("portCalibrationFactor", bh.getPortCalibrationFactor());
          hm.put("phaseCnt", bh.getPhaseCnt());
          hm.put("frequency", bh.getFrequency());
          hubsOut.add(hm);
        }
      }
      out.put("hubs", hubsOut);
      out.put("breakers", breakers);
      out.put("alertConfig", alertCfgMap);
      out.put("alertState", alertState);
      out.put("alertHistory", historyList);

      resp.setContentType("application/json");
      resp.setCharacterEncoding("UTF-8");
      resp.getWriter().write(new Document(out).toJson());
    } catch (Exception e) {
      e.printStackTrace();
      resp.setStatus(500);
      try {
        resp.setContentType("application/json");
        resp.getWriter().write(new Document("error", e.getMessage() != null ? e.getMessage() : e.toString()).toJson());
      } catch (Exception ignored) {}
    }
  }
  @Override
  protected void post(AuthCode authCode, HttpServletRequest req, HttpServletResponse resp) {
    resp.setContentType("application/json");
    resp.setCharacterEncoding("UTF-8");
    try {
      int accountId = authCode.getAccountId();
      MongoDatabase db = getDb();
      Document body = Document.parse(readBody(req));
      String action = objStr(body.get("action"));
      String id = String.valueOf(accountId);

      if ("import_cloud".equals(action)) {
        String email = objStr(body.get("email")).trim();
        String pass = objStr(body.get("password"));
        if (email.isEmpty() || pass.isEmpty()) {
          resp.setStatus(400);
          resp.getWriter().write("{\"error\":\"Cloud email and password are required\"}");
          return;
        }
        String basic = Base64.getEncoder().encodeToString((email + ":" + pass).getBytes(StandardCharsets.UTF_8));
        HttpURLConnection authConn = (HttpURLConnection) new URL("https://lanternpowermonitor.com" + "/currentmonitor/auth").openConnection();
        authConn.setConnectTimeout(10000);
        authConn.setReadTimeout(15000);
        authConn.setRequestProperty("Authorization", "Basic " + basic);
        if (authConn.getResponseCode() != 200) {
          resp.setStatus(400);
          resp.getWriter().write("{\"error\":\"Cloud sign-in failed (HTTP " + authConn.getResponseCode() + ")\"}");
          return;
        }
        String authJson = new String(authConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Document authDoc = Document.parse(authJson);
        String cloudCode = objStr(authDoc.get("auth_code"));
        if (cloudCode.isEmpty()) {
          resp.setStatus(400);
          resp.getWriter().write("{\"error\":\"No auth_code returned from cloud\"}");
          return;
        }
        HttpURLConnection cfgConn = (HttpURLConnection) new URL("https://lanternpowermonitor.com" + "/currentmonitor/config").openConnection();
        cfgConn.setConnectTimeout(10000);
        cfgConn.setReadTimeout(15000);
        cfgConn.setRequestProperty("auth_code", cloudCode);
        if (cfgConn.getResponseCode() != 200) {
          resp.setStatus(400);
          resp.getWriter().write("{\"error\":\"Cloud config fetch failed (HTTP " + cfgConn.getResponseCode() + ")\"}");
          return;
        }
        String cfgJson = new String(cfgConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        BreakerConfig cloudCfg = DaoSerializer.parse(cfgJson, BreakerConfig.class);
        if (cloudCfg == null) {
          resp.setStatus(400);
          resp.getWriter().write("{\"error\":\"Failed to parse cloud BreakerConfig\"}");
          return;
        }
        BreakerConfig existing = Globals.dao.getConfig(accountId);
        int nextVer = (existing != null ? existing.getVersion() : 0) + 1;
        cloudCfg.setAccountId(accountId);
        cloudCfg.setVersion(nextVer);
        if (cloudCfg.getMeters() != null) { for (Meter m : cloudCfg.getMeters()) m.setAccountId(accountId); }
        if (cloudCfg.getPanels() != null) { for (BreakerPanel p : cloudCfg.getPanels()) p.setAccountId(accountId); }
        if (cloudCfg.getBreakerGroups() != null) { for (BreakerGroup g : cloudCfg.getBreakerGroups()) g.setAccountId(accountId); }
        Globals.dao.putConfig(cloudCfg);
        Globals.dao.putHubCommand(new HubCommand(accountId, HubConfigCharacteristic.ReloadConfig, null));
        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      if ("save_watchdog".equals(action)) {
        Document existing = getOrCreateAlertConfig(db, accountId);
        existing.put("enabled", true);
        existing.put("comTimeoutSec", numInt(body.get("comTimeoutSec"), 120));
        existing.put("minVoltage", numDbl(body.get("minVoltage"), 108.0));
        existing.put("minGridWatts", numDbl(body.get("minGridWatts"), 0.0));
        existing.put("cooldownMin", Math.max(1, numInt(body.get("cooldownMin"), 15)));
        String newNtfy = objStr(body.get("ntfyUrl")).trim(); if (!newNtfy.isEmpty() || Boolean.TRUE.equals(body.get("clearNtfy"))) existing.put("ntfyUrl", newNtfy);
        existing.put("webhookUrl", objStr(body.get("webhookUrl")).trim());
        db.getCollection("alert_config").replaceOne(new Document("_id", id), existing, new ReplaceOptions().upsert(true));
        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      if ("save_timers".equals(action)) {
        Document existing = getOrCreateAlertConfig(db, accountId);
        List<Document> timers = new ArrayList<>();
        Object rawTimers = body.get("circuitTimers");
        if (rawTimers instanceof List) {
          for (Object item : (List<?>) rawTimers) {
            if (item instanceof Document) {
              Document td = (Document) item;
              String tid = objStr(td.get("id")).trim();
              if (tid.isEmpty()) tid = UUID.randomUUID().toString().substring(0, 8);
              timers.add(new Document("id", tid)
                  .append("enabled", Boolean.TRUE.equals(td.getOrDefault("enabled", true)))
                  .append("space", numInt(td.get("space"), 1))
                  .append("label", objStr(td.get("label")).trim())
                  .append("minWatts", numDbl(td.get("minWatts"), 50.0))
                  .append("maxMinutes", Math.max(1, numInt(td.get("maxMinutes"), 30)))
                  .append("cooldownMin", Math.max(1, numInt(td.get("cooldownMin"), 15)))
                  .append("notifyOff", Boolean.TRUE.equals(td.get("notifyOff"))));
            }
          }
        }
        existing.put("circuitTimers", timers);
        db.getCollection("alert_config").replaceOne(new Document("_id", id), existing, new ReplaceOptions().upsert(true));
        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      if ("test_alert".equals(action)) {
      Document cfg = new Document(getOrCreateAlertConfig(db, accountId));
      String reqNtfy = objStr(body.get("ntfyUrl")).trim();
      String reqHook = objStr(body.get("webhookUrl")).trim();
      if (!reqNtfy.isEmpty()) cfg.put("ntfyUrl", reqNtfy);
      if (!reqHook.isEmpty()) cfg.put("webhookUrl", reqHook);
        String pushErr = recordAndDispatch(db, cfg, accountId, "INFO", "TEST_ALERT",
            "Test push notification from Lantern Panel Manager", 0L);
        if (pushErr != null) { resp.setStatus(502); resp.getWriter().write("{\"ok\":false,\"error\":\"" + esc(pushErr) + "\"}"); return; }
        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      if ("clear_alerts".equals(action)) {
        db.getCollection("alert_history").deleteMany(new Document("account_id", accountId));
        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      if ("save_panel".equals(action)) {
        String panelName = objStr(body.get("panelName")).trim();
        if (panelName.isEmpty()) panelName = "Main Panel";
        int panelSpaces = Math.max(2, Math.min(60, numInt(body.get("panelSpaces"), 30)));

        BreakerConfig existing = Globals.dao.getConfig(accountId);
        BreakerConfig cfg = (existing != null) ? existing : new BreakerConfig();
        cfg.setAccountId(accountId);

        if (cfg.getMeters() == null || cfg.getMeters().isEmpty()) {
          cfg.setMeters(Collections.singletonList(new Meter(accountId, 0, "Main Meter")));
        }

        BreakerPanel panel = new BreakerPanel();
        panel.setAccountId(accountId);
        panel.setIndex(1);
        panel.setName(panelName);
        panel.setSpaces(panelSpaces);
        panel.setMeter(0);
        cfg.setPanels(Collections.singletonList(panel));

        Map<String, List<Breaker>> grouped = new LinkedHashMap<>();
        int maxHub = 0;
        Object rawBreakers = body.get("breakers");
        if (rawBreakers instanceof List) {
          for (Object item : (List<?>) rawBreakers) {
            if (!(item instanceof Document)) continue;
            Document bd = (Document) item;
            String name = objStr(bd.get("name")).trim();
            if (name.isEmpty()) continue;
            int space = numInt(bd.get("space"), 1);
            int amps = Math.max(5, numInt(bd.get("amps"), 20));
            int hub = Math.max(0, numInt(bd.get("hub"), 0));
            int port = Math.max(0, numInt(bd.get("port"), 0));
            if (hub > maxHub) maxHub = hub;
            String groupName = objStr(bd.get("group")).trim();
            if (groupName.isEmpty()) groupName = "General";
            String typeStr = objStr(bd.get("type")).trim();
            if ("DOUBLE_POLE_BOTTOM".equals(typeStr)) continue;

            Breaker b = new Breaker();
            b.setPanel(1);
            b.setMeter(0);
            b.setSpace(space);
            b.setName(name);
            b.setSizeAmps(amps);
            b.setHub(hub);
            b.setPort(port);
            b.setPolarity(BreakerPolarity.NORMAL);

            if ("DOUBLE_POLE_TOP_ONE_CT".equals(typeStr) || "DOUBLE_POLE_TOP".equals(typeStr)) {
              b.setType(BreakerType.DOUBLE_POLE_TOP_ONE_CT);
              b.setDoublePower(true);
              grouped.computeIfAbsent(groupName, k -> new ArrayList<>()).add(b);

              if (space + 2 <= panelSpaces) {
                Breaker bot = new Breaker();
                bot.setPanel(1);
                bot.setMeter(0);
                bot.setSpace(space + 2);
                bot.setName(name);
                bot.setSizeAmps(amps);
                bot.setHub(0);
                bot.setPort(0);
                bot.setPolarity(BreakerPolarity.NORMAL);
                bot.setType(BreakerType.DOUBLE_POLE_BOTTOM);
                grouped.computeIfAbsent(groupName, k -> new ArrayList<>()).add(bot);
              }
            } else {
              b.setType(BreakerType.SINGLE_POLE);
              b.setDoublePower(false);
              grouped.computeIfAbsent(groupName, k -> new ArrayList<>()).add(b);
            }
          }
        }

        Map<Integer, BreakerHub> existingHubs = new LinkedHashMap<>();
        if (cfg.getBreakerHubs() != null) {
          for (BreakerHub eh : cfg.getBreakerHubs()) existingHubs.put(eh.getHub(), eh);
        }
        Object rawHubs = body.get("hubs");
        if (rawHubs instanceof List) {
          for (Object hItem : (List<?>) rawHubs) {
            if (!(hItem instanceof Document)) continue;
            Document hd = (Document) hItem;
            int hId = numInt(hd.get("hub"), 0);
            BreakerHub bh = existingHubs.getOrDefault(hId, new BreakerHub());
            bh.setHub(hId);
            bh.setVoltageCalibrationFactor(numDbl(hd.get("voltageCalibrationFactor"), bh.getVoltageCalibrationFactor() > 0 ? bh.getVoltageCalibrationFactor() : 1.0));
            bh.setPortCalibrationFactor(numDbl(hd.get("portCalibrationFactor"), bh.getPortCalibrationFactor() > 0 ? bh.getPortCalibrationFactor() : 1.0));
            bh.setPhaseCnt(Math.max(1, Math.min(3, numInt(hd.get("phaseCnt"), bh.getPhaseCnt() > 0 ? bh.getPhaseCnt() : 1))));
            if (bh.getFrequency() <= 0) bh.setFrequency(60);
            existingHubs.put(hId, bh);
          }
        }
        if (rawHubs instanceof List) {
          Set<Integer> keepIds = new HashSet<>();
          for (Object hItem : (List<?>) rawHubs) {
            if (hItem instanceof Document) keepIds.add(numInt(((Document) hItem).get("hub"), 0));
          }
          existingHubs.keySet().retainAll(keepIds);
        }
        if (existingHubs.isEmpty()) {
          BreakerHub bh = new BreakerHub();
          bh.setHub(maxHub);
          bh.setVoltageCalibrationFactor(1.0);
          bh.setPortCalibrationFactor(1.0);
          bh.setPhaseCnt(2);
          bh.setFrequency(60);
          existingHubs.put(maxHub, bh);
        }
        cfg.setBreakerHubs(new ArrayList<>(existingHubs.values()));

        List<BreakerGroup> groups = new ArrayList<>();
        int gIdx = 1;
        for (Map.Entry<String, List<Breaker>> en : grouped.entrySet()) {
          BreakerGroup bg = new BreakerGroup();
          bg.setId(String.valueOf(gIdx++));
          bg.setAccountId(accountId);
          bg.setName(en.getKey());
          bg.setBreakers(en.getValue()); if (bg.getSubGroups() == null) bg.setSubGroups(new ArrayList<>()); if (bg.getSubGroups() == null) bg.setSubGroups(new ArrayList<>());
          groups.add(bg);
        }
        cfg.setBreakerGroups(groups);
        cfg.setVersion(cfg.getVersion() + 1);
        if (cfg.getBillingPlans() == null) cfg.setBillingPlans(new ArrayList<>()); if (cfg.getBillingRates() == null) cfg.setBillingRates(new ArrayList<>()); if (cfg.getBillingPlans() == null) cfg.setBillingPlans(new ArrayList<>()); if (cfg.getBillingRates() == null) cfg.setBillingRates(new ArrayList<>()); Globals.dao.putConfig(cfg);
        Globals.dao.putHubCommand(new HubCommand(accountId, HubConfigCharacteristic.ReloadConfig, null));

        resp.getWriter().write("{\"ok\":true}");
        return;
      }

      resp.setStatus(400);
      resp.getWriter().write("{\"error\":\"Unknown action\"}");
    } catch (Exception e) {
      e.printStackTrace();
      resp.setStatus(500);
      try {
        resp.getWriter().write(new Document("error", e.getMessage() != null ? e.getMessage() : e.toString()).toJson());
      } catch (Exception ignored) {}
    }
  }
  private void serveTimeline(MongoDatabase db, int accountId, HttpServletRequest req, HttpServletResponse resp) throws IOException {
    TimeZone tz = TimeZone.getTimeZone("America/New_York");
    String mode = objStr(req.getParameter("mode")).toLowerCase();
    if (!"month".equals(mode) && !"year".equals(mode)) mode = "day";
    Calendar nowCal = Calendar.getInstance(tz);
    int year = nowCal.get(Calendar.YEAR), month = nowCal.get(Calendar.MONTH) + 1, day = nowCal.get(Calendar.DAY_OF_MONTH);
    try {
      String[] p = objStr(req.getParameter("date")).trim().split("-");
      if (p.length >= 1 && p[0].length() == 4) year = Integer.parseInt(p[0]);
      if (p.length >= 2) month = Math.max(1, Math.min(12, Integer.parseInt(p[1])));
      if (p.length >= 3) day = Math.max(1, Math.min(31, Integer.parseInt(p[2])));
    } catch (Exception ignored) {}
    Calendar sCal = Calendar.getInstance(tz); sCal.clear(); sCal.setTimeZone(tz);
    Calendar eCal = (Calendar) sCal.clone();
    int bCnt; long bMs; String[] labels;
    if ("year".equals(mode)) {
      sCal.set(year, Calendar.JANUARY, 1, 0, 0, 0); eCal.set(year + 1, Calendar.JANUARY, 1, 0, 0, 0);
      bCnt = 12; bMs = 0L; labels = new String[]{"Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec"};
    } else if ("month".equals(mode)) {
      sCal.set(year, month - 1, 1, 0, 0, 0); eCal = (Calendar) sCal.clone(); eCal.add(Calendar.MONTH, 1);
      bCnt = sCal.getActualMaximum(Calendar.DAY_OF_MONTH); bMs = 86400000L; labels = new String[bCnt];
      for (int i = 0; i < bCnt; i++) labels[i] = String.valueOf(i + 1);
    } else {
      sCal.set(year, month - 1, day, 0, 0, 0); eCal = (Calendar) sCal.clone(); eCal.add(Calendar.DAY_OF_MONTH, 1);
      bCnt = 96; bMs = 900000L; labels = new String[bCnt];
      for (int i = 0; i < bCnt; i++) labels[i] = String.format("%02d:%02d", (i * 15) / 60, (i * 15) % 60);
    }
    long sMs = sCal.getTimeInMillis(), eMs = eCal.getTimeInMillis();
    BreakerConfig bCfg = Globals.dao.getConfig(accountId);
    String panelName = (bCfg != null && bCfg.getPanels() != null && !bCfg.getPanels().isEmpty() && bCfg.getPanels().get(0).getName() != null) ? bCfg.getPanels().get(0).getName() : "Main Panel";
    Map<String, Integer> spIdx = new HashMap<>(); List<Map<String, Object>> meta = new ArrayList<>(); List<Boolean> dblPwr = new ArrayList<>();
    if (bCfg != null && bCfg.getAllBreakerGroups() != null) {
      List<Breaker> act = new ArrayList<>(); Map<Integer, String> spGrp = new HashMap<>();
      for (BreakerGroup g : bCfg.getAllBreakerGroups()) {
        String gn = (g.getName() != null && !g.getName().isEmpty()) ? g.getName() : "General";
        if (g.getBreakers() != null) for (Breaker b : g.getBreakers()) {
          if (b.getPort() <= 0) continue;
          if (b.getType() != null && "DOUBLE_POLE_BOTTOM".equals(b.getType().name())) continue;
          act.add(b); spGrp.put(b.getSpace(), gn);
        }
      }
      act.sort(Comparator.comparingInt(Breaker::getPort));
      for (Breaker b : act) {
        int pnl = b.getPanel() > 0 ? b.getPanel() : 1, spc = b.getSpace(), idx = meta.size();
        spIdx.put(pnl + ":" + spc, idx); spIdx.putIfAbsent("0:" + spc, idx); dblPwr.add(b.isDoublePower());
        Map<String, Object> cm = new LinkedHashMap<>();
        cm.put("port", b.getPort()); cm.put("panel", pnl); cm.put("space", spc); cm.put("name", b.getName() != null ? b.getName() : ("Breaker " + spc));
        cm.put("group", spGrp.getOrDefault(spc, "General")); cm.put("amps", b.getSizeAmps() > 0 ? b.getSizeAmps() : 20);
        meta.add(cm);
      }
    }
    int nC = meta.size(); double[][] wSum = new double[nC][bCnt], kwhSum = new double[nC][bCnt]; int[][] sCnt = new int[nC][bCnt];
    double[] peakW = new double[nC]; int[] actMins = new int[nC], cycles = new int[nC]; boolean[] prevOn = new boolean[nC];
    Calendar iCal = Calendar.getInstance(tz);
    Document q = new Document("account_id", accountId).append("minute", new Document("$gte", sMs / 60000L).append("$lt", eMs / 60000L));
    for (Document doc : db.getCollection("hub_power_minute").find(q).sort(new Document("minute", 1))) {
      long ts = numLong(doc.get("minute"), 0L) * 60000L; int bIdx;
      if ("year".equals(mode)) { iCal.setTimeInMillis(ts); bIdx = iCal.get(Calendar.MONTH); }
      else if ("month".equals(mode)) { iCal.setTimeInMillis(ts); bIdx = iCal.get(Calendar.DAY_OF_MONTH) - 1; }
      else { bIdx = (int) ((ts - sMs) / bMs); }
      if (bIdx < 0 || bIdx >= bCnt || !(doc.get("breakers") instanceof List)) continue;
      for (Object item : (List<?>) doc.get("breakers")) {
        if (!(item instanceof Document)) continue;
        Document bd = (Document) item;
        Integer cIdx = spIdx.get(numInt(bd.get("panel"), 1) + ":" + numInt(bd.get("space"), 0));
        if (cIdx == null) cIdx = spIdx.get("0:" + numInt(bd.get("space"), 0));
        if (cIdx == null) continue;
        Object bin = bd.get("readings");
        byte[] bytes = (bin instanceof Binary) ? ((Binary) bin).getData() : (bin instanceof byte[] ? (byte[]) bin : null);
        if (bytes == null || bytes.length < 4) continue;
        ByteBuffer bb = ByteBuffer.wrap(bytes); double minSum = 0.0, mult = dblPwr.get(cIdx) ? 2.0 : 1.0; int valid = 0, fl = bytes.length / 4;
        for (int f = 0; f < fl; f++) { float v = bb.getFloat(); if (!Float.isNaN(v) && !Float.isInfinite(v)) { minSum += Math.max(0.0, v * mult); valid++; } }
        if (valid > 0) {
          double avgW = minSum / valid; wSum[cIdx][bIdx] += avgW; sCnt[cIdx][bIdx] += 1; kwhSum[cIdx][bIdx] += (avgW / 60000.0);
          if (avgW > peakW[cIdx]) peakW[cIdx] = avgW;
          boolean isOn = avgW >= 25.0; if (isOn) { actMins[cIdx] += 1; if (!prevOn[cIdx]) cycles[cIdx] += 1; } prevOn[cIdx] = isOn;
        }
      }
    }
    int minY = nowCal.get(Calendar.YEAR), maxY = minY;
    Document firstMin = db.getCollection("hub_power_minute").find(new Document("account_id", accountId)).sort(new Document("minute", 1)).first();
    if (firstMin != null) { iCal.setTimeInMillis(numLong(firstMin.get("minute"), 0L) * 60000L); minY = Math.min(minY, iCal.get(Calendar.YEAR)); }
    List<Map<String, Object>> series = new ArrayList<>(); double grandKwh = 0.0;
    for (int c = 0; c < nC; c++) {
      List<Double> avgW = new ArrayList<>(bCnt), bKwh = new ArrayList<>(bCnt); double cKwh = 0.0;
      for (int b = 0; b < bCnt; b++) {
        avgW.add(sCnt[c][b] > 0 ? Math.round((wSum[c][b] / sCnt[c][b]) * 10.0) / 10.0 : 0.0);
        bKwh.add(Math.round(kwhSum[c][b] * 1000.0) / 1000.0); cKwh += kwhSum[c][b];
      }
      grandKwh += cKwh; Map<String, Object> sm = new LinkedHashMap<>(meta.get(c));
      sm.put("avgWatts", avgW); sm.put("kwh", bKwh); sm.put("totalKwh", Math.round(cKwh * 100.0) / 100.0);
      sm.put("peakWatts", Math.round(peakW[c] * 10.0) / 10.0); sm.put("activeMinutes", actMins[c]); sm.put("cycles", cycles[c]);
      series.add(sm);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("panelName", panelName); out.put("mode", mode); out.put("date", String.format("%04d-%02d-%02d", year, month, day));
    out.put("year", year); out.put("month", month); out.put("day", day); out.put("minYear", minY); out.put("maxYear", maxY);
    out.put("labels", Arrays.asList(labels)); out.put("totalKwh", Math.round(grandKwh * 100.0) / 100.0); out.put("circuits", series);
    resp.setContentType("application/json"); resp.setCharacterEncoding("UTF-8"); resp.getWriter().write(new Document(out).toJson());
  }


  private static String readBody(HttpServletRequest req) throws IOException {
    StringBuilder sb = new StringBuilder();
    try (BufferedReader br = req.getReader()) {
      String line;
      while ((line = br.readLine()) != null) sb.append(line);
    }
    return sb.toString();
  }

  private static void collectEnergyGroups(Document doc, Map<String, Double> out) {
    if (doc == null) return;
    String gid = objStr(doc.get("group_id")).trim();
    double joules = numDbl(doc.get("joules"), 0.0);
    if (!gid.isEmpty()) out.put(gid, Math.max(out.getOrDefault(gid, 0.0), joules / 3600000.0));
    Object subs = doc.get("sub_groups");
    if (subs instanceof List) { for (Object s : (List<?>) subs) { if (s instanceof Document) collectEnergyGroups((Document) s, out); } }
  }

  private static String objStr(Object o) { return o == null ? "" : String.valueOf(o); }
  private static int numInt(Object o, int d) { if (o instanceof Number) return ((Number) o).intValue(); if (o != null) { try { return Integer.parseInt(o.toString().trim()); } catch (Exception ignored) {} } return d; }
  private static long numLong(Object o, long d) { if (o instanceof Number) return ((Number) o).longValue(); if (o != null) { try { return Long.parseLong(o.toString().trim()); } catch (Exception ignored) {} } return d; }
  private static double numDbl(Object o, double d) { if (o instanceof Number) return ((Number) o).doubleValue(); if (o != null) { try { return Double.parseDouble(o.toString().trim()); } catch (Exception ignored) {} } return d; }
  private static String esc(String s) { return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\""); }
}
