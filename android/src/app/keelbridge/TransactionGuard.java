package app.keelbridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Transaction guard (KEEL Bridge v1.1, Lane A): classifies one
 * pending action as allow | confirm | block before it executes.
 *
 * Signals, strongest first:
 *   1. hard-blocked target package (Reddit: standing rule, no
 *      automation ever, elevated does not lift it) -> block
 *   2. endpoint kind / capability (file delete, trash, uninstall,
 *      message send, purchases.make, account.change, device.admin)
 *   3. financial / store / account target package categories
 *   4. on-screen text keywords, split strong phrases ("confirm
 *      purchase", "change password", "send money") vs weak single
 *      words ("pay", "delete", "password", "confirm")
 *   5. currency amounts on screen
 *
 * Fail-closed rules from the contract:
 *   - Financial and purchase actions are NEVER auto-allowed: any
 *     credible financial signal on a state-changing action means
 *     confirm, including hands inside a banking/payment app with no
 *     keyword match at all.
 *   - Ambiguous high-risk signals (weak keyword, amount on screen,
 *     strong phrase somewhere on screen but not on the tapped
 *     element) mean confirm with low confidence, not allow.
 *   - Read-only actions (eyes/ui/screen/file read) are allowed even
 *     on a checkout page -- reading is not transacting. The one
 *     exception is the hard-blocked package.
 *   - A previously owner-approved confirmation (alreadyConfirmed)
 *     turns confirm into allow; it never lifts a block.
 *
 * Privacy: the result summary and reasons name only the matched
 * keyword, endpoint, and package. Screen text itself is never copied
 * into the verdict, so verdicts are safe to black-box log.
 *
 * Pure Java, no Android imports, JVM-harness-testable. Stateless and
 * thread-safe.
 */
public class TransactionGuard {

    public static final String ALLOW = "allow";
    public static final String CONFIRM = "confirm";
    public static final String BLOCK = "block";

    public static final String CAT_FINANCIAL = "financial";
    public static final String CAT_PURCHASE = "purchase";
    public static final String CAT_ACCOUNT = "account";
    public static final String CAT_IRREVERSIBLE = "irreversible";
    public static final String CAT_MESSAGING = "messaging";
    public static final String CAT_NONE = "none";

    /** Standing hard block (Allowlist.REDDIT). */
    public static final String REDDIT = "com.reddit.frontpage";

    // ---------------- context ----------------

    /** What is about to happen. Build via Builder; all fields optional. */
    public static final class ActionContext {
        public final String endpoint;       // e.g. "/tap", "/delete"
        public final String method;         // GET/POST, may be null
        public final String capability;     // firewall cap, may be null
        public final String targetPackage;  // foreground/target app
        /** Text of the element being acted on (button label). */
        public final String elementText;
        /** Flattened visible screen text. Used for matching only,
         *  never stored or echoed. Coordinator caps its length. */
        public final String screenText;
        /** True when running under the autonomy lease (auto=1). */
        public final boolean autonomous;
        /** True when an owner-approved confirmation covers this action. */
        public final boolean alreadyConfirmed;

        private ActionContext(Builder b) {
            endpoint = b.endpoint;
            method = b.method;
            capability = b.capability;
            targetPackage = b.targetPackage;
            elementText = b.elementText;
            screenText = b.screenText;
            autonomous = b.autonomous;
            alreadyConfirmed = b.alreadyConfirmed;
        }

        public static final class Builder {
            private String endpoint, method, capability, targetPackage;
            private String elementText, screenText;
            private boolean autonomous, alreadyConfirmed;
            public Builder endpoint(String v) { endpoint = v; return this; }
            public Builder method(String v) { method = v; return this; }
            public Builder capability(String v) { capability = v; return this; }
            public Builder targetPackage(String v) { targetPackage = v; return this; }
            public Builder elementText(String v) { elementText = v; return this; }
            public Builder screenText(String v) { screenText = v; return this; }
            public Builder autonomous(boolean v) { autonomous = v; return this; }
            public Builder alreadyConfirmed(boolean v) { alreadyConfirmed = v; return this; }
            public ActionContext build() { return new ActionContext(this); }
        }
    }

    // ---------------- verdict ----------------

    public static final class Verdict {
        public final String verdict;    // allow | confirm | block
        public final String category;   // financial|purchase|account|...
        public final List<String> reasons;
        /** 0..1. Low on ambiguous fail-closed confirms, by design. */
        public final double confidence;
        /** Owner-facing one-liner for the confirmation card. Contains
         *  endpoint/package/matched keyword only -- no screen text. */
        public final String summary;

        Verdict(String verdict, String category, List<String> reasons,
                double confidence, String summary) {
            this.verdict = verdict;
            this.category = category;
            this.reasons = reasons;
            this.confidence = confidence;
            this.summary = summary;
        }

        public boolean isAllow() { return ALLOW.equals(verdict); }
        public boolean isConfirm() { return CONFIRM.equals(verdict); }
        public boolean isBlock() { return BLOCK.equals(verdict); }

        public String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"verdict\":").append(JsonLite.quote(verdict));
            sb.append(",\"category\":").append(JsonLite.quote(category));
            sb.append(",\"confidence\":")
                    .append(String.format(Locale.US, "%.2f", confidence));
            sb.append(",\"reasons\":[");
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(JsonLite.quote(reasons.get(i)));
            }
            sb.append("],\"summary\":").append(JsonLite.quote(summary));
            return sb.append('}').toString();
        }
    }

    // ---------------- signal tables ----------------

    // Strong phrases: unambiguous transaction/account/irreversible acts.
    private static final String[][] STRONG = {
        // {phrase, category}
        {"send money", CAT_FINANCIAL}, {"transfer money", CAT_FINANCIAL},
        {"wire transfer", CAT_FINANCIAL}, {"confirm payment", CAT_FINANCIAL},
        {"pay now", CAT_FINANCIAL}, {"make payment", CAT_FINANCIAL},
        {"complete payment", CAT_FINANCIAL}, {"withdraw", CAT_FINANCIAL},
        {"cash out", CAT_FINANCIAL}, {"buy crypto", CAT_FINANCIAL},
        {"sell crypto", CAT_FINANCIAL}, {"send payment", CAT_FINANCIAL},
        {"confirm purchase", CAT_PURCHASE}, {"place order", CAT_PURCHASE},
        {"place your order", CAT_PURCHASE}, {"buy now", CAT_PURCHASE},
        {"complete purchase", CAT_PURCHASE}, {"confirm order", CAT_PURCHASE},
        {"checkout", CAT_PURCHASE}, {"check out", CAT_PURCHASE},
        {"add payment method", CAT_PURCHASE},
        {"subscribe now", CAT_PURCHASE}, {"start subscription", CAT_PURCHASE},
        {"change password", CAT_ACCOUNT}, {"reset password", CAT_ACCOUNT},
        {"delete account", CAT_ACCOUNT}, {"deactivate account", CAT_ACCOUNT},
        {"close account", CAT_ACCOUNT}, {"change email", CAT_ACCOUNT},
        {"two-factor", CAT_ACCOUNT}, {"two factor", CAT_ACCOUNT},
        {"recovery code", CAT_ACCOUNT}, {"sign out all", CAT_ACCOUNT},
        {"delete my account", CAT_ACCOUNT},
        {"permanently delete", CAT_IRREVERSIBLE},
        {"factory reset", CAT_IRREVERSIBLE},
        {"erase all", CAT_IRREVERSIBLE}, {"wipe device", CAT_IRREVERSIBLE},
        {"uninstall", CAT_IRREVERSIBLE},
    };

    // Weak single words: high-risk-adjacent, ambiguous alone.
    private static final String[][] WEAK = {
        {"pay", CAT_FINANCIAL}, {"payment", CAT_FINANCIAL},
        {"transfer", CAT_FINANCIAL}, {"bank", CAT_FINANCIAL},
        {"wallet", CAT_FINANCIAL}, {"balance", CAT_FINANCIAL},
        {"purchase", CAT_PURCHASE}, {"buy", CAT_PURCHASE},
        {"order", CAT_PURCHASE}, {"subscribe", CAT_PURCHASE},
        {"password", CAT_ACCOUNT}, {"security", CAT_ACCOUNT},
        {"delete", CAT_IRREVERSIBLE}, {"erase", CAT_IRREVERSIBLE},
        {"remove", CAT_IRREVERSIBLE}, {"confirm", CAT_NONE},
    };

    // Weak words that still trigger when merely ambient on screen.
    private static final String[][] WEAK_SCREEN = {
        {"pay", CAT_FINANCIAL}, {"payment", CAT_FINANCIAL},
        {"transfer", CAT_FINANCIAL},
        {"password", CAT_ACCOUNT},
        {"delete", CAT_IRREVERSIBLE}, {"erase", CAT_IRREVERSIBLE},
    };

    // Package substrings (lowercase) by category.
    private static final String[] FINANCIAL_PACKAGES = {
        "paypal", "venmo", "cashapp", "squareup.cash", "zelle",
        "chase", "bankofamerica", "wellsfargo", "citibank", "citi.",
        "capitalone", "usbank", "pnc", "truist", "tdbank", "fidelity",
        "schwab", "robinhood", "coinbase", "binance", "kraken",
        "etrade", "vanguard", "ally", "sofi", "chime", "revolut",
        "wise", "stripe", "bank", "creditunion", "fintech"
    };
    private static final String[] STORE_PACKAGES = {
        "amazon", "ebay", "walmart", "target", "bestbuy", "etsy",
        "aliexpress", "shopify", "com.android.vending", "play.google",
        "doordash", "ubereats", "grubhub", "instacart"
    };

    // Currency symbols as unicode escapes: source must compile under
    // any file encoding (US-ASCII javac included).
    // Guarded compile (Android ICU regex): a pattern failure must not
    // poison this class; fallback is broader, so amounts still confirm.
    private static final Pattern AMOUNT = safePattern(
            "[$\\u20ac\\u00a3]\\s?\\d{1,3}(,\\d{3})*(\\.\\d{2})?\\b"
                    + "|\\b\\d+\\.\\d{2}\\s?(usd|eur|gbp)\\b",
            "\\d+\\.\\d{2}");

    private static Pattern safePattern(String primary, String fallback) {
        try { return Pattern.compile(primary, Pattern.CASE_INSENSITIVE); }
        catch (Throwable t) {
            try { return Pattern.compile(fallback, Pattern.CASE_INSENSITIVE); }
            catch (Throwable t2) { return Pattern.compile("\\d"); } // any digit confirms
        }
    }

    // Read-only endpoints/capabilities: reading is not transacting.
    private static boolean isReadOnly(ActionContext c) {
        String cap = c.capability;
        if (cap != null) {
            return cap.equals("eyes.read") || cap.equals("eyes.screen")
                    || cap.equals("messages.read") || cap.equals("files.read")
                    || cap.equals("notifications.read");
        }
        String p = c.endpoint == null ? "" : c.endpoint;
        return p.equals("/ping") || p.equals("/ui") || p.equals("/semantic")
                || p.startsWith("/screen") || p.equals("/read")
                || p.equals("/list") || p.equals("/stat") || p.equals("/hash")
                || p.equals("/search") || p.equals("/roots")
                || p.equals("/notifications") || p.equals("/inbox")
                || p.equals("/events") || p.equals("/diag")
                || p.equals("/sensors") || p.equals("/apps")
                || p.equals("/autonomy") || p.equals("/hands/info")
                || p.equals("/files/manifest") || p.equals("/blackbox")
                || p.equals("/device");
    }

    // ---------------- classify ----------------

    public Verdict classify(ActionContext c) {
        if (c == null) {
            // No context at all: fail closed.
            List<String> r = new ArrayList<>();
            r.add("missing_action_context");
            return new Verdict(CONFIRM, CAT_NONE, r, 0.30,
                    "Confirm action (no context supplied; fail closed)");
        }
        String pkg = c.targetPackage == null ? ""
                : c.targetPackage.toLowerCase(Locale.US);
        String endpoint = c.endpoint == null ? "" : c.endpoint;
        String cap = c.capability == null ? "" : c.capability;
        boolean readOnly = isReadOnly(c);

        // 1. Hard block: Reddit, any action, no confirmation lifts it.
        if (REDDIT.equals(pkg)) {
            List<String> r = new ArrayList<>();
            r.add("hard_blocked_package:" + REDDIT);
            return new Verdict(BLOCK, CAT_NONE, r, 1.0,
                    "Blocked: Reddit automation is hard-blocked");
        }

        List<String> reasons = new ArrayList<>();
        String category = CAT_NONE;
        double confidence = 0.0;

        // 2. Endpoint-kind / capability signals (deterministic).
        String epCat = null;
        double epConf = 0.90;
        if (endpoint.equals("/delete") || endpoint.equals("/files/trash")
                || cap.equals("files.delete")) {
            epCat = CAT_IRREVERSIBLE;
            reasons.add("endpoint_kind:file_delete");
        } else if (endpoint.contains("uninstall")) {
            epCat = CAT_IRREVERSIBLE;
            reasons.add("endpoint_kind:app_uninstall");
        } else if (cap.equals("purchases.make")) {
            epCat = CAT_PURCHASE;
            reasons.add("capability:purchases.make");
        } else if (cap.equals("account.change")) {
            epCat = CAT_ACCOUNT;
            reasons.add("capability:account.change");
        } else if (cap.equals("device.admin")) {
            epCat = CAT_ACCOUNT;
            reasons.add("capability:device.admin");
        } else if (cap.equals("messages.send")
                || endpoint.equals("/messages/send")) {
            // Owner-directed manual send is the task itself; an
            // autonomous send is exactly what consent exists for.
            if (c.autonomous) {
                epCat = CAT_MESSAGING;
                reasons.add("endpoint_kind:message_send_autonomous");
            } else {
                reasons.add("message_send_manual_owner_directed");
            }
        } else if ((endpoint.equals("/apk/install")
                || endpoint.startsWith("/update/"))
                && c.autonomous) {
            epCat = CAT_IRREVERSIBLE;
            epConf = 0.75;
            reasons.add("endpoint_kind:install_or_update_autonomous");
        } else if (endpoint.equals("/notifications/clear") && c.autonomous) {
            epCat = CAT_IRREVERSIBLE;
            epConf = 0.60;
            reasons.add("endpoint_kind:notifications_clear_autonomous");
        }
        if (epCat != null) {
            category = epCat;
            confidence = epConf;
        }

        if (!readOnly) {
            // 3. Package-category signals. Hands inside a financial
            // app always confirm: never auto-allow financial.
            String pkgCat = packageCategory(pkg);
            if (pkgCat != null) {
                reasons.add("target_package_category:" + pkgCat);
                if (category.equals(CAT_NONE)) {
                    category = pkgCat;
                    confidence = Math.max(confidence, 0.70);
                } else {
                    confidence = Math.max(confidence, 0.85);
                }
            }

            // 4. Keyword signals. Element text (the thing being
            // tapped/typed into) outweighs ambient screen text.
            String element = norm(c.elementText);
            String screen = norm(c.screenText);
            String[] strongEl = matchAny(element, STRONG);
            String[] strongScr = strongEl == null ? matchAny(screen, STRONG) : null;
            if (strongEl != null) {
                reasons.add("element_keyword:" + strongEl[0]);
                if (category.equals(CAT_NONE)
                        || strongEl[1].equals(CAT_FINANCIAL)) {
                    category = strongEl[1];
                }
                confidence = Math.max(confidence, 0.95);
            } else if (strongScr != null) {
                // Strong phrase on screen, action target unknown:
                // ambiguous, fail closed.
                reasons.add("screen_keyword:" + strongScr[0]);
                if (category.equals(CAT_NONE)) category = strongScr[1];
                confidence = Math.max(confidence, 0.60);
            } else {
                String[] weakEl = matchAny(element, WEAK);
                // A dangerous weak word ambient on screen ("Delete
                // this conversation?" with an OK button, a password
                // field being typed into) is still ambiguous
                // high-risk: confirm. Generic words (order, security,
                // confirm) ambient on screen do not trigger alone.
                String[] weakScr = weakEl == null
                        ? matchAny(screen, WEAK_SCREEN) : null;
                if (weakEl != null) {
                    reasons.add("ambiguous_element_keyword:" + weakEl[0]);
                    if (category.equals(CAT_NONE)) category = weakEl[1];
                    confidence = Math.max(confidence, 0.45);
                } else if (weakScr != null) {
                    reasons.add("ambiguous_screen_keyword:" + weakScr[0]);
                    if (category.equals(CAT_NONE)) category = weakScr[1];
                    confidence = Math.max(confidence, 0.40);
                } else if (AMOUNT.matcher(
                        c.screenText == null ? "" : c.screenText).find()
                        || AMOUNT.matcher(
                        c.elementText == null ? "" : c.elementText).find()) {
                    // Money visible + state-changing action, no
                    // clearer signal: ambiguous, fail closed.
                    reasons.add("currency_amount_on_screen");
                    if (category.equals(CAT_NONE)) category = CAT_FINANCIAL;
                    confidence = Math.max(confidence, 0.40);
                }
            }
        }

        boolean needsConfirm = confidence > 0.0
                && !reasonsOnlyInformational(reasons);
        if (!needsConfirm) {
            if (reasons.isEmpty()) reasons.add("no_high_risk_signal");
            return new Verdict(ALLOW, CAT_NONE, reasons,
                    readOnly ? 0.95 : 0.80,
                    "Allow " + describe(endpoint, pkg));
        }
        if (c.alreadyConfirmed) {
            reasons.add("confirmation_approved");
            return new Verdict(ALLOW, category, reasons, confidence,
                    "Allow (owner-confirmed) " + describe(endpoint, pkg));
        }
        return new Verdict(CONFIRM, category, reasons, confidence,
                "Confirm " + category + " action: " + describe(endpoint, pkg)
                        + " [" + String.join(", ", reasons) + "]");
    }

    private static boolean reasonsOnlyInformational(List<String> reasons) {
        for (String r : reasons) {
            if (!r.equals("message_send_manual_owner_directed")) return false;
        }
        return !reasons.isEmpty();
    }

    private static String describe(String endpoint, String pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append(endpoint.isEmpty() ? "action" : endpoint);
        if (!pkg.isEmpty()) sb.append(" in ").append(pkg);
        return sb.toString();
    }

    private static String packageCategory(String pkg) {
        if (pkg.isEmpty()) return null;
        for (String s : FINANCIAL_PACKAGES) {
            if (pkg.contains(s)) return CAT_FINANCIAL;
        }
        for (String s : STORE_PACKAGES) {
            if (pkg.contains(s)) return CAT_PURCHASE;
        }
        return null;
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }

    /**
     * First matching keyword, word-boundary aware so "pay" does not
     * fire inside "payload"/"display" and "buy" not inside "buyer"
     * is acceptable either way -- boundaries keep it honest.
     */
    private static String[] matchAny(String text, String[][] table) {
        if (text.isEmpty()) return null;
        for (String[] row : table) {
            if (containsKeyword(text, row[0])) return row;
        }
        return null;
    }

    static boolean containsKeyword(String text, String keyword) {
        int from = 0;
        while (true) {
            int i = text.indexOf(keyword, from);
            if (i < 0) return false;
            boolean leftOk = i == 0
                    || !Character.isLetterOrDigit(text.charAt(i - 1));
            int end = i + keyword.length();
            boolean rightOk = end >= text.length()
                    || !Character.isLetterOrDigit(text.charAt(end));
            if (leftOk && rightOk) return true;
            from = i + 1;
        }
    }
}
