package com.gkmovies.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.webkit.CookieManager;
import android.widget.Toast;
import com.android.billingclient.api.*;
import org.json.JSONObject;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dormant until the GK website explicitly enables and configures Play Billing. */
final class GkPlayBilling implements PurchasesUpdatedListener {
    private static final String ORIGIN = "https://gkmovies.com.ng/";
    private final Activity activity;
    private final Runnable refresh;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Set<String> verifying = new HashSet<>();
    private BillingClient client;
    private JSONObject session;
    private String cookies = "";
    private boolean busy;
    private boolean closed;

    GkPlayBilling(Activity activity, Runnable refresh) { this.activity = activity; this.refresh = refresh; }
    void request(boolean purchase, boolean silent) {
        if (!BuildConfig.PLAY_BILLING_ENABLED || BuildConfig.CONSUMPTION_ONLY || closed || busy) return;
        busy = true;
        final String capturedCookies = CookieManager.getInstance().getCookie(ORIGIN);
        io.execute(() -> {
            try {
                JSONObject config = post("action=gkpb_config", capturedCookies);
                activity.runOnUiThread(() -> {
                    if (closed) return;
                    if (!config.optBoolean("configured") || (purchase && !config.optBoolean("enabled"))) {
                        busy = false;
                        if (!silent) message("Google Play payments are not enabled yet.");
                        return;
                    }
                    session = config;
                    cookies = capturedCookies;
                    connect(() -> { if (purchase) showProduct(); else restore(silent); });
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> { busy = false; if (!silent) message("Google Play setup is not available. Please log in and try again."); });
            }
        });
    }
    private void connect(Runnable ready) {
        if (closed) return;
        if (client != null && client.isReady()) { ready.run(); return; }
        if (client != null) client.endConnection();
        client = BillingClient.newBuilder(activity).setListener(this)
                .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .enableAutoServiceReconnection().build();
        client.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(BillingResult result) {
                if (closed) return;
                if (result.getResponseCode() == BillingClient.BillingResponseCode.OK) ready.run();
                else { busy = false; message("Google Play Billing is unavailable on this device."); }
            }
            @Override public void onBillingServiceDisconnected() { busy = false; }
        });
    }
    private void showProduct() {
        QueryProductDetailsParams.Product product = QueryProductDetailsParams.Product.newBuilder()
                .setProductId(session.optString("product")).setProductType(BillingClient.ProductType.SUBS).build();
        client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(Collections.singletonList(product)).build(),
                (result, response) -> activity.runOnUiThread(() -> {
                    if (closed) return;
                    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || response.getProductDetailsList().isEmpty()) {
                        busy = false; message("This subscription is not available in Google Play yet."); return;
                    }
                    ProductDetails details = response.getProductDetailsList().get(0);
                    ProductDetails.SubscriptionOfferDetails selected = null;
                    if (details.getSubscriptionOfferDetails() != null) {
                        for (ProductDetails.SubscriptionOfferDetails offer : details.getSubscriptionOfferDetails()) {
                            if (session.optString("basePlan").equals(offer.getBasePlanId()) && offer.getOfferId() == null) { selected = offer; break; }
                        }
                    }
                    if (selected == null) { busy = false; message("The subscription base plan is not available yet."); return; }
                    final ProductDetails.SubscriptionOfferDetails offer = selected;
                    List<ProductDetails.PricingPhase> phases = offer.getPricingPhases().getPricingPhaseList();
                    String price = phases.isEmpty() ? "See the price in Google Play" : phases.get(phases.size()-1).getFormattedPrice();
                    new AlertDialog.Builder(activity).setTitle("GK Movies subscription")
                            .setMessage(price + " per billing period. Renews automatically until cancelled in Google Play.")
                            .setNegativeButton("Cancel", (d,w) -> busy = false)
                            .setOnCancelListener(d -> busy = false)
                            .setPositiveButton("Continue", (d,w) -> {
                                BillingFlowParams.ProductDetailsParams item = BillingFlowParams.ProductDetailsParams.newBuilder()
                                        .setProductDetails(details).setOfferToken(offer.getOfferToken()).build();
                                BillingResult launched = client.launchBillingFlow(activity, BillingFlowParams.newBuilder()
                                        .setObfuscatedAccountId(session.optString("account"))
                                        .setProductDetailsParamsList(Collections.singletonList(item)).build());
                                if (launched.getResponseCode() != BillingClient.BillingResponseCode.OK) {busy=false; message("Could not open Google Play checkout.");}
                            }).show();
                }));
    }
    private void restore(boolean silent) {
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
                (result, purchases) -> activity.runOnUiThread(() -> {
                    busy = false;
                    if (closed) return;
                    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {if(!silent)message("Could not restore Google Play purchases.");return;}
                    boolean found = false;
                    for (Purchase p : purchases) if (p.getProducts().contains(session.optString("product"))) { found = true; verify(p, silent); }
                    if (!found && !silent) message("No GK Movies subscription found for this Google Play account.");
                }));
    }
    @Override public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
        activity.runOnUiThread(() -> {
            busy = false;
            if (closed) return;
            if (result.getResponseCode() == BillingClient.BillingResponseCode.OK && purchases != null) {
                for (Purchase p : purchases) verify(p, false);
            } else if (result.getResponseCode() == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) restore(false);
            else if (result.getResponseCode() != BillingClient.BillingResponseCode.USER_CANCELED) message("Payment could not complete. Please try again.");
        });
    }
    private void verify(Purchase purchase, boolean silent) {
        if (purchase.getPurchaseState() == Purchase.PurchaseState.PENDING) {if(!silent)message("Payment is pending. Access starts after Google confirms payment.");return;}
        if (purchase.getPurchaseState() != Purchase.PurchaseState.PURCHASED || session == null) return;
        String token = purchase.getPurchaseToken();
        if (!verifying.add(token)) return;
        final String nonce = session.optString("nonce"), expectedAccount = session.optString("account"), capturedCookies = cookies;
        io.execute(() -> {
            try {
                // Check the live signed-in account before submitting a purchase.
                JSONObject current = post("action=gkpb_config", CookieManager.getInstance().getCookie(ORIGIN));
                if (!expectedAccount.equals(current.optString("account"))) throw new Exception("Account changed. Sign in to the account used for your purchase and restore.");
                JSONObject result = post("action=gkpb_verify&nonce="+encode(nonce)+"&token="+encode(token), capturedCookies);
                activity.runOnUiThread(() -> {
                    verifying.remove(token);
                    if (closed) return;
                    if (!silent) message(result.optBoolean("active") ? "Subscription verified. Enjoy GK Movies." : "This subscription is no longer active.");
                    if (result.optBoolean("active") && !silent) refresh.run();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {verifying.remove(token);if(!closed&&!silent)message("Could not verify your purchase. Use Restore purchase to retry.");});
            }
        });
    }
    private static String encode(String value) throws Exception {return URLEncoder.encode(value, "UTF-8");}
    private JSONObject post(String body, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(ORIGIN+"wp-admin/admin-ajax.php").openConnection();
        c.setInstanceFollowRedirects(false); c.setRequestMethod("POST"); c.setConnectTimeout(15000); c.setReadTimeout(45000); c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        if(cookie != null)c.setRequestProperty("Cookie",cookie);
        try {
            try(java.io.OutputStream out=c.getOutputStream()){out.write(body.getBytes(StandardCharsets.UTF_8));}
            InputStream input=c.getResponseCode()<400?c.getInputStream():c.getErrorStream();
            if(input==null)throw new Exception("Empty response");
            ByteArrayOutputStream output=new ByteArrayOutputStream();
            try(InputStream in=input){byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1){output.write(buffer,0,n);if(output.size()>262144)throw new Exception("Response too large");}}
            JSONObject response=new JSONObject(new String(output.toByteArray(),StandardCharsets.UTF_8));
            if(!response.optBoolean("success"))throw new Exception("Request rejected");return response.getJSONObject("data");
        } finally {c.disconnect();}
    }
    private void message(String text) {if(!closed)Toast.makeText(activity,text,Toast.LENGTH_LONG).show();}
    void close() {closed=true;if(client!=null)client.endConnection();io.shutdownNow();}
}
