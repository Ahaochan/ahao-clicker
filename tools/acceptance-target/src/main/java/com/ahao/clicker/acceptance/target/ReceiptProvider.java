package com.ahao.clicker.acceptance.target;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;

/** Test-only IPC: receipts come from a different app/process, not from dispatch counters. */
public final class ReceiptProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("reset".equals(method)) Receipts.reset();
        else if (!"state".equals(method)) throw new IllegalArgumentException(method);
        Bundle bundle = Receipts.snapshot();
        if (!"shell_json".equals(arg)) return bundle;
        try {
            JSONObject json = new JSONObject();
            for (String key : bundle.keySet()) {
                @SuppressWarnings("deprecation")
                Object value = bundle.get(key);
                if (value instanceof int[]) {
                    JSONArray coords = new JSONArray();
                    for (int coord : (int[]) value) coords.put(coord);
                    json.put(key, coords);
                } else {
                    json.put(key, value);
                }
            }
            Bundle encoded = new Bundle();
            encoded.putString("b64", Base64.encodeToString(
                json.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            return encoded;
        } catch (org.json.JSONException error) {
            throw new IllegalStateException(error);
        }
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
