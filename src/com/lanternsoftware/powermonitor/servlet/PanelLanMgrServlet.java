package com.lanternsoftware.powermonitor.servlet;
import java.io.*;
import java.util.*;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import com.lanternsoftware.util.dao.DaoSerializer;
import com.lanternsoftware.util.dao.auth.AuthCode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

@WebServlet("/panel_lan_data")
public class PanelLanMgrServlet extends SecureServiceServlet {
  private static volatile MongoClient sharedClient;

  private MongoDatabase getDb() {
    if (sharedClient == null) {
      synchronized (PanelLanMgrServlet.class) {
        if (sharedClient == null) {
          sharedClient = MongoClients.create("mongodb://lanternadmin:pass@lantern-mongo:27017/?authSource=admin");
        }
      }
    }
    return sharedClient.getDatabase("CURRENT_MONITOR");
  }

  protected void get(AuthCode authCode, HttpServletRequest req, HttpServletResponse resp) {
    try {
      int accountId = authCode.getAccountId();
      MongoDatabase db = getDb();

      Document cfgDoc = db.getCollection("breaker_config").find(new Document("_id", String.valueOf(accountId))).first();
      if (cfgDoc == null) {
        cfgDoc = db.getCollection("breaker_config").find(new Document("_id", accountId)).first();
      }
      if (cfgDoc == null) {
        cfgDoc = db.getCollection("breaker_config").find().first();
      }

      Map<String, Document> powerByKey = new HashMap<>();
      double latestVoltage = 0.0;
      long latestReadTime = 0L;

      for (Document pDoc : db.getCollection("breaker_power").find(new Document("account_id", accountId))) {
        int panel = getInt(pDoc, "panel", 1);
        int space = getInt(pDoc, "space", 0);
        String key = panel + "-" + space;
        long rt = getLong(pDoc, "read_time", 0L);
        Document existing = powerByKey.get(key);
        if (existing == null || rt >= getLong(existing, "read_time", 0L)) {
          powerByKey.put(key, pDoc);
        }
        double v = getDouble(pDoc, "voltage", 0.0);
        if (v > 0 && rt >= latestReadTime) {
          latestVoltage = v;
          latestReadTime = rt;
        }
      }

      if (latestVoltage == 0.0) {
        Document hDoc = db.getCollection("hub_power_minute").find(new Document("account_id", accountId)).sort(new Document("minute", -1)).first();
        if (hDoc != null) {
          latestVoltage = getDouble(hDoc, "voltage", 0.0);
        }
      }

      Map<String, Double> energyByKey = new HashMap<>();
      for (Document eDoc : db.getCollection("energy_total").find(new Document("account_id", accountId))) {
        int panel = getInt(eDoc, "panel", 1);
        int space = getInt(eDoc, "space", 0);
        double kwh = getDouble(eDoc, "watt_hours", 0.0) / 1000.0;
        if (kwh == 0.0) {
          kwh = getDouble(eDoc, "kwh", 0.0);
        }
        String key = panel + "-" + space;
        energyByKey.put(key, energyByKey.getOrDefault(key, 0.0) + kwh);
      }

      List<Map<String, Object>> panels = new ArrayList<>();
      List<Map<String, Object>> flatBreakers = new ArrayList<>();
      List<Map<String, Object>> groups = new ArrayList<>();

      if (cfgDoc != null) {
        Object pList = cfgDoc.get("panels");
        if (pList instanceof List) {
          for (Object pObj : (List<?>) pList) {
            if (pObj instanceof Document) {
              Document pd = (Document) pObj;
              Map<String, Object> pm = new LinkedHashMap<>();
              pm.put("index", getInt(pd, "index", 1));
              pm.put("name", String.valueOf(pd.getOrDefault("name", "Main Panel")));
              pm.put("spaces", getInt(pd, "spaces", 30));
              panels.add(pm);
            }
          }
        }
        Object gList = cfgDoc.get("breaker_groups");
        if (gList instanceof List) {
          for (Object gObj : (List<?>) gList) {
            if (gObj instanceof Document) {
              parseGroup((Document) gObj, "", powerByKey, energyByKey, flatBreakers, groups);
            }
          }
        }
      }

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("account_id", accountId);
      out.put("voltage", latestVoltage);
      out.put("read_time", latestReadTime);
      out.put("panels", panels);
      out.put("breakers", flatBreakers);
      out.put("groups", groups);

      resp.setContentType("application/json");
      resp.setCharacterEncoding("UTF-8");
      resp.getWriter().write(DaoSerializer.toJson(out));
    } catch (Exception e) {
      resp.setStatus(500);
      try {
        resp.setContentType("application/json");
        resp.getWriter().write("{\"error\":" + DaoSerializer.toJson(e.getMessage() != null ? e.getMessage() : e.toString()) + "}");
      } catch (Exception ignored) {}
    }
  }

  private void parseGroup(Document gDoc, String parentPath, Map<String, Document> powerByKey,
                          Map<String, Double> energyByKey, List<Map<String, Object>> flatBreakers,
                          List<Map<String, Object>> groups) {
    String gName = String.valueOf(gDoc.getOrDefault("name", "Group")).trim();
    String fullPath = parentPath.isEmpty() ? gName : (parentPath + " > " + gName);
    double groupWatts = 0.0;
    double groupKwh = 0.0;
    List<Map<String, Object>> groupBreakers = new ArrayList<>();

    Object bList = gDoc.get("breakers");
    if (bList instanceof List) {
      for (Object bObj : (List<?>) bList) {
        if (bObj instanceof Document) {
          Document bd = (Document) bObj;
          int panel = getInt(bd, "panel", 1);
          int space = getInt(bd, "space", 0);
          String key = panel + "-" + space;
          Document pDoc = powerByKey.get(key);
          double watts = (pDoc != null) ? getDouble(pDoc, "power", 0.0) : 0.0;
          double kwh = energyByKey.getOrDefault(key, 0.0);
          String type = String.valueOf(bd.getOrDefault("type", "SINGLE_POLE"));
          int hub = getInt(bd, "hub", 0);
          int port = getInt(bd, "port", 0);
          boolean isCompanionBottom = "DOUBLE_POLE_BOTTOM".equals(type) && hub == 0 && port == 0;

          Map<String, Object> bm = new LinkedHashMap<>();
          bm.put("panel", panel);
          bm.put("space", space);
          bm.put("hub", hub);
          bm.put("port", port);
          bm.put("name", String.valueOf(bd.getOrDefault("name", "Breaker " + space)).trim());
          bm.put("description", bd.get("description") != null ? String.valueOf(bd.get("description")).trim() : "");
          bm.put("size_amps", getInt(bd, "size_amps", 20));
          bm.put("type", type);
          bm.put("double_power", Boolean.TRUE.equals(bd.get("double_power")));
          bm.put("is_companion_bottom", isCompanionBottom);
          bm.put("group", gName);
          bm.put("group_path", fullPath);
          bm.put("watts", watts);
          bm.put("kwh", kwh);

          flatBreakers.add(bm);
          groupBreakers.add(bm);
          if (!isCompanionBottom) {
            groupWatts += watts;
            groupKwh += kwh;
          }
        }
      }
    }

    Map<String, Object> gm = new LinkedHashMap<>();
    gm.put("id", String.valueOf(gDoc.getOrDefault("_id", "")));
    gm.put("name", gName);
    gm.put("path", fullPath);
    gm.put("watts", groupWatts);
    gm.put("kwh", groupKwh);
    gm.put("breakers", groupBreakers);
    groups.add(gm);

    Object subList = gDoc.get("sub_groups");
    if (subList instanceof List) {
      for (Object sObj : (List<?>) subList) {
        if (sObj instanceof Document) {
          parseGroup((Document) sObj, fullPath, powerByKey, energyByKey, flatBreakers, groups);
        }
      }
    }
  }

  private int getInt(Document d, String k, int def) {
    Object v = d.get(k);
    return (v instanceof Number) ? ((Number) v).intValue() : def;
  }

  private long getLong(Document d, String k, long def) {
    Object v = d.get(k);
    return (v instanceof Number) ? ((Number) v).longValue() : def;
  }

  private double getDouble(Document d, String k, double def) {
    Object v = d.get(k);
    return (v instanceof Number) ? ((Number) v).doubleValue() : def;
  }
}
