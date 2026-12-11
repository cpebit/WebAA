package it.cpeb.teslaa.accessibility;

import android.view.accessibility.AccessibilityNodeInfo;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class HotspotAccessibilityTarget {
    private static final int LIMIT = 300;

    private HotspotAccessibilityTarget() {
    }

    static final class Selection {
        final AccessibilityNodeInfo action;
        final AccessibilityNodeInfo state;

        Selection(AccessibilityNodeInfo state, AccessibilityNodeInfo action) {
            this.state = state;
            this.action = action;
        }
    }

    static AccessibilityNodeInfo find(AccessibilityNodeInfo root) {
        Selection selected = select(root);
        if (selected == null) {
            return null;
        }
        return selected.state;
    }

    static Selection select(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes = nodes(root);
        if (nodes == null) {
            return null;
        }
        List<AccessibilityNodeInfo> labels = new ArrayList<>();
        for (AccessibilityNodeInfo node : nodes) {
            String id = node.getViewIdResourceName();
            if (eligible(node) && ("android:id/button1".equals(id) || "android:id/button2".equals(id)
                    || "android.widget.EditText".contentEquals(node.getClassName() == null ? "" : node.getClassName()))) return null;
            if (eligible(node) && (mainLabel(node.getText()) || mainLabel(node.getContentDescription()))) {
                labels.add(node);
            }
        }
        if (labels.isEmpty()) {
            return null;
        }
        AccessibilityNodeInfo result = null;
        for (AccessibilityNodeInfo label : labels) {
            AccessibilityNodeInfo candidate = findSwitch(label);
            if (candidate == null || (result != null && !result.equals(candidate))) {
                return null;
            }
            result = candidate;
        }
        AccessibilityNodeInfo action = actionFor(result);
        if (action == null) {
            return null;
        }
        return new Selection(result, action);
    }

    private static AccessibilityNodeInfo findSwitch(AccessibilityNodeInfo label) {
        List<AccessibilityNodeInfo> local;
        int depth = 0;
        for (AccessibilityNodeInfo region = label; region != null && depth < 4 && (local = nodes(region)) != null; region = region.getParent()) {
            AccessibilityNodeInfo result = null;
            for (AccessibilityNodeInfo node : local) {
                String id = node.getViewIdResourceName();
                if (eligible(node) && node.isCheckable() && ("android:id/switch_widget".equals(id) || "com.android.settings:id/switch_widget".equals(id) || mainLabel(node.getText()) || mainLabel(node.getContentDescription()))) {
                    if (result != null && !result.equals(node)) {
                        return null;
                    }
                    result = node;
                }
            }
            if (result != null) {
                return result;
            }
            depth++;
        }
        return null;
    }

    private static AccessibilityNodeInfo actionFor(AccessibilityNodeInfo state) {
        boolean trustedBar;
        if (!eligible(state)) {
            return null;
        }
        if (state.isClickable()) {
            return state;
        }
        int depth = 0;
        for (AccessibilityNodeInfo parent = state.getParent(); parent != null && depth < 4; parent = parent.getParent()) {
            CharSequence type = parent.getClassName();
            String id = parent.getViewIdResourceName();
            if ("com.android.settings.widget.SettingsMainSwitchBar".contentEquals(type == null ? "" : type)) {
                trustedBar = true;
            } else if ("com.android.settingslib.widget.MainSwitchBar".contentEquals(type != null ? type : "") || "com.android.settings:id/switch_bar".equals(id)) {
                trustedBar = true;
            } else {
                trustedBar = false;
            }
            if (eligible(parent) && parent.isClickable() && trustedBar) {
                return parent;
            }
            depth++;
        }
        return null;
    }

    private static boolean mainLabel(CharSequence value) {
        if (value == null) {
            return false;
        }
        String text = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace((char) 8208, '-').replace((char) 8209, '-').replaceAll("[\\p{Z}\\s]+", " ").trim();
        return text.equals("use wi-fi hotspot") || text.equals("використовувати точку доступу wi-fi");
    }

    static boolean clickIfStillNeeded(Selection target, boolean enable) {
        try {
            return target.state.refresh() && eligible(target.state) && target.state.isCheckable()
                    && target.state.isChecked() != enable
                    && target.action.refresh() && eligible(target.action) && target.action.isClickable()
                    && target.action.equals(actionFor(target.state))
                    && target.action.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (RuntimeException obsolete) { return false; }
    }

    private static boolean eligible(AccessibilityNodeInfo node) {
        return node != null && node.isEnabled() && node.isVisibleToUser() && node.getPackageName() != null && "com.android.settings".contentEquals(node.getPackageName());
    }

    private static List<AccessibilityNodeInfo> nodes(AccessibilityNodeInfo root) {
        if (!eligible(root)) {
            return null;
        }
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            if (result.size() >= 300) {
                return null;
            }
            AccessibilityNodeInfo node = queue.removeFirst();
            result.add(node);
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.addLast(child);
                }
            }
        }
        return result;
    }
}
