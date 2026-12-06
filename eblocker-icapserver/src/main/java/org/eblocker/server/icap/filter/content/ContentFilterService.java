/*
 * Copyright 2021 eBlocker Open Source UG (haftungsbeschraenkt)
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
package org.eblocker.server.icap.filter.content;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import org.eblocker.server.common.util.HtmlUtils;
import org.eblocker.server.icap.service.ScriptletService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Finds matching content filters (CSS element-hiding, anti-adblock scriptlets, and server-side
 * inline {@code <script>} stripping patterns) and creates HTML to inject at document start into
 * the web page.
 */
@Singleton
public class ContentFilterService {
    private static final Logger log = LoggerFactory.getLogger(ContentFilterService.class);
    private Cache<String, String> cache; // Map hostname[|ancestor] to injected HTML (nonce-free base form)
    private Cache<String, List<Pattern>> inlineScriptPatternCache;
    private ContentFilterList filterList = ContentFilterList.emptyList();
    private volatile DomainCosmeticIndex patternCosmeticIndex = DomainCosmeticIndex.EMPTY;
    private volatile boolean enabled = true;
    private final ScriptletService scriptletService;
    private final String elementHidingCss;

    @Inject
    public ContentFilterService(ScriptletService scriptletService,
                                @Named("contentFilter.elementHiding.css") String elementHidingCss,
                                @Named("contentFilter.cache.size") int cacheSize
    ) {
        this.scriptletService = scriptletService;
        this.elementHidingCss = elementHidingCss;
        cache = CacheBuilder.newBuilder().maximumSize(cacheSize).build();
        inlineScriptPatternCache = CacheBuilder.newBuilder().maximumSize(cacheSize).build();
    }

    private void clearCache() {
        cache.invalidateAll();
        inlineScriptPatternCache.invalidateAll();
    }

    public String getHtmlToInject(String hostname) {
        return getHtmlToInject(hostname, null, null);
    }

    public String getHtmlToInject(String hostname, String cspNonce) {
        return getHtmlToInject(hostname, null, cspNonce);
    }

    public String getHtmlToInject(String hostname, String ancestorHostname, String cspNonce) {
        if (!enabled || hostname == null || hostname.isEmpty()
                || (filterList.size() == 0 && patternCosmeticIndex.isEmpty())) {
            // don't fill the cache if filter lists are disabled
            return "";
        }
        String cacheKey = buildCacheKey(hostname, ancestorHostname);
        String baseHtml;
        try {
            baseHtml = cache.get(cacheKey, () -> generateHtmlToInject(hostname, ancestorHostname));
        } catch (ExecutionException e) {
            log.error("Could not generate HTML to inject", e);
            return "";
        }
        if (baseHtml.isEmpty() || cspNonce == null || cspNonce.isEmpty()) {
            return baseHtml;
        }
        return applyNonce(baseHtml, cspNonce);
    }

    /**
     * Strips inline {@code <script>...</script>} blocks from {@code html} matching any active
     * {@code ##^script:has-text(...)} or {@code ##+js(rmnt, script, ...)} rule for the given
     * hostname (and optional iframe ancestor {@code >>} hostname).
     *
     * @return the number of inline script elements removed
     */
    public int stripMatchingInlineScripts(String hostname, String ancestorHostname, StringBuilder html) {
        if (!enabled || html == null || html.length() == 0
                || hostname == null || hostname.isEmpty()
                || patternCosmeticIndex.inlineScriptSize() == 0) {
            return 0;
        }
        String cacheKey = buildCacheKey(hostname, ancestorHostname);
        List<Pattern> patterns;
        try {
            patterns = inlineScriptPatternCache.get(cacheKey,
                    () -> compileInlineScriptPatterns(hostname, ancestorHostname));
        } catch (ExecutionException e) {
            log.error("Could not compile inline script strip patterns", e);
            return 0;
        }
        if (patterns.isEmpty()) {
            return 0;
        }
        return HtmlUtils.stripMatchingInlineScripts(html, patterns);
    }

    private static String buildCacheKey(String hostname, String ancestorHostname) {
        if (ancestorHostname == null || ancestorHostname.isEmpty()) {
            return hostname;
        }
        return hostname + "|" + ancestorHostname;
    }

    private List<Pattern> compileInlineScriptPatterns(String hostname, String ancestorHostname) {
        List<String> rawPatterns = patternCosmeticIndex.getMatchingInlineScriptPatterns(hostname, ancestorHostname);
        if (rawPatterns == null || rawPatterns.isEmpty()) {
            return Collections.emptyList();
        }
        List<Pattern> compiled = new ArrayList<>(rawPatterns.size());
        for (String raw : rawPatterns) {
            Pattern p = compileInlineScriptPattern(raw);
            if (p != null) {
                compiled.add(p);
            }
        }
        return compiled.isEmpty() ? Collections.emptyList() : compiled;
    }

    static Pattern compileInlineScriptPattern(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.startsWith("/")) {
            int lastSlash = raw.lastIndexOf('/');
            if (lastSlash > 0) {
                String flagsStr = raw.substring(lastSlash + 1);
                boolean validFlags = true;
                int flags = 0;
                for (int i = 0; i < flagsStr.length(); i++) {
                    char f = flagsStr.charAt(i);
                    if (f == 'i') {
                        flags |= Pattern.CASE_INSENSITIVE;
                    } else if (f == 'm') {
                        flags |= Pattern.MULTILINE;
                    } else if (f == 's') {
                        flags |= Pattern.DOTALL;
                    } else if (f == 'g' || f == 'u' || f == 'y') {
                        // JS-only flags; safe to ignore for Java Pattern.find()
                    } else {
                        validFlags = false;
                        break;
                    }
                }
                if (validFlags) {
                    String expr = raw.substring(1, lastSlash);
                    if (expr.isEmpty()) {
                        return null;
                    }
                    try {
                        return Pattern.compile(expr, flags);
                    } catch (PatternSyntaxException e) {
                        log.debug("Skipping invalid inline script regex pattern: {}", raw);
                        return null;
                    }
                }
            }
        }
        return Pattern.compile(Pattern.quote(raw));
    }

    private static String applyNonce(String html, String cspNonce) {
        String safeNonce = cspNonce.replace("\"", "");
        return html
                .replace("<style>\n", "<style nonce=\"" + safeNonce + "\">\n")
                .replace("<script type=\"text/javascript\">\n",
                        "<script type=\"text/javascript\" nonce=\"" + safeNonce + "\">\n");
    }

    private String generateHtmlToInject(String hostname, String ancestorHostname) {
        StringBuilder result = new StringBuilder();
        List<ContentFilter> matchingFilters = filterList.getMatchingFilters(hostname);
        List<String> patternSelectors = patternCosmeticIndex.getMatchingSelectors(hostname, ancestorHostname);
        List<String> patternScriptlets = patternCosmeticIndex.getMatchingScriptlets(hostname, ancestorHostname);
        generateElementHidingStylesheet(matchingFilters, patternSelectors, result);
        generateScriptlets(matchingFilters, patternScriptlets, result);
        return result.toString();
    }

    private void generateElementHidingStylesheet(List<ContentFilter> matchingFilters,
                                                 List<String> patternSelectors,
                                                 StringBuilder result) {
        StringBuilder styles = new StringBuilder();
        HashSet<String> seen = new HashSet<>();
        for (ContentFilter f : matchingFilters) {
            if (f instanceof ElementHidingFilter) {
                String sel = ((ElementHidingFilter) f).getSelector();
                if (seen.add(sel)) {
                    styles.append(sel);
                    styles.append(" {");
                    styles.append(elementHidingCss);
                    styles.append("}\n");
                }
            }
        }
        if (patternSelectors != null && !patternSelectors.isEmpty()) {
            String patternCss = (elementHidingCss != null && elementHidingCss.contains("display: none")
                    && !elementHidingCss.contains("!important"))
                    ? elementHidingCss.replace("display: none", "display: none !important")
                    : (elementHidingCss != null ? elementHidingCss : "display: none !important;");
            for (String sel : patternSelectors) {
                if (seen.add(sel)) {
                    styles.append(sel);
                    styles.append(" {");
                    styles.append(patternCss);
                    styles.append("}\n");
                }
            }
        }
        if (styles.length() > 0) {
            result.append("<style>\n");
            result.append(styles);
            result.append("</style>\n");
        }
    }

    private void generateScriptlets(List<ContentFilter> matchingFilters,
                                    List<String> patternScriptlets,
                                    StringBuilder result) {
        HashSet<String> seen = new HashSet<>();
        for (ContentFilter f : matchingFilters) {
            if (f instanceof ScriptletFilter) {
                String spec = ((ScriptletFilter) f).getScriptlet();
                if (seen.add(spec)) {
                    appendScriptlet(spec, result);
                }
            }
        }
        if (patternScriptlets != null && !patternScriptlets.isEmpty()) {
            for (String spec : patternScriptlets) {
                if (seen.add(spec)) {
                    appendScriptlet(spec, result);
                }
            }
        }
    }

    private void appendScriptlet(String spec, StringBuilder result) {
        String code = getScriptletCode(spec);
        if (code != null && !code.isEmpty()) {
            result.append("<script type=\"text/javascript\">\n");
            result.append(code);
            result.append("</script>\n");
        }
    }

    private String getScriptletCode(String scriptlet) {
        try {
            return scriptletService.resolve(scriptlet);
        } catch (NoSuchFileException | IllegalArgumentException e) {
            log.debug("Skipping unsupported scriptlet: {}", scriptlet);
            return "";
        } catch (IOException e) {
            log.error("Could not resolve scriptlet: {}", scriptlet, e);
            return "";
        }
    }

    public void setFilterList(ContentFilterList filterList) {
        clearCache();
        this.filterList = filterList;
    }

    public void setPatternCosmeticIndex(DomainCosmeticIndex patternCosmeticIndex) {
        this.patternCosmeticIndex = patternCosmeticIndex != null ? patternCosmeticIndex : DomainCosmeticIndex.EMPTY;
        clearCache();
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        clearCache();
    }
}
