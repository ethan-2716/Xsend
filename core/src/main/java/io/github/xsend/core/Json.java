package io.github.xsend.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;

final class Json {
    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private Json() {}

    static JsonObject parseObject(byte[] utf8) throws XsendException {
        try {
            JsonElement element = JsonParser.parseString(new String(utf8, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) {
                throw new XsendException("bad_message", "Expected a JSON object");
            }
            return element.getAsJsonObject();
        } catch (XsendException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new XsendException("bad_message", "Invalid JSON", e);
        }
    }

    static String string(JsonObject object, String key) throws XsendException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new XsendException("bad_message", "Missing string field: " + key);
        }
        return value.getAsString();
    }

    static String optionalString(JsonObject object, String key, String fallback) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return fallback;
        }
        return value.getAsString();
    }

    static int integer(JsonObject object, String key) throws XsendException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new XsendException("bad_message", "Missing number field: " + key);
        }
        try {
            return value.getAsInt();
        } catch (RuntimeException e) {
            throw new XsendException("bad_message", "Invalid number field: " + key, e);
        }
    }

    static long longValue(JsonObject object, String key) throws XsendException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new XsendException("bad_message", "Missing number field: " + key);
        }
        try {
            return value.getAsLong();
        } catch (RuntimeException e) {
            throw new XsendException("bad_message", "Invalid number field: " + key, e);
        }
    }

    static boolean bool(JsonObject object, String key, boolean fallback) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            return fallback;
        }
        return value.getAsBoolean();
    }

    static JsonObject object(JsonObject object, String key) throws XsendException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonObject()) {
            throw new XsendException("bad_message", "Missing object field: " + key);
        }
        return value.getAsJsonObject();
    }

    static byte[] bytes(JsonObject object) {
        return GSON.toJson(object).getBytes(StandardCharsets.UTF_8);
    }
}
