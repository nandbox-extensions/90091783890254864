package com.nandbox.extension;

import com.nandbox.bots.api.Nandbox;
import com.nandbox.bots.api.NandboxClient;
import com.nandbox.bots.api.data.*;
import com.nandbox.bots.api.inmessages.*;
import com.nandbox.bots.api.outmessages.*;
import com.nandbox.bots.api.util.*;
import com.nandbox.bots.api.test.*;

import com.nandbox.extension.ExtensionAdapter;

import net.minidev.json.*;
import net.minidev.json.parser.JSONParser;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Properties;
import java.util.Date;

public class ExtensionCustomLogic extends ExtensionAdapter {
    private static final String STRIPE_API_BASE = "https://api.stripe.com";
    private static final String DB_TABLE_PAYMENTS = "payments";

    private Nandbox.Api api;
    private String stripeSecretKey;

    public static void main(String[] args) throws Exception {
        String TOKEN = "";
        Properties properties = new Properties();
        FileInputStream input = null;

        try {
            input = new FileInputStream("config.properties");
            properties.load(input);
            TOKEN = properties.getProperty("Token");
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                }
            }
        }

        NandboxClient client = NandboxClient.get();
        client.connect(TOKEN, new ExtensionCustomLogic());
    }

    @Override
    public void onConnect(Nandbox.Api api) {
        this.api = api;
        this.stripeSecretKey = loadStripeSecretKey();
    }

    public void onReceive(JSONObject obj) {
        if (obj == null || api == null) {
            return;
        }

        if (isChatMessagePayload(obj)) {
            return;
        }

        JSONObject normalized = normalizeToJson(obj);
        if (normalized == null) {
            return;
        }

        if (isPaymentAuthorizationPayload(normalized)) {
            handlePaymentAuthorization(normalized);
            return;
        }

        if (isWebhookPayload(normalized)) {
            handleWebhookEvent(normalized);
        }
    }

    private void handlePaymentAuthorization(JSONObject req) {
        String chatId = safeString(firstNonNull(req, new String[] { "chatId", "chat_id" }));
        long userId = safeLong(safeString(firstNonNull(req, new String[] { "userId", "user_id" })));
        String orderId = safeString(firstNonNull(req, new String[] { "orderId", "order_id" }));
        String appId = safeString(firstNonNull(req, new String[] { "appId", "app_id" }));
        String secret = safeString(firstNonNull(req, new String[] { "secret" }));
        String currency = safeString(firstNonNull(req, new String[] { "currency" }));
        double totalAmount = safeDouble(firstNonNull(req, new String[] { "totalAmount", "total_amount", "amount" }));

        String paymentMethodToken = extractTokenFromJson(req);

        if (stripeSecretKey == null || stripeSecretKey.trim().length() == 0) {
            JSONObject providerResponse = new JSONObject();
            providerResponse.put("error", "Stripe secret key is missing. Add StripeSecretKey to config.properties");
            submitPaymentResultSafe(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId,
                    "rejected", 0L);
            return;
        }

        if (paymentMethodToken == null || paymentMethodToken.trim().length() == 0) {
            JSONObject providerResponse = new JSONObject();
            providerResponse.put("error", "Missing payment method token (Google Pay / Apple Pay token)");
            providerResponse.put("request", req);
            submitPaymentResultSafe(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId,
                    "rejected", 0L);
            return;
        }

        long amountCents = toCents(totalAmount);
        if (amountCents <= 0) {
            JSONObject providerResponse = new JSONObject();
            providerResponse.put("error", "Invalid amount");
            providerResponse.put("request", req);
            submitPaymentResultSafe(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId,
                    "rejected", 0L);
            return;
        }

        JSONObject stripeResult;
        try {
            stripeResult = createAndConfirmPaymentIntent(paymentMethodToken, amountCents, currency, orderId, userId);
        } catch (Exception e) {
            stripeResult = new JSONObject();
            stripeResult.put("exception", e.toString());
        }

        boolean success = isStripeSuccess(stripeResult);
        String status = success ? "success" : "rejected";

        if (success) {
            try {
                savePaymentToDb(req, stripeResult, amountCents);
            } catch (Exception e) {
                JSONObject providerResponse = new JSONObject();
                providerResponse.put("warning", "Payment succeeded but DB save failed");
                providerResponse.put("db_error", e.toString());
                providerResponse.put("stripe", stripeResult);
                submitPaymentResultSafe(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId,
                        "success", amountCents);
                return;
            }
        }

        JSONObject providerResponse = new JSONObject();
        providerResponse.put("stripe", stripeResult);
        submitPaymentResultSafe(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId, status,
                success ? amountCents : 0L);
    }

    private void submitPaymentResultSafe(String chatId, long userId, String orderId, JSONObject providerResponse,
            String secret, String currency, double totalAmount, String appId, String status, long debitAmountCents) {
        if (api == null) {
            return;
        }
        try {
            Class statusEnum = Class.forName("com.nandbox.bots.api.inmessages.PaymentRequest$Status");
            Object enumValue = null;
            try {
                enumValue = java.lang.Enum.valueOf(statusEnum, status);
            } catch (Exception e) {
                try {
                    enumValue = java.lang.Enum.valueOf(statusEnum, "rejected");
                } catch (Exception ee) {
                    enumValue = null;
                }
            }
            if (enumValue != null) {
                java.lang.reflect.Method m = api.getClass().getMethod("submitPaymentResult",
                        new Class[] { String.class, Long.TYPE, String.class, JSONObject.class, String.class, String.class,
                                Double.TYPE, String.class, statusEnum, Long.TYPE });
                m.invoke(api, new Object[] { chatId, new Long(userId), orderId, providerResponse, secret, currency,
                        new Double(totalAmount), appId, enumValue, new Long(debitAmountCents) });
                return;
            }
        } catch (Exception e) {
        }

        try {
            JSONObject record = new JSONObject();
            record.put("id", "payment_result_" + Utils.getUniqueId());
            record.put("chat_id", chatId);
            record.put("user_id", String.valueOf(userId));
            record.put("order_id", orderId);
            record.put("status", status);
            record.put("provider_response", providerResponse);
            record.put("currency", currency);
            record.put("total_amount", String.valueOf(totalAmount));
            record.put("debit_amount_cents", String.valueOf(debitAmountCents));
            record.put("app_id", appId);
            record.put("created_at", new Date().getTime());
            DatabaseService.getInstance().set(api, record, DB_TABLE_PAYMENTS, (String) record.get("id"),
                    Utils.getUniqueId());
        } catch (Exception e2) {
        }
    }

    private void handleWebhookEvent(JSONObject webhookReq) {
        Object bodyObj = webhookReq.get("body");
        String body = null;
        if (bodyObj instanceof String) {
            body = (String) bodyObj;
        } else if (bodyObj != null) {
            body = String.valueOf(bodyObj);
        }

        if (body == null || body.trim().length() == 0) {
            return;
        }

        JSONObject eventObj;
        try {
            eventObj = parseJsonObject(body);
        } catch (Exception e) {
            return;
        }

        if (eventObj == null) {
            return;
        }

        String type = safeString(eventObj.get("type"));
        JSONObject data = (JSONObject) eventObj.get("data");
        JSONObject object = null;
        if (data != null) {
            Object o = data.get("object");
            if (o instanceof JSONObject) {
                object = (JSONObject) o;
            }
        }

        if (type == null || type.length() == 0 || object == null) {
            return;
        }

        if (type.startsWith("payment_intent.")) {
            String piId = safeString(object.get("id"));
            if (piId == null || piId.length() == 0) {
                return;
            }

            JSONObject record = new JSONObject();
            record.put("id", "stripe_pi_" + piId);
            record.put("stripe_event_type", type);
            record.put("stripe_payment_intent_id", piId);
            record.put("raw_event", eventObj);
            record.put("updated_at", new Date().getTime());

            String ref = Utils.getUniqueId();
            DatabaseService.getInstance().set(api, record, DB_TABLE_PAYMENTS, (String) record.get("id"), ref);
        }
    }

    private boolean isChatMessagePayload(JSONObject obj) {
        try {
            if (obj.containsKey("message") || obj.containsKey("incomingMessage") || obj.containsKey("chat")) {
                return true;
            }
            if (obj.containsKey("data")) {
                Object data = obj.get("data");
                if (data instanceof JSONObject) {
                    JSONObject d = (JSONObject) data;
                    if (d.containsKey("message") || d.containsKey("incomingMessage") || d.containsKey("chat")) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
        }
        return false;
    }

    private JSONObject normalizeToJson(JSONObject obj) {
        if (obj == null) {
            return null;
        }

        if (looksLikePaymentAuthorization(obj) || looksLikeWebhook(obj)) {
            return obj;
        }

        Object data = obj.get("data");
        if (data instanceof JSONObject) {
            JSONObject d = (JSONObject) data;
            if (looksLikePaymentAuthorization(d) || looksLikeWebhook(d)) {
                return d;
            }
        }

        return obj;
    }

    private boolean isPaymentAuthorizationPayload(JSONObject obj) {
        return looksLikePaymentAuthorization(obj);
    }

    private boolean looksLikePaymentAuthorization(JSONObject obj) {
        if (obj == null) {
            return false;
        }
        if (obj.containsKey("orderId") || obj.containsKey("order_id")) {
            if (obj.containsKey("secret") || obj.containsKey("currency") || obj.containsKey("totalAmount")
                    || obj.containsKey("total_amount") || obj.containsKey("paymentMethodToken") || obj.containsKey("token")
                    || obj.containsKey("providerResponse") || obj.containsKey("provider_response")) {
                return true;
            }
        }
        String type = safeString(obj.get("type"));
        if (type != null && ("payment_authorization".equalsIgnoreCase(type) || "payment".equalsIgnoreCase(type))) {
            return true;
        }
        return false;
    }

    private boolean isWebhookPayload(JSONObject obj) {
        return looksLikeWebhook(obj);
    }

    private boolean looksLikeWebhook(JSONObject obj) {
        if (obj == null) {
            return false;
        }
        if (obj.containsKey("body") && (obj.containsKey("headers") || obj.containsKey("method") || obj.containsKey("path"))) {
            return true;
        }
        String type = safeString(obj.get("type"));
        if (type != null && ("webhook".equalsIgnoreCase(type) || "webhook_event".equalsIgnoreCase(type))) {
            return true;
        }
        return false;
    }

    private String loadStripeSecretKey() {
        Properties p = new Properties();
        FileInputStream in = null;
        try {
            in = new FileInputStream("config.properties");
            p.load(in);
            String key = p.getProperty("StripeSecretKey");
            if (key == null || key.trim().length() == 0) {
                key = p.getProperty("Stripe_Secret_Key");
            }
            if (key == null || key.trim().length() == 0) {
                key = p.getProperty("StripeKey");
            }
            return key;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException e) {
                }
            }
        }
    }

    private String extractTokenFromJson(JSONObject req) {
        if (req == null) {
            return null;
        }

        String token = safeString(req.get("paymentMethodToken"));
        if (token != null && token.trim().length() > 0) {
            return token.trim();
        }

        token = safeString(req.get("token"));
        if (token != null && token.trim().length() > 0) {
            return token.trim();
        }

        Object providerObj = req.get("providerResponse");
        if (providerObj == null) {
            providerObj = req.get("provider_response");
        }
        if (providerObj instanceof JSONObject) {
            JSONObject provider = (JSONObject) providerObj;
            String t = safeString(provider.get("token"));
            if (t != null && t.trim().length() > 0) {
                return t.trim();
            }
            t = safeString(provider.get("payment_method"));
            if (t != null && t.trim().length() > 0) {
                return t.trim();
            }
            t = safeString(provider.get("paymentMethod"));
            if (t != null && t.trim().length() > 0) {
                return t.trim();
            }
        }

        String raw = safeString(req.get("raw"));
        if (raw != null) {
            String extracted = extractStripeTokenFromString(raw);
            if (extracted != null) {
                return extracted;
            }
        }

        return null;
    }

    private String extractStripeTokenFromString(String raw) {
        if (raw == null) {
            return null;
        }
        int idx = raw.indexOf("tok_");
        if (idx < 0) {
            idx = raw.indexOf("pm_");
        }
        if (idx < 0) {
            return null;
        }
        int end = idx;
        while (end < raw.length()) {
            char c = raw.charAt(end);
            if (Character.isLetterOrDigit(c) || c == '_') {
                end++;
            } else {
                break;
            }
        }
        if (end > idx) {
            return raw.substring(idx, end);
        }
        return null;
    }

    private JSONObject createAndConfirmPaymentIntent(String paymentMethodToken, long amountCents, String currency,
            String orderId, long userId) throws Exception {

        String url = STRIPE_API_BASE + "/v1/payment_intents";

        StringBuilder body = new StringBuilder();
        body.append("amount=").append(URLEncoder.encode(String.valueOf(amountCents), "UTF-8"));
        body.append("&currency=").append(URLEncoder.encode(normalizeCurrency(currency), "UTF-8"));
        body.append("&confirm=").append(URLEncoder.encode("true", "UTF-8"));
        body.append("&payment_method=").append(URLEncoder.encode(paymentMethodToken, "UTF-8"));
        body.append("&description=").append(URLEncoder.encode("Order " + safe(orderId) + " User " + String.valueOf(userId), "UTF-8"));
        body.append("&metadata[order_id]=").append(URLEncoder.encode(safe(orderId), "UTF-8"));
        body.append("&metadata[user_id]=").append(URLEncoder.encode(String.valueOf(userId), "UTF-8"));

        String response = stripePost(url, body.toString());
        return parseJsonObject(response);
    }

    private String stripePost(String urlStr, String formUrlEncodedBody) throws Exception {
        HttpURLConnection conn = null;
        OutputStream out = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Authorization", "Bearer " + stripeSecretKey);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");

            byte[] bytes = formUrlEncodedBody.getBytes("UTF-8");
            conn.setRequestProperty("Content-Length", String.valueOf(bytes.length));

            out = conn.getOutputStream();
            out.write(bytes);
            out.flush();

            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                in = conn.getInputStream();
            } else {
                in = conn.getErrorStream();
            }
            return readAll(in);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException e) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (IOException e) {
                }
            }
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception e) {
                }
            }
        }
    }

    private String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        StringBuffer sb = new StringBuffer();
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) != -1) {
            sb.append(new String(buf, 0, r, "UTF-8"));
        }
        return sb.toString();
    }

    private JSONObject parseJsonObject(String s) {
        if (s == null) {
            JSONObject o = new JSONObject();
            o.put("raw", null);
            return o;
        }
        try {
            JSONParser parser = new JSONParser(JSONParser.MODE_PERMISSIVE);
            Object parsed = parser.parse(s);
            if (parsed instanceof JSONObject) {
                return (JSONObject) parsed;
            }
        } catch (Exception e) {
        }
        JSONObject o = new JSONObject();
        o.put("raw", s);
        return o;
    }

    private boolean isStripeSuccess(JSONObject stripeResult) {
        if (stripeResult == null) {
            return false;
        }
        if (stripeResult.get("error") != null) {
            return false;
        }
        String status = safeString(stripeResult.get("status"));
        if (status == null) {
            return false;
        }
        return "succeeded".equalsIgnoreCase(status) || "requires_capture".equalsIgnoreCase(status);
    }

    private void savePaymentToDb(JSONObject req, JSONObject stripeResult, long amountCents) {
        String orderId = safeString(firstNonNull(req, new String[] { "orderId", "order_id" }));
        String chatId = safeString(firstNonNull(req, new String[] { "chatId", "chat_id" }));
        String userId = safeString(firstNonNull(req, new String[] { "userId", "user_id" }));
        String currency = safeString(firstNonNull(req, new String[] { "currency" }));
        String appId = safeString(firstNonNull(req, new String[] { "appId", "app_id" }));
        double totalAmount = safeDouble(firstNonNull(req, new String[] { "totalAmount", "total_amount", "amount" }));

        String stripePiId = safeString(stripeResult.get("id"));
        if (stripePiId == null || stripePiId.length() == 0) {
            stripePiId = "no_pi_id";
        }

        JSONObject record = new JSONObject();
        record.put("id", buildPaymentRecordId(orderId, stripePiId));
        record.put("order_id", safe(orderId));
        record.put("chat_id", safe(chatId));
        record.put("user_id", safe(userId));
        record.put("currency", normalizeCurrency(currency));
        record.put("amount_cents", String.valueOf(amountCents));
        record.put("amount", String.valueOf(totalAmount));
        record.put("stripe_payment_intent_id", stripePiId);
        record.put("stripe_status", safeString(stripeResult.get("status")));
        record.put("stripe_response", stripeResult);
        record.put("request", req);
        record.put("app_id", safe(appId));
        record.put("created_at", new Date().getTime());

        String ref = Utils.getUniqueId();
        DatabaseService.getInstance().set(api, record, DB_TABLE_PAYMENTS, (String) record.get("id"), ref);
    }

    private String buildPaymentRecordId(String orderId, String stripePiId) {
        String o = safe(orderId);
        String p = safe(stripePiId);
        if (o.length() == 0) {
            o = "no_order";
        }
        if (p.length() == 0) {
            p = "no_pi";
        }
        return "pay_" + o + "_" + p;
    }

    private long toCents(double amount) {
        double v = amount * 100.0;
        if (v < 0) {
            return 0L;
        }
        return Math.round(v);
    }

    private String normalizeCurrency(String currency) {
        if (currency == null || currency.trim().length() == 0) {
            return "usd";
        }
        return currency.trim().toLowerCase();
    }

    private String safeString(Object o) {
        if (o == null) {
            return null;
        }
        return String.valueOf(o);
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private long safeLong(String s) {
        if (s == null || s.trim().length() == 0) {
            return 0L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private double safeDouble(Object o) {
        if (o == null) {
            return 0.0;
        }
        try {
            if (o instanceof Number) {
                return ((Number) o).doubleValue();
            }
            String s = String.valueOf(o);
            if (s == null || s.trim().length() == 0) {
                return 0.0;
            }
            return Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0.0;
        }
    }

    private Object firstNonNull(JSONObject obj, String[] keys) {
        if (obj == null || keys == null) {
            return null;
        }
        for (int i = 0; i < keys.length; i++) {
            if (obj.containsKey(keys[i])) {
                Object v = obj.get(keys[i]);
                if (v != null) {
                    return v;
                }
            }
        }
        return null;
    }
}
