package it.cpeb.teslaa.accessibility;

import java.text.Normalizer;
import java.util.Locale;

final class AaAccessibilityLabels {
    private static final java.util.regex.Pattern WHITESPACE = java.util.regex.Pattern.compile("[\\p{Z}\\s]+");
    private static final java.util.regex.Pattern ELLIPSIS = java.util.regex.Pattern.compile("(?:\\.{2,}|…)$");

    enum Kind {
        START,
        STOP,
        OVERFLOW
    }

    private AaAccessibilityLabels() {
    }

    static boolean matches(Kind kind, CharSequence textValue, CharSequence descriptionValue, String viewId) {
        String text = normalize(textValue);
        String description = normalize(descriptionValue);
        String id = viewId == null ? "" : viewId;
        switch (kind) {
            case START:
                return id.endsWith("/action_developer_head_unit_network_server") || label(text, "start head unit server", "запустити сервер головного пристрою") || label(description, "start head unit server", "запустити сервер головного пристрою");
            case STOP:
                return id.endsWith("/action_developer_head_unit_network_server_stop") || label(text, "stop head unit server", "зупинити сервер головного пристрою") || label(description, "stop head unit server", "зупинити сервер головного пристрою");
            case OVERFLOW:
                return java.util.Arrays.asList("more options", "more", "ще", "інші опції", "інші параметри", "більше опцій", "більше параметрів", "додаткові параметри", "більше").contains(description);
            default:
                throw new IncompatibleClassChangeError();
        }
    }

    private static String normalize(CharSequence value) {
        return value == null ? "" : WHITESPACE.matcher(Normalizer.normalize(value.toString(), Normalizer.Form.NFKC)).replaceAll(" ").trim().toLowerCase(Locale.ROOT).replace('\u2019', '\'');
    }

    private static boolean label(String value, String english, String ukrainian) {
        if (value.equals(english) || value.equals(ukrainian)) {
            return true;
        }
        if (!value.endsWith("..") && !value.endsWith("…")) {
            return false;
        }
        String prefix = ELLIPSIS.matcher(value).replaceFirst("").trim();
        if (prefix.length() < english.length() - 4 || !english.startsWith(prefix)) {
            return prefix.length() >= ukrainian.length() + (-4) && ukrainian.startsWith(prefix);
        }
        return true;
    }
}
