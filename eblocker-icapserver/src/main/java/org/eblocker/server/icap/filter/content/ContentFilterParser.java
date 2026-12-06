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

import org.eblocker.server.icap.filter.easylist.EasyListPreprocessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Parses content filters from lists in
 * <a href="https://github.com/gorhill/uBlock/wiki/Static-filter-syntax#static-extended-filtering">uBlock Origin's format</a>.
 *
 * Evaluates {@code !#if}/{@code !#else}/{@code !#endif} conditionals, respects negated domains ({@code ~example.com}),
 * and safely skips procedural / extended CSS operators that are invalid in injected standard {@code <style>} tags.
 */
public class ContentFilterParser {
    private static final Pattern LINE_PATTERN = Pattern.compile("^([^#$%@?]+?)(#@?#)(.+)$");
    private static final Pattern SCRIPTLET_PATTERN = Pattern.compile("^\\+js\\((.*)\\)$");
    private static final Pattern PROCEDURAL_CSS_PATTERN = Pattern.compile(
            ":(?:has-text|upward|xpath|matches-css(?:-before|-after)?|matches-attr|matches-prop|matches-path|style|remove|remove-attr|remove-class|watch-attr|others|min-text-length|-abp-[a-z-]+)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final EasyListPreprocessor preprocessor = new EasyListPreprocessor();

    public List<ContentFilter> parse(Stream<String> lines) {
        preprocessor.reset();
        return lines
                .map(String::trim)
                .map(this::parseLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private ContentFilter parseLine(String string) {
        if (!preprocessor.shouldProcessLine(string)) {
            return null;
        }
        if (string.isEmpty() || string.startsWith("!")) {
            return null;
        }
        Matcher m = LINE_PATTERN.matcher(string);
        if (!m.matches()) {
            return null;
        }
        String domainSpec = m.group(1).trim();
        if (domainSpec.isEmpty() || domainSpec.startsWith("[") || domainSpec.contains("://")) {
            return null;
        }

        List<Domain> includeDomains = new ArrayList<>();
        List<Domain> excludeDomains = new ArrayList<>();
        for (String rawDom : domainSpec.split(",")) {
            String d = rawDom.trim().toLowerCase(Locale.ROOT);
            if (d.isEmpty() || d.equals("*") || (d.startsWith("/") && d.endsWith("/"))) {
                continue;
            }
            boolean excluded = d.startsWith("~");
            if (excluded) {
                d = d.substring(1).trim();
            }
            if (d.isEmpty() || d.equals("*")) {
                continue;
            }
            Domain domObj = createDomain(d);
            if (domObj == null) {
                continue;
            }
            if (excluded) {
                excludeDomains.add(domObj);
            } else {
                includeDomains.add(domObj);
            }
        }
        if (includeDomains.isEmpty()) {
            return null;
        }

        ContentAction action = m.group(2).equals("##") ? ContentAction.ADD : ContentAction.REMOVE;
        String definition = m.group(3).trim();
        if (definition.isEmpty()) {
            return null;
        }
        // Skip HTML response filters (##^...)
        if (definition.startsWith("^")) {
            return null;
        }
        Matcher scriptlet = SCRIPTLET_PATTERN.matcher(definition);
        if (scriptlet.matches()) {
            ScriptletFilter filter = new ScriptletFilter(includeDomains, action, scriptlet.group(1));
            filter.setExcludedDomains(excludeDomains);
            return filter;
        }
        // Skip procedural/extended CSS selectors that are invalid inside standard <style> tags
        if (PROCEDURAL_CSS_PATTERN.matcher(definition).find()) {
            return null;
        }
        ElementHidingFilter filter = new ElementHidingFilter(includeDomains, action, definition);
        filter.setExcludedDomains(excludeDomains);
        return filter;
    }

    private static Domain createDomain(String string) {
        if (string.endsWith(".*")) {
            if (string.length() <= 2) {
                return null;
            }
            return new DomainEntity(string);
        }
        if (string.contains("*")) {
            return null;
        }
        return new Domain(string);
    }
}
