/*
 * Copyright 2026 eBlocker Open Source GmbH
 *
 * Licensed under the EUPL, Version 1.2 or - as soon they will be
 * approved by the European Commission - subsequent versions of the EUPL
 * (the "License"); You may not use this work except in compliance with
 * the License. You may obtain a copy of the License at:
 *
 *   https://joinup.ec.europa.eu/page/eupl-text-11-12
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
 * implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package org.eblocker.server.icap.filter.easylist;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Evaluates uBlock Origin and AdGuard preprocessor directives ({@code !#if}, {@code !#else}, {@code !#endif})
 * for an ICAP network proxy environment so platform-specific or unsupported conditional blocks
 * (such as {@code env_mobile}, {@code env_safari}, {@code cap_html_filtering}, {@code ext_devbuild})
 * are not blindly activated.
 */
public class EasyListPreprocessor {

    private static final Set<String> TRUE_TOKENS = Set.of(
            "true",
            "ext_ublock",
            "ublock",
            "adguard",
            "adguard_ext_chromium",
            "env_chromium"
    );

    private static final Set<String> FALSE_TOKENS = Set.of(
            "false",
            "env_mobile",
            "env_firefox",
            "env_safari",
            "env_edge",
            "env_mv3",
            "ext_abp",
            "ext_ubol",
            "ext_devbuild",
            "cap_html_filtering",
            "cap_user_stylesheet",
            "cap_ipaddress",
            "adguard_app_android",
            "adguard_app_ios",
            "adguard_app_mac",
            "adguard_app_windows",
            "adguard_ext_android_cb",
            "adguard_ext_edge",
            "adguard_ext_firefox",
            "adguard_ext_opera",
            "adguard_ext_safari"
    );

    private static final class Frame {
        final boolean parentActive;
        boolean currentBranchActive;
        boolean elseSeen;

        Frame(boolean parentActive, boolean conditionMet) {
            this.parentActive = parentActive;
            this.currentBranchActive = parentActive && conditionMet;
        }
    }

    private final Deque<Frame> stack = new ArrayDeque<>();

    public void reset() {
        stack.clear();
    }

    /**
     * Processes a single line through the preprocessor state machine.
     *
     * @return {@code true} if the line should be passed to the rule parser, {@code false} if it is a
     *         preprocessor directive or inside an inactive conditional branch.
     */
    public boolean shouldProcessLine(String rawLine) {
        if (rawLine == null) {
            return false;
        }
        String trimmed = rawLine.trim();
        if (trimmed.startsWith("!#")) {
            if (trimmed.startsWith("!#if ") || trimmed.startsWith("!#if\t")) {
                String expr = trimmed.substring(4).trim();
                boolean parentActive = isActive();
                boolean cond = parentActive && evaluateCondition(expr);
                stack.push(new Frame(parentActive, cond));
                return false;
            }
            if (trimmed.equals("!#else")) {
                if (!stack.isEmpty()) {
                    Frame top = stack.peek();
                    if (!top.elseSeen) {
                        top.elseSeen = true;
                        top.currentBranchActive = top.parentActive && !top.currentBranchActive;
                    } else {
                        top.currentBranchActive = false;
                    }
                }
                return false;
            }
            if (trimmed.equals("!#endif")) {
                if (!stack.isEmpty()) {
                    stack.pop();
                }
                return false;
            }
            // Other directives (!#include, !#safari_cb_affinity, !#diff_path, etc.) are not rules
            return false;
        }
        return isActive();
    }

    public boolean isActive() {
        return stack.isEmpty() || stack.peek().currentBranchActive;
    }

    public List<String> preprocess(List<String> lines) {
        reset();
        List<String> result = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (shouldProcessLine(line)) {
                result.add(line);
            }
        }
        return result;
    }

    public static boolean evaluateCondition(String expression) {
        if (expression == null || expression.isBlank()) {
            return false;
        }
        return new ExprParser(expression).parseOr();
    }

    private static final class ExprParser {
        private final String input;
        private int pos;

        ExprParser(String input) {
            this.input = input;
            this.pos = 0;
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }

        boolean parseOr() {
            boolean left = parseAnd();
            while (true) {
                skipWhitespace();
                if (pos + 1 < input.length() && input.charAt(pos) == '|' && input.charAt(pos + 1) == '|') {
                    pos += 2;
                    boolean right = parseAnd();
                    left = left || right;
                } else {
                    break;
                }
            }
            return left;
        }

        boolean parseAnd() {
            boolean left = parseUnary();
            while (true) {
                skipWhitespace();
                if (pos + 1 < input.length() && input.charAt(pos) == '&' && input.charAt(pos + 1) == '&') {
                    pos += 2;
                    boolean right = parseUnary();
                    left = left && right;
                } else {
                    break;
                }
            }
            return left;
        }

        boolean parseUnary() {
            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == '!') {
                pos++;
                return !parseUnary();
            }
            return parsePrimary();
        }

        boolean parsePrimary() {
            skipWhitespace();
            if (pos >= input.length()) {
                return false;
            }
            if (input.charAt(pos) == '(') {
                pos++;
                boolean val = parseOr();
                skipWhitespace();
                if (pos < input.length() && input.charAt(pos) == ')') {
                    pos++;
                }
                return val;
            }
            int start = pos;
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') {
                    pos++;
                } else {
                    break;
                }
            }
            if (pos == start) {
                pos++;
                return false;
            }
            String token = input.substring(start, pos).toLowerCase(Locale.ROOT);
            if (TRUE_TOKENS.contains(token)) {
                return true;
            }
            if (FALSE_TOKENS.contains(token)) {
                return false;
            }
            // Unknown condition token: fail closed (false) so unknown platform-specific blocks don't overblock
            return false;
        }
    }
}
