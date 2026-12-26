package net.gatelink;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.os.Bundle;
import android.graphics.drawable.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;

import static android.view.ViewGroup.LayoutParams.*;

abstract class Screen extends Activity {
    // Material You roles from the wallpaper-derived Android tonal palettes.
    // The app can explicitly choose a scheme independently of the phone setting.
    boolean dark, expressive, wide, compactHeight;
    int widthDp;
    int primary, onPrimary, container, onContainer, ink, muted, background, surface, soft,
            navColor, lineColor, success, successFill, errorColor, tertiary;
    Profile profile;

    @Override protected void onCreate(Bundle state) {
        profile = new Profile(this);
        int choice = profile.appearance();
        Configuration config = getResources().getConfiguration();
        widthDp = config.screenWidthDp;
        compactHeight = config.screenHeightDp < 480;
        wide = widthDp >= 720 || (compactHeight && widthDp >= 600);
        expressive = choice == 3;
        boolean systemDark = (config.uiMode &
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        dark = choice == 2 || ((choice == 0 || expressive) && systemDark);
        setTheme(dark ? R.style.AppDark : R.style.AppLight);
        super.onCreate(state);
        primary = getColor(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600);
        onPrimary = getColor(dark ? android.R.color.system_accent1_800 : android.R.color.system_accent1_0);
        container = getColor(dark ? android.R.color.system_accent1_700 : android.R.color.system_accent1_100);
        onContainer = getColor(dark ? android.R.color.system_accent1_100 : android.R.color.system_accent1_900);
        tertiary = getColor(dark ? android.R.color.system_accent3_200 : android.R.color.system_accent3_600);
        ink = getColor(dark ? android.R.color.system_neutral1_100 : android.R.color.system_neutral1_900);
        muted = getColor(dark ? android.R.color.system_neutral2_200 : android.R.color.system_neutral2_700);
        int base = getColor(dark ? android.R.color.system_neutral1_900 : android.R.color.system_neutral1_50);
        background = dark ? mix(base,Color.BLACK,.29f) : mix(base,Color.WHITE,.22f);
        surface = dark ? mix(base,primary,.06f) : Color.WHITE;
        soft = mix(surface,primary,dark ? .10f : .085f);
        lineColor = mix(surface,muted,.16f);
        navColor = mix(surface,primary,dark ? .04f : .055f);
        success = dark ? 0xff85e1bc : 0xff006747;
        successFill = dark ? 0xff0e4937 : 0xffc6f5df;
        errorColor = dark ? 0xffffb4ab : 0xffb3261e;
    }
    static int mix(int a,int b,float ratio) {
        return Color.rgb(Math.round(Color.red(a)*(1-ratio)+Color.red(b)*ratio),
                Math.round(Color.green(a)*(1-ratio)+Color.green(b)*ratio),
                Math.round(Color.blue(a)*(1-ratio)+Color.blue(b)*ratio));
    }
    int dp(float n) { return Math.round(n*getResources().getDisplayMetrics().density); }
    LinearLayout row() {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setOrientation(LinearLayout.HORIZONTAL);
        return v;
    }
    LinearLayout col() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }
    <T extends View> T pad(T v, int x, int y) {
        v.setPadding(dp(x),dp(y),dp(x),dp(y));
        return v;
    }
    LinearLayout.LayoutParams size(int width, int height) {
        return new LinearLayout.LayoutParams(width > 0 ? dp(width) : width,height > 0 ? dp(height) : height);
    }
    void grow(LinearLayout parent, View child) {
        boolean across = parent.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams p = size(across?0:MATCH_PARENT,across?WRAP_CONTENT:0);
        p.weight = 1;
        parent.addView(child,p);
    }
    void gap(LinearLayout box, int value) { box.addView(new Space(this),size(value,value)); }
    void line(LinearLayout box) {
        View v = new View(this);
        v.setBackgroundColor(lineColor);
        box.addView(v,new LinearLayout.LayoutParams(MATCH_PARENT,1));
    }
    GradientDrawable shape(int color,int radius,boolean border) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        if (border) d.setStroke(Math.max(1,dp(.7f)),lineColor);
        return d;
    }
    void tap(View v,Runnable action) {
        v.setForeground(new RippleDrawable(ColorStateList.valueOf((primary & 0x00ffffff) | 0x30000000),null,shape(Color.WHITE,22,false)));
        v.setOnClickListener(x -> action.run());
    }
    TextView text(String value,float sp,int color,boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }
    TextView caption(String s) { return text(s,13,muted,false); }
    void label(LinearLayout box, String s) {
        TextView t = text(s,12,primary,true);
        t.setLetterSpacing(.055f);
        t.setPadding(dp(3),dp(21),0,dp(9));
        box.addView(t);
    }
    ImageView icon(int id,int color,int side) {
        ImageView view = new ImageView(this);
        view.setImageResource(id);
        if (color != 0) view.setColorFilter(color);
        view.setLayoutParams(size(side,side));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return view;
    }
    void singleLine(TextView view) {
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }
    void glyph(TextView view,int icon,int tint,int side) {
        if (icon==0) {
            view.setCompoundDrawablesRelative(null,null,null,null);
            return;
        }
        Drawable drawable=getDrawable(icon).mutate();
        drawable.setTint(tint);
        drawable.setBounds(0,0,dp(side),dp(side));
        view.setCompoundDrawablePadding(dp(7));
        view.setCompoundDrawablesRelative(drawable,null,null,null);
    }
    ImageView action(int id,int color,String name,Runnable onClick) {
        ImageView v = pad(icon(id,color,48),12,12);
        v.setContentDescription(name);
        v.setTooltipText(name);
        tap(v,onClick);
        return v;
    }
    LinearLayout card(LinearLayout box) {
        LinearLayout c = col();
        c.setBackground(shape(surface,expressive?28:22,false));
        c.setClipToOutline(true);
        box.addView(c,size(MATCH_PARENT,WRAP_CONTENT));
        return c;
    }
    LinearLayout pair(String title,String summary) {
        LinearLayout c = col();
        c.addView(text(title,16,ink,true));
        if (summary!=null && !summary.isEmpty()) {
            gap(c,4);
            c.addView(caption(summary));
        }
        return c;
    }
    void item(LinearLayout box,int iconId,String title,String summary,Runnable open) {
        LinearLayout r = pad(row(),16,17);
        r.addView(icon(iconId,primary,23));
        gap(r,15);
        grow(r,pair(title,summary));
        gap(r,6);
        r.addView(icon(R.drawable.ic_arrow,muted,18));
        tap(r,open);
        box.addView(r,size(MATCH_PARENT,WRAP_CONTENT));
    }
    EditText field(String hint, String value, boolean number) {
        EditText v = new EditText(this);
        v.setSingleLine();
        v.setTextSize(15);
        v.setTextColor(ink);
        v.setHintTextColor(muted);
        v.setBackground(shape(surface,16,true));
        v.setHint(hint);
        v.setContentDescription(hint);
        v.setInputType(number ? InputType.TYPE_CLASS_NUMBER :
                InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        v.setText(value);
        v.setMinimumHeight(dp(50));
        return pad(v,14,12);
    }
    TextView button(String title,Runnable click) {
        TextView v = pad(text(title,16,onPrimary,true),16,15);
        v.setGravity(Gravity.CENTER);
        v.setBackground(shape(primary,28,false));
        tap(v,click);
        return v;
    }
    LinearLayout scroll(LinearLayout base) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = pad(col(),widthDp<360?12:wide?24:18,12);
        scroll.addView(content,new ScrollView.LayoutParams(MATCH_PARENT,WRAP_CONTENT));
        grow(base,scroll);
        return content;
    }
    /** Keep a single scroll surface while giving wide windows two independent columns. */
    LinearLayout[] sections(LinearLayout host) {
        LinearLayout body=scroll(host);
        if (!wide) return new LinearLayout[]{body,body};
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setGravity(Gravity.TOP);
        LinearLayout left=col(), right=col();
        grow(body,left);
        gap(body,20);
        grow(body,right);
        return new LinearLayout[]{left,right};
    }
    void heading(LinearLayout parent,String title) {
        TextView t=text(title,expressive?20:18,ink,true);
        t.setPadding(dp(4),dp(6),dp(4),dp(12));
        parent.addView(t);
    }
    void toast(String message) { Toast.makeText(this,message,Toast.LENGTH_SHORT).show(); }
}
