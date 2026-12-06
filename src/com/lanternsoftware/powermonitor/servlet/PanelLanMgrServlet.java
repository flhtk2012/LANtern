package com.lanternsoftware.powermonitor.servlet;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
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

@WebServlet("/panel_lan_data")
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
      if (scheduler != null) {
        scheduler.shutdownNow();
      }
    }
    super.destroy();
  }

  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
    if ("register".equals(req.getParameter("action"))) {
      handleRegister(req, resp);
      return;
    }
    super.doPost(req, resp);
  }

  private void handleRegister(HttpServletRequest req, HttpServletResponse resp) throws IOException {
    resp.setContentType("application/json");
    resp.setCharacterEncoding("UTF-8");
    try {
      Document body = Document.parse(readBody(req));
      String email = objStr(body.get("email")).trim().toLowerCase();
      String password = objStr(body.get("password"));
      if (email.isEmpty() || password.length() < 4) {
        resp.setStatus(400);
        resp.getWriter().write("{\"error\":\"Valid email and password (min 4 chars) required\"}");
        return;
      }
      if (Globals.dao.getAccountByUsername(email) != null) {
        resp.setStatus(409);
        resp.getWriter().write("{\"error\":\"Account already exists for this email\"}");
        return;
      }
      Account acct = new Account();
      acct.setUsername(email);
      acct.setPassword(password);
      acct.setTimezone("America/New_York");
      Globals.dao.putAccount(acct);

      String authCode = Globals.dao.authenticateAccount(email, password);
      if (authCode == null || authCode.isEmpty()) {
        resp.setStatus(500);
        resp.getWriter().write("{\"error\":\"Account created but authentication failed\"}");
        return;
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("auth_code", authCode);
      resp.getWriter().write(DaoSerializer.toJson(out));
    } catch (Exception e) {
      resp.setStatus(500);
      resp.getWriter().write("{\"error\":" + DaoSerializer.toJson(e.getMessage() != null ? e.getMessage() : e.toString()) + "}");
    }
  }

  private static Document getOrCreateAlertConfig(MongoDatabase db, int accountId) {
    String id = String.valueOf(accountId);
    Document doc = db.getCollection("alert_config").find(new Document("_id", id)).first();
    if (doc == null) {
      doc = db.getCollection("alert_config").find(new Document("_id", "default")).first();
    }
    if (doc == null) {
      doc = new Document("_id", id)
          .append("enabled", true)
          .append("comTimeoutSec", 120)
          .append("minVoltage", 108.0)
          .append("minGridWatts", 0.0)
          .append("cooldownMin", 15)
          .append("ntfyUrl", "")
          .append("webhookUrl", "")
          .append("circuitTimers", new ArrayList<Document>());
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

          // Phase 2: User-defined Circuit Runtime Timer Rules
          Object timersObj = cfg.get("circuitTimers");
          if (timersObj instanceof List) {
            for (Object tObj : (List<?>) timersObj) {
              if (!(tObj instanceof Document)) continue;
              Document td = (Document) tObj;
              if (!Boolean.TRUE.equals(td.getOrDefault("enabled", true))) continue;

              String ruleId = objStr(td.get("id"));
              int space = numInt(td.get("space"), 0);
              String label = objStr(td.get("label")).trim();
