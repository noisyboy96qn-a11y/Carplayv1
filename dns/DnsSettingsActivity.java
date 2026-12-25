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
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
    private View exitButton;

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
        page.setPadding(dp(22), dp(22), dp(22), dp(28));
        scroll.addView(page);

        TextView back = new TextView(this);
        back.setText("‹   Quay lại");
        back.setTextSize(sp(), 15);
        back.setTextColor(MUTED);
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(0, 0, 0, dp(22));
        back.setOnClickListener(v -> finish());
        page.addView(back, matchWrap());

        TextView title = new TextView(this);
        title.setText("DNS riêng");
        title.setTextSize(sp(), 27);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(WHITE);
        page.addView(title, matchWrap());

        TextView subtitle = new TextView(this);
        subtitle.setText("NextDNS cho nội dung WebView trong YTCar");
        subtitle.setTextSize(sp(), 14);
        subtitle.setTextColor(MUTED);
        LinearLayout.LayoutParams subtitleParams = matchWrap();
        subtitleParams.topMargin = dp(6);
        subtitleParams.bottomMargin = dp(24);
        page.addView(subtitle, subtitleParams);

        LinearLayout inputCard = new LinearLayout(this);
        inputCard.setOrientation(LinearLayout.VERTICAL);
        inputCard.setPadding(dp(17), dp(16), dp(17), dp(17));
        inputCard.setBackground(rounded(CARD, 18));
        page.addView(inputCard, matchWrap());

        TextView fieldLabel = new TextView(this);
        fieldLabel.setText("ĐỊA CHỈ DNS NEXTDNS");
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

        // Preserve the previously requested one-tap app exit control as a separate action.
        LinearLayout exitCard = new LinearLayout(this);
        exitCard.setOrientation(LinearLayout.HORIZONTAL);
        exitCard.setGravity(Gravity.CENTER_VERTICAL);
        exitCard.setPadding(dp(17), dp(14), dp(17), dp(14));
        exitCard.setBackground(rounded(CARD, 18));
        LinearLayout.LayoutParams exitParams = matchWrap();
        exitParams.topMargin = dp(16);
        page.addView(exitCard, exitParams);

        PowerIcon powerIcon = new PowerIcon(this);
        exitCard.addView(powerIcon, new LinearLayout.LayoutParams(dp(54), dp(54)));

        LinearLayout exitText = new LinearLayout(this);
        exitText.setOrientation(LinearLayout.VERTICAL);
        exitText.setPadding(dp(15), 0, 0, 0);
        exitCard.addView(exitText, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView exitTitle = new TextView(this);
        exitTitle.setText("Thoát ứng dụng");
        exitTitle.setTextSize(sp(), 16);
        exitTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        exitTitle.setTextColor(WHITE);
        exitText.addView(exitTitle, matchWrap());

        TextView exitHint = new TextView(this);
        exitHint.setText("Đóng YTCar");
        exitHint.setTextSize(sp(), 12);
        exitHint.setTextColor(MUTED);
        LinearLayout.LayoutParams exitHintParams = matchWrap();
        exitHintParams.topMargin = dp(4);
        exitText.addView(exitHint, exitHintParams);

        exitCard.setClickable(true);
        exitCard.setFocusable(true);
        exitCard.setContentDescription("Thoát ứng dụng YTCar");
        exitCard.setOnClickListener(v -> {
            handler.removeCallbacks(applyEditedValue);
            finishAndRemoveTask();
        });

        setContentView(scroll);
        setTitle("DNS riêng");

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

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private int sp() {
        return android.util.TypedValue.COMPLEX_UNIT_SP;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private final class PowerIcon extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        PowerIcon(Activity context) {
            super(context);
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float radius = Math.min(getWidth(), getHeight()) * 0.47f;

            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(Color.BLACK);
            canvas.drawCircle(cx, cy, radius, paint);

            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(dp(4));
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setColor(Color.WHITE);
            android.graphics.RectF arc = new android.graphics.RectF(
                    cx - radius * 0.53f, cy - radius * 0.53f,
                    cx + radius * 0.53f, cy + radius * 0.53f);
            canvas.drawArc(arc, 135f, 270f, false, paint);
            canvas.drawLine(cx, cy - radius * 0.72f, cx, cy - radius * 0.1f, paint);
        }
    }
}
