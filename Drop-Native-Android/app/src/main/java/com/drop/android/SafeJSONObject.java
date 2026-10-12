package com.drop.android;

import org.json.JSONException;
import org.json.JSONObject;

/** Small protocol helper; a failed optional field must not crash background sharing. */
final class SafeJSONObject extends JSONObject {
    SafeJSONObject putSafe(String key, Object value) {
        try { put(key, value); }
        catch (JSONException ignored) { }
        return this;
    }
}
