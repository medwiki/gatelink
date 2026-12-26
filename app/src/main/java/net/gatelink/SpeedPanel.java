package net.gatelink;

import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import static android.view.ViewGroup.LayoutParams.*;

/** Numeric readings with no animation or redraw work for identical samples. */
final class SpeedPanel {
    private final TextView down,up;

    SpeedPanel(Screen s,LinearLayout parent) {
        LinearLayout body=s.card(parent);
        LinearLayout line=s.pad(s.row(),8,20);
        down=reading(s,line,R.drawable.ic_down,"Download",s.primary);
        View separator=new View(s);
        separator.setBackgroundColor(s.lineColor);
        line.addView(separator,s.size(1,52));
        up=reading(s,line,R.drawable.ic_up,"Upload",s.tertiary);
        body.addView(line,s.size(MATCH_PARENT,WRAP_CONTENT));
    }

    private static TextView reading(Screen s,LinearLayout line,int icon,String label,int color) {
        LinearLayout box=s.pad(s.col(),5,0);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView caption=s.text(label,14,s.muted,true);
        s.glyph(caption,icon,color,18);
        box.addView(caption,s.size(WRAP_CONTENT,WRAP_CONTENT));
        s.gap(box,8);
        LinearLayout value=s.row();
        value.setGravity(Gravity.CENTER);
        TextView number=s.text("0.00",24,s.ink,true);
        number.setFontFeatureSettings("tnum");
        number.setMaxLines(1);
        number.setGravity(Gravity.CENTER_VERTICAL);
        number.setAutoSizeTextTypeUniformWithConfiguration(12,s.expressive?25:22,1,TypedValue.COMPLEX_UNIT_SP);
        TextView unit=s.text("Mbps",12,s.muted,false);
        int half=(s.wide?Math.min(s.widthDp,1120)-68:s.widthDp-(s.widthDp<360?24:36))/(s.wide?4:2);
        number.setMaxWidth(Math.max(s.dp(56),s.dp(half-26)-(int)Math.ceil(unit.getPaint().measureText("Mbps"))));
        value.addView(number,new LinearLayout.LayoutParams(WRAP_CONTENT,s.dp(34)));
        s.gap(value,4);
        value.addView(unit);
        box.addView(value);
        s.grow(line,box);
        return number;
    }

    void set(Speed rate) {
        if (!rate.down.contentEquals(down.getText())) down.setText(rate.down);
        if (!rate.up.contentEquals(up.getText())) up.setText(rate.up);
    }
}
