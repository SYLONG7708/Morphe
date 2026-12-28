package com.sylong.bluem.update;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local selection. No serial, user ID, VIN, Android ID, or device fingerprint leaves the device. */
public final class DeviceChannel {
    public final String group, model;
    private DeviceChannel(String g, String m) { group=g; model=m; }
    public static DeviceChannel detect(String... labels) {
        String text=String.join(" ",labels).toLowerCase(Locale.ROOT);
        if (text.matches("(?s).*(?:^|[^a-z0-9])(?:gt6(?:h|[-_ ]?car)?|qcom[-_ ]?665[-_ ]?gt6h?)(?:$|[^a-z0-9]).*")
                || (text.contains("ksw") && (text.contains("trinket") || text.contains("sm6125") || text.contains("qcom-665"))))
            return new DeviceChannel("gt6","gt6");
        for (String code:new String[]{"7870","7865","7862","9863","825"})
            if (text.matches("(?s).*(?:^|[^0-9])"+code+"(?:$|[^0-9]).*"))
                return new DeviceChannel("general",code);
        // Some FYT 7862 and 7865 boards both report ums512. Never guess which one.
        if (text.contains("ums512")) return new DeviceChannel("general","ums512");
        return new DeviceChannel("general","unknown");
    }
    public String url(String standard) {
        String suffix="/blue-m-stable.json";
        if (!standard.endsWith(suffix)) throw new IllegalArgumentException("Unrecognized channel root");
        return standard.substring(0,standard.length()-suffix.length())+"/blue-m-"+group+".json";
    }
    public void verify(JSONObject root, boolean readback) throws Exception {
        if (readback && !root.has("delivery") && root.getLong("sequence")<=2026100950L) return;
        JSONObject d=root.getJSONObject("delivery");
        UpdatePolicy.require(d.getInt("schema")==1 && group.equals(d.getString("group")), "Wrong signed device channel");
        d.getBoolean("paused"); d.getJSONArray("hold_models");
    }
    public boolean held(JSONObject root) throws Exception {
        verify(root,false);
        JSONObject d=root.getJSONObject("delivery");
        if (d.getBoolean("paused")) return true;
        long from=d.optLong("not_before_ms",0);
        if (from>0 && System.currentTimeMillis()<from) return true;
        JSONArray list=d.getJSONArray("hold_models");
        for(int i=0;i<list.length();i++) {
            String key=list.getString(i);
            if (model.equals(key) || ("ums512".equals(model) && ("7862".equals(key) || "7865".equals(key)))) return true;
        }
        return false;
    }
    public static boolean serviceFirst(boolean installed, boolean enabled, boolean verified, boolean serviceUpgrade) {
        return !installed || !enabled || !verified || serviceUpgrade;
    }
}
