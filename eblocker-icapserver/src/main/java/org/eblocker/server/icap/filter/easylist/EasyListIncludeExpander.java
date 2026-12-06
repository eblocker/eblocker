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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Expands uBlock Origin / AdGuard {@code !#include <path>} directives during filter list downloads.
 * <p>
 * Follows uBlock Origin's preprocessor and security specification:
 * <ul>
 *   <li>Only fetches {@code !#include} targets inside active {@code !#if} branches
 *       (e.g. {@code !#if env_mobile} includes are skipped).</li>
 *   <li>Enforces same-origin resolution (scheme, host, and effective port must match the parent list URL)
 *       so untrusted filter lists cannot trigger cross-origin or local SSRF requests.</li>
 *   <li>Prevents cycles and bounds maximum nesting depth, file count, and total expanded byte size.</li>
 *   <li>Gracefully skips unavailable sub-lists with a warning so the parent list still updates cleanly.</li>
 * </ul>
 */
public final class EasyListIncludeExpander {

    private static final Logger log = LoggerFactory.getLogger(EasyListIncludeExpander.class);

    public static final int DEFAULT_MAX_DEPTH = 4;
    public static final int DEFAULT_MAX_INCLUDES = 64;
    public static final long DEFAULT_MAX_BYTES = 50L * 1024L * 1024L;

    @FunctionalInterface
    public interface ResourceFetcher {
        InputStream open(String url) throws IOException;
    }

    private EasyListIncludeExpander() {
    }

    public static void expand(String rootUrl, ResourceFetcher fetcher, OutputStream out) throws IOException {
        expand(rootUrl, fetcher, out, DEFAULT_MAX_DEPTH, DEFAULT_MAX_INCLUDES, DEFAULT_MAX_BYTES);
    }

    public static void expand(String rootUrl,
                              ResourceFetcher fetcher,
                              OutputStream out,
                              int maxDepth,
                              int maxIncludes,
                              long maxBytes) throws IOException {
        URI rootUri = parseHttpUri(rootUrl);
        State state = new State(fetcher, maxDepth, maxIncludes, maxBytes);
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        expandFile(rootUrl, rootUri, 0, state, writer, true);
        writer.flush();
    }

    private static void expandFile(String url,
                                   URI currentUri,
                                   int depth,
                                   State state,
                                   BufferedWriter writer,
                                   boolean isRoot) throws IOException {
        String visitKey = currentUri != null ? currentUri.normalize().toString() : url;
        if (!state.visited.add(visitKey)) {
            log.warn("Skipping cyclic !#include directive for {}", url);
            return;
        }

        EasyListPreprocessor preprocessor = new EasyListPreprocessor();
        int openIfDepth = 0;

        try (InputStream in = state.fetcher.open(url);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();

                if (trimmed.startsWith("!#include ") || trimmed.startsWith("!#include\t")) {
                    if (preprocessor.isActive()) {
                        String includeTarget = trimmed.substring("!#include".length()).trim();
                        handleInclude(includeTarget, currentUri, depth, state, writer);
                    }
                    continue;
                }

                // Track conditional preprocessor state while passing directives through so both
                // network and cosmetic downstream parsers see a valid, self-contained file.
                if (trimmed.startsWith("!#if ") || trimmed.startsWith("!#if\t")) {
                    openIfDepth++;
                } else if (trimmed.equals("!#endif") && openIfDepth > 0) {
                    openIfDepth--;
                }
                preprocessor.shouldProcessLine(line);

                writeLine(writer, line, state);
                if (state.bytesWritten >= state.maxBytes) {
                    log.warn("Reached maximum expanded EasyList size ({} bytes) while reading {}", state.maxBytes, url);
                    break;
                }
            }
        } catch (IOException e) {
            if (isRoot) {
                throw e;
            }
            log.warn("Failed to fetch !#include sub-list {}: {}", url, e.getMessage());
        } finally {
            // Balance any unclosed !#if directives in an included file so it cannot corrupt parent lines
            while (!isRoot && openIfDepth > 0 && state.bytesWritten < state.maxBytes) {
                writeLine(writer, "!#endif", state);
                openIfDepth--;
            }
            state.visited.remove(visitKey);
        }
    }

    private static void handleInclude(String includeTarget,
                                      URI parentUri,
                                      int depth,
                                      State state,
                                      BufferedWriter writer) throws IOException {
        if (includeTarget.isEmpty() || containsWhitespace(includeTarget)) {
            log.debug("Ignoring malformed !#include target: [{}]", includeTarget);
            return;
        }
        if (parentUri == null) {
            log.debug("Cannot resolve !#include [{}] without a valid HTTP(S) parent URL", includeTarget);
            return;
        }
        if (depth >= state.maxDepth) {
            log.warn("Skipping !#include [{}]: maximum include depth ({}) reached", includeTarget, state.maxDepth);
            return;
        }
        if (state.includeCount >= state.maxIncludes) {
            log.warn("Skipping !#include [{}]: maximum include count ({}) reached", includeTarget, state.maxIncludes);
            return;
        }
        if (state.bytesWritten >= state.maxBytes) {
            return;
        }

        URI resolved;
        try {
            resolved = parentUri.resolve(includeTarget).normalize();
        } catch (IllegalArgumentException e) {
            log.warn("Ignoring invalid !#include URI [{}] relative to {}: {}", includeTarget, parentUri, e.getMessage());
            return;
        }

        if (!isSameOrigin(parentUri, resolved)) {
            log.warn("Refusing cross-origin !#include [{}] resolved to {} from parent {}", includeTarget, resolved, parentUri);
            return;
        }

        state.includeCount++;
        String resolvedUrl = resolved.toString();
        writeLine(writer, "! >>> !#include " + resolvedUrl, state);
        expandFile(resolvedUrl, resolved, depth + 1, state, writer, false);
        if (state.bytesWritten < state.maxBytes) {
            writeLine(writer, "! <<< !#include " + resolvedUrl, state);
        }
    }

    private static void writeLine(BufferedWriter writer, String line, State state) throws IOException {
        writer.write(line);
        writer.write('\n');
        state.bytesWritten += line.length() + 1L;
    }

    private static URI parseHttpUri(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if ((!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) || uri.getHost() == null) {
                return null;
            }
            return uri;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    static boolean isSameOrigin(URI parent, URI child) {
        if (parent == null || child == null) {
            return false;
        }
        String pScheme = parent.getScheme();
        String cScheme = child.getScheme();
        String pHost = parent.getHost();
        String cHost = child.getHost();
        if (pScheme == null || cScheme == null || pHost == null || cHost == null) {
            return false;
        }
        if (!pScheme.equalsIgnoreCase(cScheme)) {
            return false;
        }
        if (!"http".equalsIgnoreCase(cScheme) && !"https".equalsIgnoreCase(cScheme)) {
            return false;
        }
        if (!pHost.equalsIgnoreCase(cHost)) {
            return false;
        }
        return effectivePort(parent) == effectivePort(child);
    }

    private static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port >= 0) {
            return port;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static final class State {
        final ResourceFetcher fetcher;
        final int maxDepth;
        final int maxIncludes;
        final long maxBytes;
        final Set<String> visited = new HashSet<>();
        int includeCount;
        long bytesWritten;

        State(ResourceFetcher fetcher, int maxDepth, int maxIncludes, long maxBytes) {
            this.fetcher = fetcher;
            this.maxDepth = maxDepth;
            this.maxIncludes = maxIncludes;
            this.maxBytes = maxBytes;
        }
    }
}
