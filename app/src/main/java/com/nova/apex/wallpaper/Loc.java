package com.nova.apex.wallpaper;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

// Rough phone location for the weather card. Coarse only (about a town's size),
// read only after Colin allows it, and never sent anywhere but the weather lookup.
final class Loc {
    private Loc() { }

    static boolean allowed(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    // {"perm":true,"lat":30.49,"lon":-90.86,"name":"Walker, Louisiana","age":12345} or {"perm":false}
    static String last(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("perm", allowed(ctx));
            if (!allowed(ctx)) return o.toString();
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            if (lm != null) {
                for (String p : lm.getProviders(true)) {
                    try {
                        Location l = lm.getLastKnownLocation(p);
                        if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                    } catch (SecurityException ignored) {
                    }
                }
            }
            if (best == null) return o.toString();
            double lat = Math.round(best.getLatitude() * 100) / 100.0, lon = Math.round(best.getLongitude() * 100) / 100.0;
            o.put("lat", lat);
            o.put("lon", lon);
            o.put("age", Math.max(0, System.currentTimeMillis() - best.getTime()));
            try {
                if (Geocoder.isPresent()) {
                    List<Address> a = new Geocoder(ctx, Locale.US).getFromLocation(lat, lon, 1);
                    if (a != null && !a.isEmpty()) {
                        Address ad = a.get(0);
                        String town = ad.getLocality() != null ? ad.getLocality() : ad.getSubAdminArea();
                        String st = ad.getAdminArea();
                        if (town != null) o.put("name", town + (st != null ? ", " + st : ""));
                    }
                }
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
        return o.toString();
    }
}
