package dev.ubuntuvm.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;

final class VmUi {
    private VmUi() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable roundedShape(Context context, int colorRes, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(context, radiusDp));
        shape.setColor(context.getColor(colorRes));
        return shape;
    }

    static RippleDrawable roundedRipple(Context context, int colorRes, int radiusDp, int highlight) {
        return new RippleDrawable(ColorStateList.valueOf(highlight),
                roundedShape(context, colorRes, radiusDp), null);
    }

    static RippleDrawable floatingControlBackground(Context context) {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xD82A222E);
        circle.setStroke(dp(context, 1), 0x66FFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(0x40FFB08A), circle, null);
    }

    static ImageButton floatingControlButton(Context context, int iconRes, int descriptionRes) {
        ImageButton button = new ImageButton(context);
        button.setImageResource(iconRes);
        button.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.vm_panel_text)));
        button.setContentDescription(context.getText(descriptionRes));
        button.setTooltipText(context.getText(descriptionRes));
        button.setBackground(floatingControlBackground(context));
        return button;
    }

    static MaterialCardView surfaceCard(Context context) {
        MaterialCardView card = new MaterialCardView(context);
        card.setCardBackgroundColor(context.getColor(R.color.vm_panel_surface));
        card.setRadius(dp(context, 16));
        card.setCardElevation(0);
        card.setStrokeWidth(dp(context, 1));
        card.setStrokeColor(0x33FFFFFF);
        return card;
    }

    static View divider(Context context, int startInsetDp) {
        View line = new View(context);
        line.setBackgroundColor(0x1FFFFFFF);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, Math.max(1, dp(context, 1)));
        params.setMarginStart(dp(context, startInsetDp));
        line.setLayoutParams(params);
        return line;
    }

    static TextView sectionLabel(Context context, int titleRes) {
        TextView heading = new TextView(context);
        heading.setText(titleRes);
        heading.setTextSize(12);
        heading.setAllCaps(true);
        heading.setLetterSpacing(0.08f);
        heading.setTextColor(context.getColor(R.color.vm_panel_secondary));
        heading.setAccessibilityHeading(true);
        return heading;
    }

    static Chip choiceChip(Context context, CharSequence label) {
        Chip chip = new Chip(context);
        chip.setText(label);
        chip.setCheckable(true);
        chip.setClickable(true);
        chip.setEnsureMinTouchTargetSize(false);
        chip.setChipCornerRadius(dp(context, 12));
        chip.setChipBackgroundColor(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{context.getColor(R.color.vm_accent), context.getColor(R.color.vm_panel_surface_high)}));
        chip.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{context.getColor(R.color.vm_accent_ink), context.getColor(R.color.vm_panel_text)}));
        chip.setChipStrokeWidth(dp(context, 1));
        chip.setChipStrokeColor(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{context.getColor(R.color.vm_accent), context.getColor(R.color.vm_panel_outline)}));
        chip.setCheckedIconVisible(false);
        return chip;
    }
}
