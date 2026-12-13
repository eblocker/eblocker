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
package org.eblocker.server.common.blocker;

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
 * Expands AdGuard / uBlock {@code !#include <path>} directives for downloaded domain blocklists.
 * Enforces same-origin resolution, cycle prevention, depth/include/byte limits, and graceful fallback.
 */
final class DomainIncludeExpander {
    private static final Logger log = LoggerFactory.getLogger(DomainIncludeExpander.class);

    static final int DEFAULT_MAX_DEPTH = 4;
    static final int DEFAULT_MAX_INCLUDES = 64;
    static final long DEFAULT_MAX_BYTES = 50L * 1024L * 1024L;

    @FunctionalInterface
    interface ResourceFetcher {
        InputStream open(String url) throws IOException;
    }

    private DomainIncludeExpander() {
    }

    static void expand(String rootUrl, ResourceFetcher fetcher, OutputStream out) throws IOException {
        URI rootUri = parseHttpUri(rootUrl);
        State state = new State(fetcher, DEFAULT_MAX_DEPTH, DEFAULT_MAX_INCLUDES, DEFAULT_MAX_BYTES);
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

        try (InputStream in = state.fetcher.open(url);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("!#include ") || trimmed.startsWith("!#include\t")) {
                    String target = trimmed.substring("!#include".length()).trim();
                    handleInclude(target, currentUri, depth, state, writer);
                    continue;
                }
                writeLine(writer, line, state);
                if (state.bytesWritten >= state.maxBytes) {
                    log.warn("Reached max expanded domain list size ({} bytes) for {}", state.maxBytes, url);
                    break;
                }
            }
        } catch (IOException e) {
            if (isRoot) {
                throw e;
            }
            log.warn("Failed to fetch !#include sub-list {}: {}", url, e.getMessage());
        } finally {
            state.visited.remove(visitKey);
        }
    }

    private static void handleInclude(String includeTarget,
                                      URI parentUri,
                                      int depth,
                                      State state,
                                      BufferedWriter writer) throws IOException {
        if (includeTarget.isEmpty() || containsWhitespace(includeTarget) || parentUri == null) {
            return;
        }
        if (depth >= state.maxDepth || state.includeCount >= state.maxIncludes || state.bytesWritten >= state.maxBytes) {
            return;
        }
        URI resolved;
        try {
            resolved = parentUri.resolve(includeTarget).normalize();
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!isSameOrigin(parentUri, resolved)) {
            log.warn("Refusing cross-origin !#include [{}] from {}", includeTarget, parentUri);
            return;
        }
        state.includeCount++;
        String resolvedUrl = resolved.toString();
        expandFile(resolvedUrl, resolved, depth + 1, state, writer, false);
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
            String lower = scheme.toLowerCase(Locale.ROOT);
            if ((!"http".equals(lower) && !"https".equals(lower)) || uri.getHost() == null) {
                return null;
            }
            return uri;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static boolean isSameOrigin(URI parent, URI child) {
        if (parent.getScheme() == null || child.getScheme() == null
                || parent.getHost() == null || child.getHost() == null) {
            return false;
        }
        return parent.getScheme().equalsIgnoreCase(child.getScheme())
                && parent.getHost().equalsIgnoreCase(child.getHost())
                && effectivePort(parent) == effectivePort(child);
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
