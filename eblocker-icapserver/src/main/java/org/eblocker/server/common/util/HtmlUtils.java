/*
 * Copyright 2020 eBlocker Open Source UG (haftungsbeschraenkt)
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
package org.eblocker.server.common.util;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public class HtmlUtils {
    private static final String BODY_END_TAG = "</body>";
    private static final String HTML_END_TAG = "</html>";
    private static final StringReplacer REPLACER;

    static {
        REPLACER = new StringReplacer();
        generateLowerUppercaseVariants(BODY_END_TAG).forEach(s -> REPLACER.add(s, ""));
        generateLowerUppercaseVariants(HTML_END_TAG).forEach(s -> REPLACER.add(s, ""));
    }

    private HtmlUtils() {
    }

    /**
     * Inserts the inlay fragment at the end of the &lt;body&gt; content.
     * <p>
     * end-of-body may be implicit as a closing tag may be omitted and correctly doing so requires parsing the dom.
     * To avoid this it is assumed it is closed by (in that order):
     * <ul>
     * <li>explicit: &lt;/body&gt;</li>
     * <li>implicit: &lt;/html&gt;</li>
     * <li>implicit by end-of-file</li>
     * </ul>
     * <p>
     * More details on omitting closing body and html tags:
     * <ul>
     * <li>https://developer.mozilla.org/en-US/docs/Web/HTML/Element/body</li>
     * <li>https://developer.mozilla.org/en-US/docs/Web/HTML/Element/html</li>
     * </ul>
     */
    public static String insertBeforeBodyEnd(String html, String inlay) {
        StringBuilder sb = new StringBuilder(html);
        insertBeforeBodyEnd(sb, inlay);
        return sb.toString();
    }

    /**
     * Inserts the inlay fragment at the end of the &lt;body&gt; content.
     * <p>
     * end-of-body may be implicit as a closing tag may be omitted and correctly doing so requires parsing the dom.
     * To avoid this it is assumed it is closed by (in that order):
     * <ul>
     * <li>explicit: &lt;/body&gt;</li>
     * <li>implicit: &lt;/html&gt;</li>
     * </ul>
     * <p>
     * More details on omitting closing body and html tags:
     * <ul>
     * <li>https://developer.mozilla.org/en-US/docs/Web/HTML/Element/body</li>
     * <li>https://developer.mozilla.org/en-US/docs/Web/HTML/Element/html</li>
     * </ul>
     */
    public static void insertBeforeBodyEnd(StringBuilder html, String inlay) {
        int position = findLastMatch(html);
        if (position != -1) {
            html.insert(position, inlay);
        }
    }

    /**
     * Inserts the inlay fragment immediately after the opening {@code <head...>} tag so that
     * anti-adblock scriptlets execute before any page scripts and cosmetic CSS applies before
     * first paint. Falls back to {@link #insertBeforeBodyEnd(StringBuilder, String)} when no
     * {@code <head>} element is present.
     */
    public static String insertAfterHeadStart(String html, String inlay) {
        StringBuilder sb = new StringBuilder(html);
        insertAfterHeadStart(sb, inlay);
        return sb.toString();
    }

    public static void insertAfterHeadStart(StringBuilder html, String inlay) {
        if (inlay == null || inlay.isEmpty() || html == null) {
            return;
        }
        int insertPos = findHeadStartInsertPosition(html);
        if (insertPos != -1) {
            html.insert(insertPos, inlay);
        } else {
            insertBeforeBodyEnd(html, inlay);
        }
    }

    private static int findHeadStartInsertPosition(CharSequence html) {
        int len = html.length();
        for (int i = 0; i + 5 < len; i++) {
            if (html.charAt(i) != '<') {
                continue;
            }
            char c1 = html.charAt(i + 1);
            char c2 = html.charAt(i + 2);
            char c3 = html.charAt(i + 3);
            char c4 = html.charAt(i + 4);
            if ((c1 == 'h' || c1 == 'H')
                    && (c2 == 'e' || c2 == 'E')
                    && (c3 == 'a' || c3 == 'A')
                    && (c4 == 'd' || c4 == 'D')) {
                char c5 = html.charAt(i + 5);
                if (c5 == '>') {
                    return i + 6;
                }
                if (Character.isWhitespace(c5) || c5 == '/') {
                    for (int j = i + 6; j < len; j++) {
                        if (html.charAt(j) == '>') {
                            return j + 1;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static int findLastMatch(CharSequence html) {
        Integer lastBodyIndex = null;
        Integer lastHtmlIndex = null;
        for (StringReplacer.Match match : REPLACER.findAll(html)) {
            if (BODY_END_TAG.equalsIgnoreCase(match.getTarget())) {
                lastBodyIndex = match.getStartIndex();
            } else {
                lastHtmlIndex = match.getStartIndex();
            }
        }
        if (lastBodyIndex != null) {
            return lastBodyIndex;
        }
        if (lastHtmlIndex != null) {
            return lastHtmlIndex;
        }
        return -1;
    }

    private static final Pattern SCRIPT_SRC_ATTR_PATTERN = Pattern.compile("(?i)(?:^|\\s)src\\s*=");

    /**
     * Strips inline {@code <script>...</script>} blocks (those without a {@code src=} attribute)
     * whose text body matches any of the supplied patterns. Used to enforce uBlock Origin
     * {@code ##^script:has-text(...)} HTML filters and {@code ##+js(rmnt, script, ...)} rules
     * server-side before the browser parses and executes synchronous inline scripts.
     *
     * @return the number of inline {@code <script>} elements removed
     */
    public static int stripMatchingInlineScripts(StringBuilder html, List<Pattern> patterns) {
        if (html == null || html.length() < 17 || patterns == null || patterns.isEmpty()) {
            return 0;
        }
        int stripped = 0;
        int i = 0;
        while (i + 7 < html.length()) {
            int openStart = findScriptOpenTag(html, i);
            if (openStart < 0) {
                break;
            }
            int openEnd = findTagEnd(html, openStart + 7);
            if (openEnd < 0) {
                break;
            }
            if (openEnd > openStart + 7 && html.charAt(openEnd - 1) == '/') {
                i = openEnd + 1;
                continue;
            }
            int closeStart = findScriptCloseTag(html, openEnd + 1);
            if (closeStart < 0) {
                break;
            }
            int closeEnd = html.indexOf(">", closeStart + 8);
            if (closeEnd < 0) {
                break;
            }

            String openAttrs = html.substring(openStart + 7, openEnd);
            boolean hasSrcAttr = !openAttrs.isEmpty() && SCRIPT_SRC_ATTR_PATTERN.matcher(openAttrs).find();
            if (!hasSrcAttr && closeStart > openEnd + 1) {
                String body = html.substring(openEnd + 1, closeStart);
                boolean matched = false;
                for (Pattern p : patterns) {
                    if (p != null && p.matcher(body).find()) {
                        matched = true;
                        break;
                    }
                }
                if (matched) {
                    html.delete(openStart, closeEnd + 1);
                    stripped++;
                    i = openStart;
                    continue;
                }
            }
            i = closeEnd + 1;
        }
        return stripped;
    }

    private static int findScriptOpenTag(CharSequence html, int from) {
        int len = html.length();
        for (int i = from; i + 7 < len; i++) {
            if (html.charAt(i) != '<') {
                continue;
            }
            char c1 = html.charAt(i + 1);
            char c2 = html.charAt(i + 2);
            char c3 = html.charAt(i + 3);
            char c4 = html.charAt(i + 4);
            char c5 = html.charAt(i + 5);
            char c6 = html.charAt(i + 6);
            if ((c1 == 's' || c1 == 'S')
                    && (c2 == 'c' || c2 == 'C')
                    && (c3 == 'r' || c3 == 'R')
                    && (c4 == 'i' || c4 == 'I')
                    && (c5 == 'p' || c5 == 'P')
                    && (c6 == 't' || c6 == 'T')) {
                char c7 = html.charAt(i + 7);
                if (c7 == '>' || c7 == '/' || Character.isWhitespace(c7)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int findTagEnd(CharSequence html, int from) {
        int len = html.length();
        char quote = 0;
        for (int i = from; i < len; i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int findScriptCloseTag(CharSequence html, int from) {
        int len = html.length();
        for (int i = from; i + 8 < len; i++) {
            if (html.charAt(i) != '<' || html.charAt(i + 1) != '/') {
                continue;
            }
            char c2 = html.charAt(i + 2);
            char c3 = html.charAt(i + 3);
            char c4 = html.charAt(i + 4);
            char c5 = html.charAt(i + 5);
            char c6 = html.charAt(i + 6);
            char c7 = html.charAt(i + 7);
            if ((c2 == 's' || c2 == 'S')
                    && (c3 == 'c' || c3 == 'C')
                    && (c4 == 'r' || c4 == 'R')
                    && (c5 == 'i' || c5 == 'I')
                    && (c6 == 'p' || c6 == 'P')
                    && (c7 == 't' || c7 == 'T')) {
                char c8 = html.charAt(i + 8);
                if (c8 == '>' || Character.isWhitespace(c8)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static Collection<String> generateLowerUppercaseVariants(String s) {
        int n = 1 << s.length();
        Set<String> out = new HashSet<>(n);
        char[] variant = new char[s.length()];
        for (int i = 0; i < n; ++i) {
            for (int j = 0; j < s.length(); ++j) {
                int bit = 1 << j;
                boolean upperCase = (i & bit) == bit;
                variant[j] = upperCase ? Character.toUpperCase(s.charAt(j)) : Character.toLowerCase(s.charAt(j));
            }
            out.add(new String(variant, 0, s.length()));
        }
        return out;
    }
}
