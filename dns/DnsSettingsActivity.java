package com.otonoj1301.ytcar.dns;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.InputType;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class DnsSettingsActivity extends Activity {
    private static final int BG = Color.rgb(17, 18, 22);
    private static final int CARD = Color.rgb(29, 31, 37);
    private static final int WHITE = Color.rgb(245, 246, 248);
    private static final int MUTED = Color.rgb(155, 160, 170);
    private static final int BLUE = Color.rgb(47, 123, 244);
    private static final String PREFS = "ytcar_dns_settings";
    private static final String KEY_ENDPOINT = "dns_endpoint";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable applyEditedValue = this::applyCurrentValue;
    private EditText dnsInput;
    private TextView status;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(0);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(12), dp(22), dp(28));
        scroll.addView(page);

        // Match the app's other settings pages: back arrow and page title share one toolbar row.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerParams = matchWrap();
        headerParams.height = dp(56);
        page.addView(header, headerParams);

        TextView back = new TextView(this);
        back.setText("←");
        back.setTextSize(sp(), 29);
        back.setTextColor(WHITE);
        back.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        back.setContentDescription("Quay lại");
        back.setPadding(0, 0, dp(8), 0);
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(dp(44), dp(56));
        header.addView(back, backParams);
        back.setOnClickListener(v -> finish());

        TextView title = new TextView(this);
        title.setText("Custom DNS");
        title.setTextSize(sp(), 22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(WHITE);
        header.addView(title, matchWrap());

        LinearLayout inputCard = new LinearLayout(this);
        inputCard.setOrientation(LinearLayout.VERTICAL);
        inputCard.setPadding(dp(17), dp(16), dp(17), dp(17));
        inputCard.setBackground(rounded(CARD, 18));
        LinearLayout.LayoutParams cardParams = matchWrap();
        cardParams.topMargin = dp(22);
        page.addView(inputCard, cardParams);

        TextView fieldLabel = new TextView(this);
        fieldLabel.setText("ĐỊA CHỈ NEXTDNS");
        fieldLabel.setTextSize(sp(), 11);
        fieldLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        fieldLabel.setTextColor(MUTED);
        inputCard.addView(fieldLabel, matchWrap());

        dnsInput = new EditText(this);
        dnsInput.setSingleLine(true);
        dnsInput.setTextSize(sp(), 16);
        dnsInput.setTextColor(WHITE);
        dnsInput.setHintTextColor(Color.rgb(112, 117, 128));
        dnsInput.setHint("xxxxxx.dns.nextdns.io");
        dnsInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        dnsInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        dnsInput.setPadding(dp(2), dp(13), dp(2), dp(12));
        dnsInput.setBackgroundTintList(android.content.res.ColorStateList.valueOf(BLUE));
        dnsInput.setText(preferences().getString(KEY_ENDPOINT, ""));
        inputCard.addView(dnsInput, matchWrap());

        status = new TextView(this);
        status.setTextSize(sp(), 12);
        status.setTextColor(MUTED);
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.topMargin = dp(12);
        inputCard.addView(status, statusParams);

        setContentView(scroll);
        setTitle("Custom DNS");

        dnsInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                handler.removeCallbacks(applyEditedValue);
                handler.postDelayed(applyEditedValue, 650);
            }
            @Override public void afterTextChanged(Editable editable) {}
        });

        String current = dnsInput.getText().toString().trim();
        if (current.isEmpty()) {
            showStatus("Chưa cấu hình DNS.", MUTED);
        } else if (DnsProxyManager.extractConfigId(current) == null) {
            showStatus("Địa chỉ NextDNS không hợp lệ; DNS chưa được áp dụng.", Color.rgb(238, 105, 105));
        } else {
            showStatus(DnsProxyManager.isProxyApplied()
                    ? "NextDNS đang áp dụng cho WebView."
                    : "Đang khởi tạo NextDNS proxy…", MUTED);
        }
    }

    private void applyCurrentValue() {
        if (isFinishing() || isDestroyed()) return;

        String endpoint = dnsInput.getText().toString().trim();
        if (endpoint.isEmpty()) {
            preferences().edit().remove(KEY_ENDPOINT).apply();
            DnsProxyManager.disable(getApplicationContext(), (success, message) ->
                    runOnUiThread(() -> showStatus("Chưa cấu hình DNS.", MUTED)));
            return;
        }

        if (DnsProxyManager.extractConfigId(endpoint) == null) {
            preferences().edit().remove(KEY_ENDPOINT).apply();
            DnsProxyManager.disable(getApplicationContext(), (success, message) ->
                    runOnUiThread(() -> showStatus(
                            "Địa chỉ không hợp lệ; DNS chưa được áp dụng.",
                            Color.rgb(238, 105, 105))));
            return;
        }

        preferences().edit().putString(KEY_ENDPOINT, endpoint).apply();
        showStatus("Đang kiểm tra hỗ trợ WebView…", MUTED);
        DnsProxyManager.apply(getApplicationContext(), endpoint, (success, message) ->
                runOnUiThread(() -> showStatus(message,
                        success ? Color.rgb(105, 205, 145) : Color.rgb(238, 105, 105))));
    }

    private SharedPreferences preferences() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void showStatus(String message, int color) {
        if (status != null) {
            status.setText(message);
            status.setTextColor(color);
        }
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(applyEditedValue);
        applyCurrentValue();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(applyEditedValue);
        super.onDestroy();
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int sp() {
        return android.util.TypedValue.COMPLEX_UNIT_SP;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }
}
